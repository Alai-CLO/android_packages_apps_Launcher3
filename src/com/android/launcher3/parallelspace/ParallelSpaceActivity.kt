/*
 * Copyright (C) 2026 Alai CLO
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.launcher3.parallelspace

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.android.launcher3.R

/**
 * Isolated Parallel Space home screen using solid Slate Blue surfaces (no blur),
 * FLAG_SECURE protection, compact Option B transfer pills (Files in / Files out),
 * and app-scoped I/O execution.
 */
class ParallelSpaceActivity : Activity() {

    companion object {
        private const val REQ_PICK_FILES_IN = 4201
        private const val GRID_COLUMNS = 5
    }

    private var destroyed = false
    private var exiting = false
    private val backInvokedCallback = OnBackInvokedCallback {
        // Ignore system back gesture; only the top-right exit button exits Parallel Space.
    }

    private lateinit var gridLayout: GridLayout
    private lateinit var dockLayout: LinearLayout
    private var spaceApps: List<ParallelSpaceManager.SpaceApp> = emptyList()
    private var dockPackages: Set<String> = emptySet()

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (Intent.ACTION_SCREEN_OFF == intent?.action &&
                ParallelSpaceManager.isLockOnExitEnabled(this@ParallelSpaceActivity)
            ) {
                exitAndMaybeLock()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!ParallelSpaceManager.isEnabled(this) ||
            ParallelSpaceManager.getProfileUser(this) == null ||
            ParallelSpaceManager.isProfileLocked(this)
        ) {
            ParallelSpaceAuthActivity.launch(this)
            finish()
            return
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setDecorFitsSystemWindows(false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        registerReceiver(
            screenOffReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            Context.RECEIVER_NOT_EXPORTED,
        )

        setContentView(buildRootView())
        onBackInvokedDispatcher.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            backInvokedCallback,
        )
        reloadApps()
    }

    override fun onResume() {
        super.onResume()
        if (!exiting) {
            if (!ParallelSpaceManager.isEnabled(this) ||
                ParallelSpaceManager.getProfileUser(this) == null ||
                ParallelSpaceManager.isProfileLocked(this)
            ) {
                finish()
                return
            }
            reloadApps()
        }
    }

    override fun onDestroy() {
        destroyed = true
        try {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(backInvokedCallback)
        } catch (_: Exception) {
        }
        try {
            unregisterReceiver(screenOffReceiver)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Ignore back navigation; only the top-right exit button exits Parallel Space.
    }

    private fun exitAndMaybeLock() {
        if (exiting) return
        exiting = true
        val appCtx = applicationContext
        if (ParallelSpaceManager.isLockOnExitEnabled(appCtx)) {
            // App-scoped executor guarantees stopProfile() finishes even after finish() / onDestroy().
            ParallelSpaceManager.ioExecutor.execute { ParallelSpaceManager.lockProfile(appCtx) }
        }
        overrideActivityTransition(
            OVERRIDE_TRANSITION_CLOSE,
            R.anim.parallel_space_home_enter,
            R.anim.parallel_space_exit,
        )
        finish()
    }

    private fun isNightMode(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun dialogPrimaryText(): Int = if (isNightMode()) 0xFFECECF1.toInt() else 0xFF1C1B22.toInt()
    private fun dialogSecondaryText(): Int = if (isNightMode()) 0xFF9E9EAE.toInt() else 0xFF5A5968.toInt()
    private fun dialogInputBg(): Int = if (isNightMode()) 0xFF252932.toInt() else 0xFFEAEFF7.toInt()
    private fun dialogInputStroke(): Int = if (isNightMode()) 0x22FFFFFF else 0x22000000

    private fun rippleDrawable(baseColor: Int, strokeColor: Int, radiusDp: Int): RippleDrawable {
        val shape = GradientDrawable().apply {
            cornerRadius = dp(radiusDp).toFloat()
            setColor(baseColor)
            if (strokeColor != 0) setStroke(dp(1), strokeColor)
        }
        return RippleDrawable(ColorStateList.valueOf(0x28FFFFFF), shape, shape)
    }

    private fun buildRootView(): View {
        val root = FrameLayout(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    0xD811151E.toInt(),
                    0xCC111317.toInt(),
                    0xE60E1015.toInt(),
                ),
            )
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(dp(18) + bars.left, bars.top + dp(10), dp(18) + bars.right, bars.bottom + dp(12))
                insets
            }
        }

        // Top bar: shield + "Parallel Space" | Exit power button
        content.addView(buildHeaderBar(), matchWrap())

        // Large centered clock + date
        content.addView(buildClockBlock(), matchWrapMarginTop(24))

        // Option B: compact single-line horizontal pills below the clock (Files in | Files out)
        content.addView(buildTransferRow(), matchWrapMarginTop(20))

        // Scrollable 5-column cloned apps grid + trailing "+ Add app"
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        gridLayout = GridLayout(this).apply {
            columnCount = GRID_COLUMNS
            useDefaultMargins = false
        }
        scroll.addView(
            gridLayout,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        content.addView(
            scroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(24)
            },
        )

        // Bottom dock (4 pinned apps)
        dockLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(0xFF181D26.toInt())
                setStroke(dp(1), 0x18FFFFFF)
            }
        }
        content.addView(dockLayout, matchWrapMarginTop(8))

        root.addView(
            content,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        return root
    }

    private fun buildHeaderBar(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL

            val shield = ImageView(this@ParallelSpaceActivity).apply {
                setImageResource(R.drawable.ic_parallel_space_shield)
                setColorFilter(0xFFB1C8F0.toInt())
            }
            addView(shield, LinearLayout.LayoutParams(dp(22), dp(22)))

            val title = TextView(this@ParallelSpaceActivity).apply {
                text = getString(R.string.parallel_space_title)
                setTextColor(0xFFECECF1.toInt())
                textSize = 20f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            addView(
                title,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(10)
                },
            )

            val exitBtn = ImageView(this@ParallelSpaceActivity).apply {
                setImageResource(R.drawable.ic_parallel_space_power)
                contentDescription = getString(R.string.parallel_space_exit)
                setPadding(dp(9), dp(9), dp(9), dp(9))
                background = rippleDrawable(0xFF232833.toInt(), 0x20FFFFFF, 22)
                setOnClickListener { exitAndMaybeLock() }
            }
            addView(exitBtn, LinearLayout.LayoutParams(dp(42), dp(42)))
        }
    }

    private fun buildClockBlock(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL

            val clock = TextClock(this@ParallelSpaceActivity).apply {
                format12Hour = "HH:mm"
                format24Hour = "HH:mm"
                textSize = 60f
                setTextColor(0xFFECECF1.toInt())
                typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                letterSpacing = -0.02f
                includeFontPadding = false
            }
            addView(clock)

            val date = TextClock(this@ParallelSpaceActivity).apply {
                format12Hour = "EEE d MMM"
                format24Hour = "EEE d MMM"
                textSize = 14.5f
                setTextColor(0xFF9E9EAE.toInt())
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            addView(
                date,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(2) },
            )
        }
    }

    /** Option B: slim single-line horizontal pills below the clock with opposing directional icons. */
    private fun buildTransferRow(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(
                buildTransferPill(
                    label = getString(R.string.parallel_space_move_in),
                    iconRes = R.drawable.ic_parallel_space_move_in,
                    accent = true,
                    onClick = ::launchMoveFilesInPicker,
                ),
                LinearLayout.LayoutParams(0, dp(46), 1f),
            )
            addView(View(this@ParallelSpaceActivity), LinearLayout.LayoutParams(dp(10), 1))
            addView(
                buildTransferPill(
                    label = getString(R.string.parallel_space_move_out),
                    iconRes = R.drawable.ic_parallel_space_move_out,
                    accent = false,
                    onClick = ::openMoveFilesOutPicker,
                ),
                LinearLayout.LayoutParams(0, dp(46), 1f),
            )
        }
    }

    private fun buildTransferPill(
        label: String,
        iconRes: Int,
        accent: Boolean,
        onClick: () -> Unit,
    ): LinearLayout {
        val bg = if (accent) 0xFF22324A.toInt() else 0xFF1B1E26.toInt()
        val stroke = if (accent) 0x38B1C8F0 else 0x1EFFFFFF
        val fg = if (accent) 0xFFD4E3FC.toInt() else 0xFFECECF1.toInt()

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            background = rippleDrawable(bg, stroke, 23)
            isClickable = true
            isFocusable = true
            contentDescription = label
            setOnClickListener {
                animatePress(this)
                onClick()
            }

            val icon = ImageView(this@ParallelSpaceActivity).apply {
                setImageResource(iconRes)
                setColorFilter(fg)
            }
            addView(icon, LinearLayout.LayoutParams(dp(18), dp(18)))

            val text = TextView(this@ParallelSpaceActivity).apply {
                this.text = label
                setTextColor(fg)
                textSize = 13.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            addView(
                text,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(8) },
            )
        }
    }

    private fun reloadApps() {
        val appCtx = applicationContext
        ParallelSpaceManager.ioExecutor.execute {
            val apps = ParallelSpaceManager.listSpaceApps(appCtx)
            val dock = ParallelSpaceManager.resolveDockApps(appCtx, apps)
            val dockSet = dock.map { it.packageName }.toSet()
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                spaceApps = apps
                dockPackages = dockSet
                renderGridAndDock(apps, dock)
            }
        }
    }

    private fun renderGridAndDock(
        apps: List<ParallelSpaceManager.SpaceApp>,
        dock: List<ParallelSpaceManager.SpaceApp>,
    ) {
        gridLayout.removeAllViews()
        val dockSet = dock.map { it.packageName }.toSet()
        val gridApps = apps.filter { it.packageName !in dockSet }

        var cellIndex = 0
        gridApps.forEach { app ->
            gridLayout.addView(buildAppCell(app, showLabel = true), gridCellParams(cellIndex++))
        }
        gridLayout.addView(buildAddAppCell(), gridCellParams(cellIndex))
        // Keep column weights balanced even when the only row has fewer than 5 items.
        while (cellIndex < GRID_COLUMNS - 1) {
            cellIndex++
            gridLayout.addView(View(this), gridCellParams(cellIndex))
        }

        dockLayout.removeAllViews()
        if (dock.isEmpty()) {
            dockLayout.visibility = View.GONE
        } else {
            dockLayout.visibility = View.VISIBLE
            dock.forEach { app ->
                dockLayout.addView(
                    buildAppCell(app, showLabel = false),
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
            }
        }
    }

    private fun gridCellParams(index: Int): GridLayout.LayoutParams {
        val row = index / GRID_COLUMNS
        val col = index % GRID_COLUMNS
        return GridLayout.LayoutParams(
            GridLayout.spec(row),
            GridLayout.spec(col, 1f),
        ).apply {
            width = 0
            height = LinearLayout.LayoutParams.WRAP_CONTENT
            bottomMargin = dp(18)
        }
    }

    private fun buildAppCell(
        app: ParallelSpaceManager.SpaceApp,
        showLabel: Boolean,
    ): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = rippleDrawable(Color.TRANSPARENT, 0, 14)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                animatePress(this)
                ParallelSpaceManager.launchApp(this@ParallelSpaceActivity, app)
            }
            setOnLongClickListener {
                showAppOptions(app)
                true
            }

            val icon = ImageView(this@ParallelSpaceActivity).apply {
                setImageDrawable(app.icon)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            addView(icon, LinearLayout.LayoutParams(dp(50), dp(50)))

            if (showLabel) {
                val label = TextView(this@ParallelSpaceActivity).apply {
                    text = app.label
                    setTextColor(0xFFECECF1.toInt())
                    textSize = 11.5f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER_HORIZONTAL
                }
                addView(
                    label,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(5) },
                )
            }
        }
    }

    private fun buildAddAppCell(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = rippleDrawable(Color.TRANSPARENT, 0, 14)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                animatePress(this)
                openAddAppPicker()
            }

            val plus = ImageView(this@ParallelSpaceActivity).apply {
                setImageResource(R.drawable.ic_parallel_space_add)
                setColorFilter(0xFFB1C8F0.toInt())
                setPadding(dp(13), dp(13), dp(13), dp(13))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xFF1F2838.toInt())
                    setStroke(dp(1), 0x35B1C8F0)
                }
            }
            addView(plus, LinearLayout.LayoutParams(dp(50), dp(50)))

            val label = TextView(this@ParallelSpaceActivity).apply {
                text = getString(R.string.parallel_space_add_app)
                setTextColor(0xFFECECF1.toInt())
                textSize = 11.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_HORIZONTAL
            }
            addView(
                label,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(5) },
            )
        }
    }

    private fun showAppOptions(app: ParallelSpaceManager.SpaceApp) {
        val inDock = app.packageName in dockPackages
        val items = arrayOf(
            if (inDock) getString(R.string.parallel_space_unpin_dock)
            else getString(R.string.parallel_space_pin_dock),
            getString(R.string.parallel_space_app_info),
            getString(R.string.parallel_space_uninstall),
        )
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(app.label)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        if (inDock) {
                            ParallelSpaceManager.unpinFromDock(this, app.packageName)
                        } else {
                            ParallelSpaceManager.pinToDock(
                                this,
                                app.packageName,
                                validPackages = spaceApps.map { it.packageName }.toSet(),
                            )
                        }
                        reloadApps()
                    }
                    1 -> ParallelSpaceManager.openAppInfo(this, app)
                    2 -> ParallelSpaceManager.uninstallApp(this, app.packageName)
                }
            }
            .show()
    }

    private fun openAddAppPicker() {
        val existing = spaceApps.map { it.packageName }.toSet()
        val appCtx = applicationContext
        ParallelSpaceManager.ioExecutor.execute {
            val candidates = ParallelSpaceManager.listCloneableApps(appCtx, existing)
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                if (candidates.isEmpty()) {
                    Toast.makeText(
                        this,
                        R.string.parallel_space_no_cloneable,
                        Toast.LENGTH_SHORT,
                    ).show()
                    return@runOnUiThread
                }
                showClonePickerDialog(candidates)
            }
        }
    }

    private fun showClonePickerDialog(allCandidates: List<ParallelSpaceManager.SpaceApp>) {
        val primaryText = dialogPrimaryText()
        val secondaryText = dialogSecondaryText()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(8))
        }
        val search = EditText(this).apply {
            hint = getString(R.string.parallel_space_search_apps)
            setTextColor(primaryText)
            setHintTextColor(secondaryText)
            isSingleLine = true
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(dialogInputBg())
                setStroke(dp(1), dialogInputStroke())
            }
        }
        container.addView(search, matchWrap())

        val emptyText = TextView(this).apply {
            text = getString(R.string.parallel_space_no_matches)
            setTextColor(secondaryText)
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, dp(24))
            visibility = View.GONE
        }

        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = true }
        val inner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val listLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        inner.addView(emptyText, matchWrap())
        inner.addView(listLayout, matchWrap())
        scroll.addView(inner, matchWrap())
        container.addView(
            scroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(360)).apply {
                topMargin = dp(10)
            },
        )

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(R.string.parallel_space_add_app)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        fun populate(query: String) {
            listLayout.removeAllViews()
            val q = query.trim().lowercase()
            val filtered = if (q.isEmpty()) allCandidates
            else allCandidates.filter {
                it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
            }
            if (filtered.isEmpty()) {
                emptyText.visibility = View.VISIBLE
                return
            }
            emptyText.visibility = View.GONE
            filtered.forEach { app ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(6), dp(10), dp(6), dp(10))
                    setOnClickListener {
                        dialog.dismiss()
                        cloneSelectedApp(app)
                    }

                    val icon = ImageView(this@ParallelSpaceActivity).apply {
                        setImageDrawable(app.icon)
                    }
                    addView(icon, LinearLayout.LayoutParams(dp(40), dp(40)))

                    val meta = LinearLayout(this@ParallelSpaceActivity).apply {
                        orientation = LinearLayout.VERTICAL
                    }
                    meta.addView(TextView(this@ParallelSpaceActivity).apply {
                        text = app.label
                        setTextColor(primaryText)
                        textSize = 15f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    meta.addView(TextView(this@ParallelSpaceActivity).apply {
                        text = app.packageName
                        setTextColor(secondaryText)
                        textSize = 11.5f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    addView(
                        meta,
                        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginStart = dp(12)
                        },
                    )

                    val addPill = TextView(this@ParallelSpaceActivity).apply {
                        text = getString(R.string.parallel_space_add_app)
                        setTextColor(0xFF10243F.toInt())
                        textSize = 12.5f
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setPadding(dp(12), dp(6), dp(12), dp(6))
                        background = GradientDrawable().apply {
                            cornerRadius = dp(14).toFloat()
                            setColor(0xFFB1C8F0.toInt())
                        }
                    }
                    addView(addPill)
                }
                listLayout.addView(row, matchWrap())
            }
        }

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                populate(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        populate("")
        dialog.show()
    }

    private fun cloneSelectedApp(app: ParallelSpaceManager.SpaceApp) {
        val (progressDialog, _) = buildProgressDialog(getString(R.string.parallel_space_cloning, app.label))
        progressDialog.show()
        val appCtx = applicationContext
        ParallelSpaceManager.ioExecutor.execute {
            val result = ParallelSpaceManager.cloneApp(appCtx, app.packageName)
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                progressDialog.dismiss()
                val msg = when (result) {
                    PackageManager.INSTALL_SUCCEEDED -> getString(R.string.parallel_space_cloned, app.label)
                    PackageManager.INSTALL_FAILED_USER_RESTRICTED -> getString(R.string.parallel_space_clone_restricted)
                    else -> getString(R.string.parallel_space_clone_failed, app.label)
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                if (result == PackageManager.INSTALL_SUCCEEDED) reloadApps()
            }
        }
    }

    private fun launchMoveFilesInPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = "*/*"
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK_FILES_IN)
        } catch (_: Exception) {
            Toast.makeText(this, R.string.parallel_space_transfer_none, Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_FILES_IN || resultCode != RESULT_OK || data == null) return

        val uris = mutableListOf<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { uris.add(it) }
            }
        } ?: data.data?.let { uris.add(it) }

        if (uris.isEmpty()) return
        promptMoveOrCopy(uris, toProfile = true)
    }

    private fun openMoveFilesOutPicker() {
        val handle = ParallelSpaceManager.getProfileUser(this) ?: return
        var activeFilter = ParallelSpaceFileTransfer.Filter.ALL
        var activeQuery = ""
        val selected = linkedSetOf<Uri>()
        val primaryText = dialogPrimaryText()
        val secondaryText = dialogSecondaryText()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(6))
        }

        val search = EditText(this).apply {
            hint = getString(R.string.parallel_space_search_files)
            setTextColor(primaryText)
            setHintTextColor(secondaryText)
            isSingleLine = true
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(dialogInputBg())
                setStroke(dp(1), dialogInputStroke())
            }
        }
        container.addView(search, matchWrap())

        val chipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val listLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val statusText = TextView(this).apply {
            setTextColor(secondaryText)
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, dp(24))
            visibility = View.GONE
        }

        val scroll = ScrollView(this)
        val inner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        inner.addView(statusText, matchWrap())
        inner.addView(listLayout, matchWrap())
        scroll.addView(inner, matchWrap())

        container.addView(chipsRow, matchWrapMarginTop(10))
        container.addView(
            scroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(320)).apply {
                topMargin = dp(10)
            },
        )

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(R.string.parallel_space_move_out)
            .setView(container)
            .setPositiveButton(R.string.parallel_space_move, null)
            .setNeutralButton(R.string.parallel_space_copy, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        fun refreshFiles() {
            listLayout.removeAllViews()
            statusText.text = getString(R.string.parallel_space_preparing)
            statusText.visibility = View.VISIBLE
            val appCtx = applicationContext
            val filterSnapshot = activeFilter
            val querySnapshot = activeQuery
            ParallelSpaceManager.ioExecutor.execute {
                val files = ParallelSpaceFileTransfer.listProfileFiles(
                    appCtx,
                    handle,
                    filterSnapshot,
                    querySnapshot,
                )
                runOnUiThread {
                    if (destroyed || !dialog.isShowing) return@runOnUiThread
                    if (filterSnapshot != activeFilter || querySnapshot != activeQuery) return@runOnUiThread
                    listLayout.removeAllViews()
                    if (files.isEmpty()) {
                        statusText.text = getString(R.string.parallel_space_no_files)
                        statusText.visibility = View.VISIBLE
                        return@runOnUiThread
                    }
                    statusText.visibility = View.GONE
                    files.forEach { file ->
                        val row = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(4), dp(8), dp(4), dp(8))
                        }
                        val cb = CheckBox(this).apply {
                            isChecked = file.uri in selected
                            setOnCheckedChangeListener { _, checked ->
                                if (checked) selected.add(file.uri) else selected.remove(file.uri)
                            }
                        }
                        val meta = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                        meta.addView(TextView(this).apply {
                            text = file.displayName
                            setTextColor(primaryText)
                            textSize = 14f
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        })
                        meta.addView(TextView(this).apply {
                            text = "${ParallelSpaceFileTransfer.formatSize(file.sizeBytes)} · ${file.relativePath}"
                            setTextColor(secondaryText)
                            textSize = 11.5f
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        })
                        row.addView(cb)
                        row.addView(
                            meta,
                            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                                marginStart = dp(8)
                            },
                        )
                        row.setOnClickListener { cb.isChecked = !cb.isChecked }
                        listLayout.addView(row, matchWrap())
                    }
                }
            }
        }

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                activeQuery = s?.toString().orEmpty()
                if (dialog.isShowing) refreshFiles()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        val chipButtons = mutableListOf<Pair<ParallelSpaceFileTransfer.Filter, Button>>()
        fun styleChips() {
            chipButtons.forEach { (f, b) ->
                val active = f == activeFilter
                b.setTextColor(if (active) 0xFF10243F.toInt() else primaryText)
                b.background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(if (active) 0xFFB1C8F0.toInt() else dialogInputBg())
                }
            }
        }

        ParallelSpaceFileTransfer.Filter.values().forEach { filter ->
            val btn = Button(this).apply {
                text = filter.label
                isAllCaps = false
                textSize = 12f
                minHeight = 0
                minimumHeight = 0
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener {
                    activeFilter = filter
                    styleChips()
                    refreshFiles()
                }
            }
            chipButtons.add(filter to btn)
            chipsRow.addView(
                btn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                },
            )
        }
        styleChips()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (selected.isEmpty()) return@setOnClickListener
                dialog.dismiss()
                executeTransfer(selected.toList(), toProfile = false, keepOriginal = false)
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                if (selected.isEmpty()) return@setOnClickListener
                dialog.dismiss()
                executeTransfer(selected.toList(), toProfile = false, keepOriginal = true)
            }
            refreshFiles()
        }
        dialog.show()
    }

    private fun promptMoveOrCopy(uris: List<Uri>, toProfile: Boolean) {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.parallel_space_transfer_mode_title, uris.size))
            .setPositiveButton(R.string.parallel_space_move) { _, _ ->
                executeTransfer(uris, toProfile = toProfile, keepOriginal = false)
            }
            .setNeutralButton(R.string.parallel_space_copy) { _, _ ->
                executeTransfer(uris, toProfile = toProfile, keepOriginal = true)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun executeTransfer(uris: List<Uri>, toProfile: Boolean, keepOriginal: Boolean) {
        val handle = ParallelSpaceManager.getProfileUser(this) ?: return
        val (progressDialog, progressLabel) = buildProgressDialog(
            getString(R.string.parallel_space_transfer_in_progress)
        )
        progressDialog.show()
        val appCtx = applicationContext
        val onProgress: (Int, Int) -> Unit = { done, total ->
            runOnUiThread {
                if (!destroyed && progressDialog.isShowing) {
                    progressLabel.text = getString(R.string.parallel_space_transfer_progress, done, total)
                }
            }
        }
        ParallelSpaceManager.ioExecutor.execute {
            val result = if (toProfile) {
                ParallelSpaceFileTransfer.transferToProfile(appCtx, handle, uris, keepOriginal, onProgress)
            } else {
                ParallelSpaceFileTransfer.transferFromProfile(appCtx, handle, uris, keepOriginal, onProgress)
            }
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                progressDialog.dismiss()
                val msg = if (result.succeeded > 0) {
                    getString(R.string.parallel_space_transfer_done, result.succeeded, result.total)
                } else {
                    getString(R.string.parallel_space_transfer_none)
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun buildProgressDialog(message: String): Pair<AlertDialog, TextView> {
        val label = TextView(this).apply {
            text = message
            setTextColor(dialogPrimaryText())
            textSize = 15f
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(20), dp(22), dp(20))
            addView(ProgressBar(this@ParallelSpaceActivity), LinearLayout.LayoutParams(dp(28), dp(28)))
            addView(
                label,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(16) },
            )
        }
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setView(row)
            .setCancelable(false)
            .create()
        return dialog to label
    }

    private fun animatePress(view: View) {
        view.animate().scaleX(0.95f).scaleY(0.95f).setDuration(70L).withEndAction {
            view.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
        }.start()
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    )

    private fun matchWrapMarginTop(topDp: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(topDp) }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
}
