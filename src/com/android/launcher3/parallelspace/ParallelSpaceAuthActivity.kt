/*
 * Copyright (C) 2026 Alai CLO
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.launcher3.parallelspace

import android.app.Activity
import android.app.ActivityOptions
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.android.launcher3.R

/**
 * Biometric + secondary password gate for entering, configuring or deleting
 * Parallel Space. Uses FLAG_SECURE and app-scoped I/O execution.
 */
class ParallelSpaceAuthActivity : Activity() {

    companion object {
        const val ACTION_OPEN_SPACE = "com.android.launcher3.action.PARALLEL_SPACE_OPEN"
        const val ACTION_SET_PASSWORD = "com.android.launcher3.action.PARALLEL_SPACE_SET_PASSWORD"
        const val ACTION_DELETE_SPACE = "com.android.launcher3.action.PARALLEL_SPACE_DELETE"
        private const val STATE_PROMPT_SHOWN = "parallel_space.prompt_shown"

        @JvmStatic
        fun launch(context: Context, action: String = ACTION_OPEN_SPACE) {
            val intent = Intent(context, ParallelSpaceAuthActivity::class.java).apply {
                this.action = action
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            if (context is Activity) {
                val opts = ActivityOptions.makeCustomAnimation(
                    context,
                    R.anim.parallel_space_enter,
                    R.anim.parallel_space_home_exit,
                ).toBundle()
                context.startActivity(intent, opts)
            } else {
                context.startActivity(intent)
            }
        }
    }

    private enum class Mode {
        VERIFY_TO_OPEN,
        VERIFY_TO_CHANGE_PWD,
        VERIFY_TO_DELETE,
        SETUP_NEW_PWD_THEN_OPEN,
        SETUP_NEW_PWD_ONLY,
    }

    private var cancellationSignal: CancellationSignal? = null
    private lateinit var mode: Mode
    private lateinit var rootContainer: FrameLayout
    private var cardView: LinearLayout? = null
    private var destroyed = false
    private var promptShown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setDecorFitsSystemWindows(false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        val action = intent?.action ?: ACTION_OPEN_SPACE
        if (action == ACTION_OPEN_SPACE && !ParallelSpaceManager.isEnabled(this)) {
            Toast.makeText(this, R.string.parallel_space_disabled, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(0xE8111317.toInt())
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.ime()
                )
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        setContentView(rootContainer)

        promptShown = savedInstanceState?.getBoolean(STATE_PROMPT_SHOWN, false) ?: false

        val hasPwd = ParallelSpaceManager.hasPassword(this)
        mode = when (action) {
            ACTION_SET_PASSWORD ->
                if (hasPwd) Mode.VERIFY_TO_CHANGE_PWD else Mode.SETUP_NEW_PWD_ONLY
            ACTION_DELETE_SPACE -> Mode.VERIFY_TO_DELETE
            else ->
                if (hasPwd) Mode.VERIFY_TO_OPEN else Mode.SETUP_NEW_PWD_THEN_OPEN
        }

        if (mode == Mode.VERIFY_TO_DELETE && ParallelSpaceManager.getProfileUser(this) == null && !hasPwd) {
            Toast.makeText(this, R.string.parallel_space_no_profile, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        if (mode == Mode.VERIFY_TO_DELETE && !hasPwd) {
            confirmDeleteSpace()
            return
        }

        when (mode) {
            Mode.SETUP_NEW_PWD_THEN_OPEN, Mode.SETUP_NEW_PWD_ONLY -> showSetPasswordCard()
            else -> {
                if (promptShown) showPasswordVerifyCard() else beginVerification()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_PROMPT_SHOWN, promptShown)
    }

    override fun onDestroy() {
        destroyed = true
        cancellationSignal?.cancel()
        super.onDestroy()
    }

    private fun beginVerification() {
        if (canUseBiometric()) {
            promptShown = true
            showBiometricPrompt()
        } else {
            showPasswordVerifyCard()
        }
    }

    private fun canUseBiometric(): Boolean {
        if (!ParallelSpaceManager.isBiometricEnabled(this)) return false
        val bm = getSystemService(BiometricManager::class.java) ?: return false
        val authenticators =
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.BIOMETRIC_WEAK
        return bm.canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS
    }

    private fun showBiometricPrompt() {
        cancellationSignal?.cancel()
        val signal = CancellationSignal()
        cancellationSignal = signal

        val prompt = BiometricPrompt.Builder(this)
            .setTitle(getString(R.string.parallel_space_auth_title))
            .setSubtitle(getString(R.string.parallel_space_auth_subtitle))
            .setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.BIOMETRIC_WEAK
            )
            .setNegativeButton(
                getString(R.string.parallel_space_use_password),
                mainExecutor,
            ) { _, _ ->
                if (!destroyed) showPasswordVerifyCard()
            }
            .build()

        prompt.authenticate(
            signal,
            mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (!destroyed) {
                        ParallelSpaceManager.clearFailedAttempts(applicationContext)
                        onVerified()
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (destroyed) return
                    when (errorCode) {
                        BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED,
                        BiometricPrompt.BIOMETRIC_ERROR_CANCELED -> finish()
                        else -> showPasswordVerifyCard()
                    }
                }
            },
        )
    }

    private fun onVerified() {
        when (mode) {
            Mode.VERIFY_TO_OPEN -> unlockAndOpenSpace()
            Mode.VERIFY_TO_CHANGE_PWD -> showSetPasswordCard()
            Mode.VERIFY_TO_DELETE -> confirmDeleteSpace()
            else -> finish()
        }
    }

    private fun showPasswordVerifyCard() {
        val isChange = mode == Mode.VERIFY_TO_CHANGE_PWD
        val title = if (isChange) {
            getString(R.string.parallel_space_verify_current_title)
        } else {
            getString(R.string.parallel_space_auth_title)
        }
        val subtitle = getString(R.string.parallel_space_auth_subtitle)

        val card = buildCard()
        card.addView(buildLockHeader(title, subtitle))

        val input = buildPasswordField(getString(R.string.parallel_space_password_hint))
        card.addView(input, matchWrapMarginTop(20))

        val errorText = TextView(this).apply {
            setTextColor(0xFFF0A1A1.toInt())
            textSize = 13f
            visibility = View.GONE
            gravity = Gravity.CENTER_HORIZONTAL
        }
        card.addView(errorText, matchWrapMarginTop(10))

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val cancelBtn = buildSecondaryButton(getString(android.R.string.cancel)) { finish() }
        val verifyBtn = buildPrimaryButton(getString(android.R.string.ok)) {}

        val showLockout = { remainingMs: Long ->
            val secs = ((remainingMs + 999L) / 1000L).coerceAtLeast(1L)
            errorText.text = getString(R.string.parallel_space_lockout, secs)
            errorText.visibility = View.VISIBLE
        }

        val submit = {
            val remaining = ParallelSpaceManager.getLockoutRemainingMs(applicationContext)
            if (remaining > 0L) {
                showLockout(remaining)
                shake(card)
            } else {
                val entered = input.text?.toString().orEmpty()
                if (entered.isEmpty()) {
                    errorText.text = getString(R.string.parallel_space_password_wrong)
                    errorText.visibility = View.VISIBLE
                    shake(card)
                } else {
                    verifyBtn.isEnabled = false
                    ParallelSpaceManager.ioExecutor.execute {
                        val ok = ParallelSpaceManager.verifyPassword(applicationContext, entered)
                        val lockoutAfter = if (ok) 0L else ParallelSpaceManager.getLockoutRemainingMs(applicationContext)
                        runOnUiThread {
                            if (destroyed) return@runOnUiThread
                            verifyBtn.isEnabled = true
                            if (ok) {
                                hideKeyboard(input)
                                onVerified()
                            } else {
                                input.setText("")
                                if (lockoutAfter > 0L) {
                                    showLockout(lockoutAfter)
                                } else {
                                    errorText.text = getString(R.string.parallel_space_password_wrong)
                                    errorText.visibility = View.VISIBLE
                                }
                                shake(card)
                            }
                        }
                    }
                }
            }
        }
        verifyBtn.setOnClickListener { submit() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else {
                false
            }
        }

        if (canUseBiometric()) {
            val bioBtn = buildSecondaryButton(getString(R.string.parallel_space_use_fingerprint)) {
                hideKeyboard(input)
                showBiometricPrompt()
            }
            buttons.addView(bioBtn, LinearLayout.LayoutParams(0, wrap(), 1f))
        } else {
            buttons.addView(cancelBtn, LinearLayout.LayoutParams(0, wrap(), 1f))
        }
        buttons.addView(spaceWidth(10))
        buttons.addView(verifyBtn, LinearLayout.LayoutParams(0, wrap(), 1f))
        card.addView(buttons, matchWrapMarginTop(22))

        swapCard(card)
        focusAndShowKeyboard(input)
    }

    private fun showSetPasswordCard() {
        val changing = ParallelSpaceManager.hasPassword(this)
        val title = if (changing) {
            getString(R.string.parallel_space_change_password_title)
        } else {
            getString(R.string.parallel_space_set_password_title)
        }
        val subtitle = getString(R.string.parallel_space_set_password_subtitle)

        val card = buildCard()
        card.addView(buildLockHeader(title, subtitle))

        val firstInput = buildPasswordField(getString(R.string.parallel_space_password_hint)).apply {
            imeOptions = EditorInfo.IME_ACTION_NEXT
        }
        val confirmInput = buildPasswordField(getString(R.string.parallel_space_confirm_password_hint)).apply {
            imeOptions = EditorInfo.IME_ACTION_DONE
        }
        card.addView(firstInput, matchWrapMarginTop(20))
        card.addView(confirmInput, matchWrapMarginTop(12))

        val errorText = TextView(this).apply {
            setTextColor(0xFFF0A1A1.toInt())
            textSize = 13f
            visibility = View.GONE
            gravity = Gravity.CENTER_HORIZONTAL
        }
        card.addView(errorText, matchWrapMarginTop(10))

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val cancelBtn = buildSecondaryButton(getString(android.R.string.cancel)) { finish() }
        val saveBtn = buildPrimaryButton(getString(android.R.string.ok)) {}

        val submit = {
            val pwd = firstInput.text?.toString().orEmpty()
            val confirm = confirmInput.text?.toString().orEmpty()
            when {
                pwd.length < 4 -> {
                    errorText.text = getString(R.string.parallel_space_password_too_short)
                    errorText.visibility = View.VISIBLE
                    shake(card)
                }
                pwd != confirm -> {
                    errorText.text = getString(R.string.parallel_space_password_mismatch)
                    errorText.visibility = View.VISIBLE
                    shake(card)
                }
                else -> {
                    saveBtn.isEnabled = false
                    ParallelSpaceManager.ioExecutor.execute {
                        val ok = ParallelSpaceManager.setPassword(applicationContext, pwd)
                        runOnUiThread {
                            if (destroyed) return@runOnUiThread
                            saveBtn.isEnabled = true
                            if (!ok) {
                                errorText.text = getString(R.string.parallel_space_password_wrong)
                                errorText.visibility = View.VISIBLE
                                return@runOnUiThread
                            }
                            hideKeyboard(confirmInput)
                            Toast.makeText(
                                this,
                                R.string.parallel_space_password_saved,
                                Toast.LENGTH_SHORT,
                            ).show()
                            if (mode == Mode.SETUP_NEW_PWD_THEN_OPEN) {
                                unlockAndOpenSpace()
                            } else {
                                finish()
                            }
                        }
                    }
                }
            }
        }
        saveBtn.setOnClickListener { submit() }
        confirmInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else {
                false
            }
        }

        buttons.addView(cancelBtn, LinearLayout.LayoutParams(0, wrap(), 1f))
        buttons.addView(spaceWidth(10))
        buttons.addView(saveBtn, LinearLayout.LayoutParams(0, wrap(), 1f))
        card.addView(buttons, matchWrapMarginTop(22))

        swapCard(card)
        focusAndShowKeyboard(firstInput)
    }

    private fun unlockAndOpenSpace() {
        val card = buildCard().apply { gravity = Gravity.CENTER_HORIZONTAL }
        val progress = ProgressBar(this).apply { isIndeterminate = true }
        card.addView(progress, LinearLayout.LayoutParams(dp(40), dp(40)))
        val label = TextView(this).apply {
            text = getString(R.string.parallel_space_preparing)
            setTextColor(0xFFECECF1.toInt())
            textSize = 15f
            gravity = Gravity.CENTER
        }
        card.addView(label, matchWrapMarginTop(16))
        swapCard(card)

        val appCtx = applicationContext
        ParallelSpaceManager.ioExecutor.execute {
            val handle = ParallelSpaceManager.unlockProfile(appCtx)
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                if (handle == null) {
                    val exists = ParallelSpaceManager.getProfileUser(appCtx) != null
                    Toast.makeText(
                        this,
                        if (exists) R.string.parallel_space_unlock_failed else R.string.parallel_space_create_failed,
                        Toast.LENGTH_LONG,
                    ).show()
                    finish()
                    return@runOnUiThread
                }
                val opts = ActivityOptions.makeCustomAnimation(
                    this,
                    R.anim.parallel_space_enter,
                    R.anim.parallel_space_home_exit,
                ).toBundle()
                startActivity(Intent(this, ParallelSpaceActivity::class.java), opts)
                finish()
            }
        }
    }

    private fun confirmDeleteSpace() {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(R.string.parallel_space_delete_title)
            .setMessage(R.string.parallel_space_delete_message)
            .setPositiveButton(R.string.parallel_space_delete_confirm) { _, _ ->
                val appCtx = applicationContext
                ParallelSpaceManager.ioExecutor.execute {
                    val deleted = ParallelSpaceManager.deleteProfile(appCtx)
                    runOnUiThread {
                        if (destroyed) return@runOnUiThread
                        Toast.makeText(
                            this,
                            if (deleted) R.string.parallel_space_deleted else R.string.parallel_space_delete_failed,
                            Toast.LENGTH_SHORT,
                        ).show()
                        finish()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun buildCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(26), dp(24), dp(24))
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(0xFF1B1E24.toInt())
                setStroke(dp(1), 0x1FFFFFFF)
            }
        }
    }

    private fun buildLockHeader(title: String, subtitle: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val icon = ImageView(this@ParallelSpaceAuthActivity).apply {
                setImageResource(R.drawable.ic_parallel_space_lock)
                setColorFilter(0xFFB1C8F0.toInt())
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xFF22324A.toInt())
                }
            }
            addView(icon, LinearLayout.LayoutParams(dp(52), dp(52)))

            val titleView = TextView(this@ParallelSpaceAuthActivity).apply {
                text = title
                setTextColor(0xFFECECF1.toInt())
                textSize = 20f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
            }
            addView(titleView, matchWrapMarginTop(14))

            val subView = TextView(this@ParallelSpaceAuthActivity).apply {
                text = subtitle
                setTextColor(0xFF9E9EAE.toInt())
                textSize = 13f
                gravity = Gravity.CENTER
            }
            addView(subView, matchWrapMarginTop(6))
        }
    }

    private fun buildPasswordField(hintText: String): EditText {
        return EditText(this).apply {
            hint = hintText
            setHintTextColor(0xFF7C8292.toInt())
            setTextColor(0xFFECECF1.toInt())
            textSize = 16f
            singleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            transformationMethod = PasswordTransformationMethod.getInstance()
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xFF252932.toInt())
                setStroke(dp(1), 0x1FFFFFFF)
            }
        }
    }

    private fun EditText.singleLine() {
        maxLines = 1
        isSingleLine = true
    }

    private fun buildPrimaryButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(0xFF10243F.toInt())
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xFFB1C8F0.toInt())
            }
            setOnClickListener { onClick() }
        }
    }

    private fun buildSecondaryButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(0xFFECECF1.toInt())
            textSize = 15f
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xFF252932.toInt())
                setStroke(dp(1), 0x1FFFFFFF)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun swapCard(card: LinearLayout) {
        cardView?.let { rootContainer.removeView(it) }
        cardView = card
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER,
        ).apply {
            marginStart = dp(24)
            marginEnd = dp(24)
        }
        card.alpha = 0f
        card.scaleX = 0.94f
        card.scaleY = 0.94f
        rootContainer.addView(card, lp)
        card.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(220L)
            .start()
    }

    private fun shake(view: View) {
        view.animate().cancel()
        view.translationX = 0f
        view.animate().translationX(dp(12).toFloat()).setDuration(55L)
            .withEndAction {
                view.animate().translationX(-dp(10).toFloat()).setDuration(55L)
                    .withEndAction {
                        view.animate().translationX(dp(6).toFloat()).setDuration(50L)
                            .withEndAction {
                                view.animate().translationX(0f).setDuration(45L).start()
                            }.start()
                    }.start()
            }.start()
    }

    private fun focusAndShowKeyboard(editText: EditText) {
        editText.postDelayed({
            if (destroyed) return@postDelayed
            editText.requestFocus()
            val imm = getSystemService(InputMethodManager::class.java)
            imm?.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT)
        }, 120L)
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun matchWrapMarginTop(topDp: Int) =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(topDp) }

    private fun spaceWidth(widthDp: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(widthDp), 1)
    }

    private fun wrap() = LinearLayout.LayoutParams.WRAP_CONTENT

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
}
