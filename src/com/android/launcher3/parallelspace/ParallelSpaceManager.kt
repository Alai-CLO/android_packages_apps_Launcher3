/*
 * Copyright (C) 2026 Alai CLO
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.launcher3.parallelspace

import android.app.Activity
import android.app.ActivityManager
import android.app.AppGlobals
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.pm.UserInfo
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.provider.Settings
import android.util.ArraySet
import android.util.Base64
import android.util.Log
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Manages the Parallel Space profile (backed by Android's native
 * [UserManager.USER_TYPE_PROFILE_PRIVATE]), secondary password authentication,
 * app cloning and dock state.
 */
object ParallelSpaceManager {

    private const val TAG = "ParallelSpaceManager"

    const val SETTING_ENABLED = "parallel_space_enabled"
    const val SETTING_BIOMETRIC = "parallel_space_biometric"
    const val SETTING_LOCK_ON_EXIT = "parallel_space_lock_on_exit"
    const val SETTING_HAS_PASSWORD = "parallel_space_has_password"

    private const val PREFS_NAME = "parallel_space_prefs"
    private const val KEY_PWD_SALT = "pwd_salt"
    private const val KEY_PWD_HASH = "pwd_hash"
    private const val KEY_DOCK_PKGS = "dock_packages"
    private const val PBKDF2_ITERATIONS = 120_000
    private const val PBKDF2_KEY_BITS = 256
    private const val MAX_DOCK_APPS = 4
    private const val PROFILE_NAME = "Parallel Space"

    private val EXCLUDED_FROM_CLONE = setOf(
        "com.android.launcher3",
        "com.android.privatespace",
        "com.android.settings",
        "com.android.systemui",
        "com.google.android.setupwizard",
        "com.lunaris.setupwizard",
    )

    private val EXCLUDED_FROM_GRID = setOf(
        "com.android.launcher3",
        "com.android.privatespace",
    )

    data class SpaceApp(
        val label: String,
        val packageName: String,
        val activityInfo: LauncherActivityInfo,
        val icon: Drawable,
    )

    @JvmStatic
    fun isEnabled(context: Context): Boolean {
        return try {
            Settings.Secure.getInt(context.contentResolver, SETTING_ENABLED, 0) == 1
        } catch (_: Exception) {
            false
        }
    }

    fun isBiometricEnabled(context: Context): Boolean {
        return Settings.Secure.getInt(context.contentResolver, SETTING_BIOMETRIC, 1) == 1
    }

    fun isLockOnExitEnabled(context: Context): Boolean {
        return Settings.Secure.getInt(context.contentResolver, SETTING_LOCK_ON_EXIT, 1) == 1
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun hasPassword(context: Context): Boolean {
        val p = prefs(context)
        return !p.getString(KEY_PWD_SALT, null).isNullOrEmpty() &&
            !p.getString(KEY_PWD_HASH, null).isNullOrEmpty()
    }

    fun setPassword(context: Context, password: String): Boolean {
        if (password.length < 4) return false
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val hash = pbkdf2(password, salt) ?: return false
        val saved = prefs(context).edit()
            .putString(KEY_PWD_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
            .putString(KEY_PWD_HASH, Base64.encodeToString(hash, Base64.NO_WRAP))
            .commit()
        if (saved) {
            try {
                Settings.Secure.putInt(context.contentResolver, SETTING_HAS_PASSWORD, 1)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to mirror password status flag", e)
            }
        }
        return saved
    }

    fun verifyPassword(context: Context, password: String): Boolean {
        val p = prefs(context)
        val saltB64 = p.getString(KEY_PWD_SALT, null) ?: return false
        val hashB64 = p.getString(KEY_PWD_HASH, null) ?: return false
        val salt = try {
            Base64.decode(saltB64, Base64.NO_WRAP)
        } catch (_: Exception) {
            return false
        }
        val expected = try {
            Base64.decode(hashB64, Base64.NO_WRAP)
        } catch (_: Exception) {
            return false
        }
        val actual = pbkdf2(password, salt) ?: return false
        return MessageDigest.isEqual(expected, actual)
    }

    private fun pbkdf2(password: String, salt: ByteArray): ByteArray? {
        return try {
            val spec = PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, PBKDF2_KEY_BITS)
            val skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            skf.generateSecret(spec).encoded
        } catch (e: Exception) {
            Log.e(TAG, "PBKDF2 failed", e)
            null
        }
    }

    fun getProfileUser(context: Context): UserHandle? {
        val um = context.getSystemService(UserManager::class.java) ?: return null
        return try {
            val profiles: List<UserInfo> = um.getProfiles(Process.myUserHandle().identifier)
            profiles.firstOrNull { it.isPrivateProfile && it.isEnabled }?.userHandle
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query profiles", e)
            null
        }
    }

    fun isProfileLocked(context: Context): Boolean {
        val um = context.getSystemService(UserManager::class.java) ?: return true
        val handle = getProfileUser(context) ?: return true
        return !um.isUserRunning(handle) || um.isQuietModeEnabled(handle)
    }

    /**
     * Finds or creates the Parallel Space profile (reuses any existing
     * [UserManager.USER_TYPE_PROFILE_PRIVATE]) and starts it so apps can run.
     */
    @Synchronized
    fun ensureProfileCreated(context: Context): UserHandle? {
        getProfileUser(context)?.let { return it }

        val um = context.getSystemService(UserManager::class.java) ?: return null
        val am = context.getSystemService(ActivityManager::class.java) ?: return null
        val handle = try {
            um.createProfile(PROFILE_NAME, UserManager.USER_TYPE_PROFILE_PRIVATE, ArraySet())
        } catch (e: Exception) {
            Log.e(TAG, "Error creating Parallel Space profile", e)
            return null
        } ?: return null

        val userId = handle.identifier
        val started = try {
            am.startProfile(handle)
        } catch (e: Exception) {
            Log.e(TAG, "Error starting Parallel Space profile $userId", e)
            false
        }
        if (!started) {
            Log.e(TAG, "Failed to start profile $userId; rolling back")
            try {
                um.removeUser(handle)
            } catch (e: Exception) {
                Log.w(TAG, "Rollback removeUser failed", e)
            }
            return null
        }

        try {
            val cr = context.contentResolver
            Settings.Secure.putIntForUser(cr, Settings.Secure.USER_SETUP_COMPLETE, 1, userId)
            Settings.Secure.putIntForUser(cr, Settings.Secure.SKIP_FIRST_USE_HINTS, 1, userId)
            Settings.Secure.putIntForUser(
                cr,
                Settings.Secure.LOCK_SCREEN_ALLOW_PRIVATE_NOTIFICATIONS,
                0,
                userId,
            )
            // Keep the stock All Apps Private Space entry hidden while Parallel Space manages it.
            Settings.Secure.putInt(cr, Settings.Secure.HIDE_PRIVATESPACE_ENTRY_POINT, 1)
        } catch (e: Exception) {
            Log.w(TAG, "Failed initializing profile settings for $userId", e)
        }
        Log.i(TAG, "Created Parallel Space profile userId=$userId")
        return handle
    }

    /**
     * Silently disables quiet mode once our biometric or secondary password gate succeeds.
     */
    fun unlockProfile(context: Context): UserHandle? {
        val handle = ensureProfileCreated(context) ?: return null
        val um = context.getSystemService(UserManager::class.java) ?: return null
        val am = context.getSystemService(ActivityManager::class.java)

        if (!um.isUserRunning(handle)) {
            try {
                am?.startProfile(handle)
            } catch (e: Exception) {
                Log.w(TAG, "startProfile failed", e)
            }
        }

        // Private Space (USER_TYPE_PROFILE_PRIVATE) forbids QUIET_MODE_DISABLE_DONT_ASK_CREDENTIAL
        // in UserManagerService. If an older build left FLAG_QUIET_MODE set, fall back to flags=0.
        if (um.isQuietModeEnabled(handle)) {
            val requested = try {
                um.requestQuietModeEnabled(false, handle, 0)
            } catch (e: Exception) {
                Log.e(TAG, "requestQuietModeEnabled(false) failed", e)
                false
            }
            if (!requested) {
                Log.w(TAG, "Quiet mode disable returned false for $handle (running=${um.isUserRunning(handle)})")
            }
        }

        // Wait briefly for user unlock / CE mount readiness after cold start.
        val deadline = System.currentTimeMillis() + 3500L
        while (!um.isUserRunning(handle) && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(80L)
            } catch (_: InterruptedException) {
                break
            }
        }
        return if (um.isUserRunning(handle)) handle else null
    }

    fun lockProfile(context: Context): Boolean {
        val um = context.getSystemService(UserManager::class.java) ?: return false
        val am = context.getSystemService(ActivityManager::class.java) ?: return false
        val handle = getProfileUser(context) ?: return false
        return try {
            // Stop the profile without setting FLAG_QUIET_MODE so our biometric/secondary password
            // gate can cleanly restart it via startProfile() without a second AOSP prompt.
            if (um.isUserRunning(handle)) {
                am.stopProfile(handle)
            } else {
                true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed locking Parallel Space", e)
            false
        }
    }

    fun deleteProfile(context: Context): Boolean {
        val um = context.getSystemService(UserManager::class.java) ?: return false
        val handle = getProfileUser(context)
        val removed = if (handle != null) {
            try {
                um.removeUser(handle)
            } catch (e: Exception) {
                Log.e(TAG, "Failed removing Parallel Space profile", e)
                false
            }
        } else {
            true
        }
        if (removed) {
            prefs(context).edit()
                .remove(KEY_PWD_SALT)
                .remove(KEY_PWD_HASH)
                .remove(KEY_DOCK_PKGS)
                .apply()
            try {
                Settings.Secure.putInt(context.contentResolver, SETTING_HAS_PASSWORD, 0)
            } catch (_: Exception) {
            }
        }
        return removed
    }

    fun listSpaceApps(context: Context): List<SpaceApp> {
        val handle = getProfileUser(context) ?: return emptyList()
        val launcherApps = context.getSystemService(LauncherApps::class.java) ?: return emptyList()
        val list = try {
            launcherApps.getActivityList(null, handle)
        } catch (e: Exception) {
            Log.e(TAG, "getActivityList failed for space profile", e)
            emptyList()
        }
        val density = context.resources.displayMetrics.densityDpi
        val seen = HashSet<String>()
        return list.mapNotNull { info ->
            val pkg = info.componentName.packageName
            if (pkg in EXCLUDED_FROM_GRID || !seen.add(pkg)) return@mapNotNull null
            SpaceApp(
                label = info.label?.toString().orEmpty().ifBlank { pkg },
                packageName = pkg,
                activityInfo = info,
                icon = try {
                    info.getBadgedIcon(density)
                } catch (_: Exception) {
                    info.getIcon(density)
                },
            )
        }.sortedBy { it.label.lowercase() }
    }

    fun listCloneableApps(context: Context, existingPackages: Set<String>): List<SpaceApp> {
        val launcherApps = context.getSystemService(LauncherApps::class.java) ?: return emptyList()
        val myUser = Process.myUserHandle()
        val list = try {
            launcherApps.getActivityList(null, myUser)
        } catch (e: Exception) {
            Log.e(TAG, "getActivityList failed for owner user", e)
            emptyList()
        }
        val density = context.resources.displayMetrics.densityDpi
        val seen = HashSet<String>()
        return list.mapNotNull { info ->
            val pkg = info.componentName.packageName
            if (pkg in EXCLUDED_FROM_CLONE || pkg in existingPackages || !seen.add(pkg)) {
                return@mapNotNull null
            }
            val appInfo = info.applicationInfo
            // Skip pure persistent/core platform stubs if somehow exposed.
            if (appInfo != null && (appInfo.flags and ApplicationInfo.FLAG_PERSISTENT) != 0) {
                return@mapNotNull null
            }
            SpaceApp(
                label = info.label?.toString().orEmpty().ifBlank { pkg },
                packageName = pkg,
                activityInfo = info,
                icon = info.getIcon(density),
            )
        }.sortedBy { it.label.lowercase() }
    }

    /**
     * Installs an already-installed owner app into Parallel Space with fresh isolated data.
     */
    fun cloneApp(context: Context, packageName: String): Boolean {
        val handle = unlockProfile(context) ?: return false
        return try {
            val res = AppGlobals.getPackageManager().installExistingPackageAsUser(
                packageName,
                handle.identifier,
                PackageManager.INSTALL_ALL_WHITELIST_RESTRICTED_PERMISSIONS,
                PackageManager.INSTALL_REASON_USER,
                null,
            )
            if (res == PackageManager.INSTALL_SUCCEEDED) {
                Log.i(TAG, "Cloned $packageName into Parallel Space (${handle.identifier})")
                true
            } else {
                Log.e(TAG, "installExistingPackageAsUser($packageName) returned $res")
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed cloning $packageName", e)
            false
        }
    }

    fun launchApp(context: Context, app: SpaceApp) {
        val handle = getProfileUser(context) ?: return
        val launcherApps = context.getSystemService(LauncherApps::class.java) ?: return
        try {
            val opts = ActivityOptions.makeBasic().toBundle()
            launcherApps.startMainActivity(app.activityInfo.componentName, handle, null, opts)
        } catch (e: Exception) {
            Log.e(TAG, "Failed launching ${app.packageName} in Parallel Space", e)
        }
    }

    fun openAppInfo(context: Context, app: SpaceApp) {
        val handle = getProfileUser(context) ?: return
        val launcherApps = context.getSystemService(LauncherApps::class.java) ?: return
        try {
            launcherApps.startAppDetailsActivity(app.activityInfo.componentName, handle, null, null)
        } catch (e: Exception) {
            Log.e(TAG, "Failed opening app info for ${app.packageName}", e)
        }
    }

    fun uninstallApp(activity: Activity, packageName: String) {
        val handle = getProfileUser(activity) ?: return
        try {
            val intent = Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.parse("package:$packageName"))
                .putExtra(Intent.EXTRA_UNINSTALL_ALL_USERS, false)
                .putExtra(Intent.EXTRA_USER, handle)
            activity.startActivityAsUser(intent, handle)
        } catch (e: Exception) {
            Log.e(TAG, "Failed launching uninstall for $packageName", e)
        }
    }

    fun getDockPackages(context: Context): MutableList<String> {
        val raw = prefs(context).getString(KEY_DOCK_PKGS, null)
        if (raw.isNullOrBlank()) return mutableListOf()
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_DOCK_APPS)
            .toMutableList()
    }

    fun saveDockPackages(context: Context, packages: List<String>) {
        prefs(context).edit()
            .putString(KEY_DOCK_PKGS, packages.distinct().take(MAX_DOCK_APPS).joinToString(","))
            .apply()
    }

    fun pinToDock(context: Context, packageName: String) {
        val list = getDockPackages(context)
        list.remove(packageName)
        if (list.size >= MAX_DOCK_APPS) {
            list.removeAt(list.lastIndex)
        }
        list.add(packageName)
        saveDockPackages(context, list)
    }

    fun unpinFromDock(context: Context, packageName: String) {
        val list = getDockPackages(context)
        if (list.remove(packageName)) {
            saveDockPackages(context, list)
        }
    }

    fun resolveDockApps(context: Context, allApps: List<SpaceApp>): List<SpaceApp> {
        val saved = getDockPackages(context)
        val byPkg = allApps.associateBy { it.packageName }
        if (saved.isNotEmpty()) {
            return saved.mapNotNull { byPkg[it] }.take(MAX_DOCK_APPS)
        }
        // Seed dock neatly on first visit with common utility apps if present.
        val preferred = listOf("dialer", "phone", "documentsui", "files", "gallery", "photos", "camera", "messaging", "notes")
        val picked = mutableListOf<SpaceApp>()
        for (token in preferred) {
            if (picked.size >= MAX_DOCK_APPS) break
            val match = allApps.firstOrNull { app ->
                app !in picked && (
                    app.packageName.lowercase().contains(token) ||
                        app.label.lowercase().contains(token)
                    )
            }
            if (match != null) picked.add(match)
        }
        if (picked.isEmpty()) {
            picked.addAll(allApps.take(MAX_DOCK_APPS))
        }
        if (picked.isNotEmpty()) {
            saveDockPackages(context, picked.map { it.packageName })
        }
        return picked
    }
}
