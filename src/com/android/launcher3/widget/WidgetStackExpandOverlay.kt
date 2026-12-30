/*
 * Copyright (C) 2026 Lunaris CLO
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.launcher3.widget

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.android.launcher3.AbstractFloatingView
import com.android.launcher3.Launcher
import com.android.launcher3.R
import com.android.launcher3.model.data.LauncherAppWidgetInfo
import com.android.launcher3.views.BaseDragLayer
import com.android.launcher3.widget.AlaiWidgetStackPhysics.ExpandConfig
import com.android.launcher3.widget.AlaiWidgetStackPhysics.SpringSpec
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Fullscreen blurred stack expansion and arrange overlay matching Alai widget stack
 * `StackExpandLayer`, `StackGridContainer` and `StackExpandController`.
 */
@SuppressLint("ViewConstructor")
class WidgetStackExpandOverlay(
    private val launcher: Launcher,
    private val stackView: WidgetStackView,
) : AbstractFloatingView(launcher, null) {

    private var density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(launcher).scaledTouchSlop
    private val longPressTimeoutMs = ViewConfiguration.getLongPressTimeout().toLong()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val backdropView: View
    private val scrollView: ScrollView
    private val column: StackColumn
    private val topButtonBar: FrameLayout
    private val addButton: FrameLayout
    private val doneButton: TextView

    private var blurredBackdropNode: RenderNode? = null
    private var backdropAlpha = 0f
    private var backdropAnimator: ValueAnimator? = null
    private var isClosing = false
    private var restoredToHost = false
    private var deleteDialog: AlertDialog? = null

    private var lastUiMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
    private var lastWidth = 0
    private var lastHeight = 0
    private var lastInsetTop = 0

    private val cardWrappers = ArrayList<FrameLayout>()
    private val cardViews = ArrayList<View>()
    private val cardInfos = ArrayList<LauncherAppWidgetInfo>()
    private var originalTopView: View? = null

    private var expandConfig: ExpandConfig = resolveConfig(resources.displayMetrics.heightPixels)

    private var cardWidthPx = 0
    private var cardHeightPx = 0
    private var itemMarginPx = 0
    private var badgeSizePx = 0
    private var badgeTouchExpandPx = 0

    private val springMap = HashMap<Pair<View, DynamicAnimation.ViewProperty>, SpringAnimation>()
    private val delayedSpringRunnables = HashMap<Pair<View, DynamicAnimation.ViewProperty>, Runnable>()

    init {
        setWillNotDraw(false)
        isClickable = true
        isFocusableInTouchMode = true
        clipChildren = false
        clipToPadding = false

        refreshDimens()

        backdropView = object : View(launcher) {
            override fun onDraw(canvas: Canvas) {
                if (backdropAlpha <= 0.004f) return
                val node = blurredBackdropNode
                if (node != null && node.hasDisplayList()) {
                    node.alpha = backdropAlpha
                    canvas.drawRenderNode(node)
                }
                val scrimAlpha = ((AlaiWidgetStackPhysics.BACKDROP_SCRIM_COLOR ushr 24) * backdropAlpha).roundToInt()
                canvas.drawColor((scrimAlpha shl 24) or (AlaiWidgetStackPhysics.BACKDROP_SCRIM_COLOR and 0x00FFFFFF))
            }
        }
        backdropView.setOnClickListener { collapseAndCommit(originalTopView) }
        backdropView.contentDescription = launcher.getString(R.string.expand_widget_stack)
        addView(backdropView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        column = StackColumn(launcher)
        scrollView = object : ScrollView(launcher) {
            override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
                super.onScrollChanged(l, t, oldl, oldt)
                column.updateEdgeFade(t, height)
            }
        }.apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_ALWAYS
            clipChildren = false
            clipToPadding = false
            addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        addView(scrollView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        topButtonBar = FrameLayout(launcher).apply {
            alpha = 0f
            visibility = INVISIBLE
        }
        val barMarginH = dp(AlaiWidgetStackPhysics.EXPAND_BTN_BAR_MARGIN_DP).roundToInt()
        val barLp = FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP).apply {
            marginStart = barMarginH
            marginEnd = barMarginH
            topMargin = dp(AlaiWidgetStackPhysics.EXPAND_TOP_MARGIN_DP).roundToInt()
        }

        val btnW = dp(AlaiWidgetStackPhysics.EXPAND_BTN_WIDTH_DP).roundToInt()
        val btnH = dp(AlaiWidgetStackPhysics.EXPAND_BTN_HEIGHT_DP).roundToInt()
        val btnRadius = btnH / 2f

        addButton = FrameLayout(launcher).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = btnRadius
                setColor(AlaiWidgetStackPhysics.EXPAND_BTN_ADD_BG)
                setStroke(max(1, dp(0.75f).roundToInt()), 0x33FFFFFF)
            }
            clipToOutline = true
            outlineProvider = roundRectProvider(btnRadius)
            isClickable = true
            isFocusable = true
            contentDescription = launcher.getString(R.string.add_widget_to_stack)
            val icon = ImageView(launcher).apply {
                setImageResource(R.drawable.ic_plus)
                setColorFilter(Color.WHITE)
            }
            val iconSize = dp(20f).roundToInt()
            addView(icon, FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER))
            setOnClickListener {
                val stackInfo = stackView.stackInfo
                handleClose(animate = false)
                if (stackInfo != null) {
                    launcher.startWidgetStackPicker(null, stackInfo)
                }
            }
        }
        topButtonBar.addView(addButton, FrameLayout.LayoutParams(btnW, btnH, Gravity.START or Gravity.CENTER_VERTICAL))

        doneButton = TextView(launcher).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = btnRadius
                setColor(AlaiWidgetStackPhysics.EXPAND_BTN_APPLY_BG)
            }
            clipToOutline = true
            outlineProvider = roundRectProvider(btnRadius)
            text = launcher.getString(R.string.widget_stack_done)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            maxLines = 1
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setAutoSizeTextTypeUniformWithConfiguration(8, 16, 1, TypedValue.COMPLEX_UNIT_SP)
            isClickable = true
            isFocusable = true
            setOnClickListener { collapseAndCommit(originalTopView) }
        }
        topButtonBar.addView(doneButton, FrameLayout.LayoutParams(btnW, btnH, Gravity.END or Gravity.CENTER_VERTICAL))
        addView(topButtonBar, barLp)

        setOnApplyWindowInsetsListener { _, insets ->
            val top = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            ).top
            if (top != lastInsetTop) {
                lastInsetTop = top
                updateTopBarMargin()
            }
            insets
        }
    }

    private fun dp(value: Float): Float = value * density

    private fun roundRectProvider(radius: Float): ViewOutlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radius)
        }
    }

    private fun refreshDimens() {
        density = resources.displayMetrics.density
        itemMarginPx = dp(AlaiWidgetStackPhysics.EXPAND_ITEM_MARGIN_DP).roundToInt()
        badgeSizePx = dp(AlaiWidgetStackPhysics.EXPAND_BADGE_SIZE_DP).roundToInt()
        badgeTouchExpandPx = dp(AlaiWidgetStackPhysics.EXPAND_BADGE_TOUCH_EXPAND_DP).roundToInt()
        computeCardDimensions()
        expandConfig = resolveConfig(if (height > 0) height else resources.displayMetrics.heightPixels)
    }

    private fun resolveConfig(viewportHeightPx: Int): ExpandConfig {
        val stack = stackView.stackInfo
        val spanX = stack?.spanX ?: 2
        val spanY = stack?.spanY ?: 2
        return AlaiWidgetStackPhysics.resolveExpandConfig(spanX, spanY, viewportHeightPx, density)
    }

    /**
     * Recompute card width/height from the live stack view and DeviceProfile so orientation,
     * density, fold/unfold or launcher grid changes adapt automatically.
     */
    private fun computeCardDimensions() {
        val stack = stackView.stackInfo
        val dpProfile = launcher.deviceProfile
        val maxAvailWidth = ((if (width > 0) width else resources.displayMetrics.widthPixels) - dp(48f)).toInt()
            .coerceAtLeast(dp(120f).roundToInt())
        val baseW = when {
            stackView.width > 0 -> stackView.width
            stack != null && dpProfile != null -> {
                (dpProfile.workspaceProfile.cellWidthPx * max(1, stack.spanX))
                    .coerceAtLeast(dp(120f).roundToInt())
            }
            else -> dp(180f).roundToInt()
        }
        val baseH = when {
            stackView.height > 0 -> stackView.height
            stack != null && dpProfile != null -> {
                (dpProfile.workspaceProfile.cellHeightPx * max(1, stack.spanY))
                    .coerceAtLeast(dp(100f).roundToInt())
            }
            else -> dp(180f).roundToInt()
        }
        if (baseW > maxAvailWidth) {
            val ratio = maxAvailWidth.toFloat() / baseW.toFloat()
            cardWidthPx = maxAvailWidth
            cardHeightPx = (baseH * ratio).roundToInt().coerceAtLeast(dp(80f).roundToInt())
        } else {
            cardWidthPx = baseW
            cardHeightPx = baseH
        }
    }

    private fun updateTopBarMargin() {
        val lp = topButtonBar.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val barMarginH = dp(AlaiWidgetStackPhysics.EXPAND_BTN_BAR_MARGIN_DP).roundToInt()
        lp.marginStart = barMarginH
        lp.marginEnd = barMarginH
        lp.topMargin = lastInsetTop + dp(AlaiWidgetStackPhysics.EXPAND_TOP_MARGIN_DP).roundToInt()
        topButtonBar.layoutParams = lp
    }

    private fun captureBlurredBackdrop() {
        if (width <= 0 || height <= 0) return
        val savedVis = visibility
        try {
            val node = RenderNode("AlaiWidgetStackBlurBackdrop")
            node.setPosition(0, 0, width, height)
            val blurPx = dp(AlaiWidgetStackPhysics.BACKDROP_BLUR_DP)
            node.setRenderEffect(RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP))
            visibility = INVISIBLE
            val canvas = node.beginRecording(width, height)
            try {
                launcher.dragLayer.draw(canvas)
            } finally {
                node.endRecording()
            }
            blurredBackdropNode?.discardDisplayList()
            blurredBackdropNode = node
        } catch (t: Throwable) {
            Log.w(TAG, "Backdrop blur capture failed, falling back to scrim", t)
            blurredBackdropNode = null
        } finally {
            visibility = savedVis
        }
    }

    private fun releaseBackdrop() {
        blurredBackdropNode?.discardDisplayList()
        blurredBackdropNode = null
    }

    private fun resolveCardRadius(): Float {
        val enforced = RoundedCornerEnforcement.computeEnforcedRadius(launcher)
        return if (enforced > 0f) enforced else dp(AlaiWidgetStackPhysics.DEFAULT_CARD_RADIUS_DP)
    }

    fun show() {
        val dl = launcher.dragLayer
        val lp = BaseDragLayer.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        lp.ignoreInsets = true
        dl.addView(this, lp)
        mIsOpen = true
        requestFocus()
        requestApplyInsets()

        val initialTop = stackView.getActiveWidgetView()
        originalTopView = initialTop

        val handedOff = stackView.beginReparent()
        if (handedOff.isEmpty()) {
            finishRemove(restoreToHost = false)
            return
        }

        val radius = resolveCardRadius()
        val stack = stackView.stackInfo
        val startLocations = HashMap<View, IntArray>(handedOff.size)
        for (v in handedOff) {
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            startLocations[v] = loc
        }

        val hostLoc = IntArray(2)
        stackView.getLocationOnScreen(hostLoc)

        refreshDimens()
        val showAdd = (stack?.getWidgets()?.size ?: handedOff.size) < com.android.launcher3.model.data.WidgetStackInfo.MAX_STACK_SIZE
        addButton.visibility = if (showAdd) VISIBLE else GONE

        column.removeAllViews()
        cardWrappers.clear()
        cardViews.clear()
        cardInfos.clear()

        for (widgetView in handedOff) {
            val info = widgetView.tag as? LauncherAppWidgetInfo ?: continue
            val wrapper = createCardWrapper(widgetView, info, radius)
            cardWrappers.add(wrapper)
            cardViews.add(widgetView)
            cardInfos.add(info)
            column.addView(wrapper, ViewGroup.LayoutParams(cardWidthPx, cardHeightPx))
        }

        if (cardWrappers.isEmpty()) {
            stackView.endReparent(handedOff, stackView.currentPage)
            restoredToHost = true
            finishRemove(restoreToHost = false)
            return
        }

        // Fade backdrop in with Alai spring (damping=0.9, response=0.3s) -> ~280ms smooth reveal
        animateBackdropTo(1f, durationMs = 260L)
        showTopButtons()

        // Measure & launch staggered shared-element expand springs after first layout pass.
        post {
            if (isClosing || restoredToHost || !isAttachedToWindow) return@post
            refreshDimens()
            val viewportH = if (height > 0) height else resources.displayMetrics.heightPixels
            val viewportW = if (width > 0) width else resources.displayMetrics.widthPixels
            val itemScaledH = (cardHeightPx * expandConfig.itemScale).roundToInt()
            val step = itemScaledH + itemMarginPx
            val topStart = (expandConfig.top.paddingPx + expandConfig.top.layoutOffsetPx).roundToInt()
            val bottomPad = expandConfig.bottom.paddingPx.roundToInt()
            val anchorIdx = cardViews.indexOf(initialTop).coerceAtLeast(0)
            val totalContentH = cardWrappers.size * itemScaledH +
                max(0, cardWrappers.size - 1) * itemMarginPx + topStart + bottomPad
            val maxScrollY = max(0, totalContentH - viewportH)
            val anchorTop = topStart + anchorIdx * step
            val idealScrollY = anchorTop - (viewportH / 2 - itemScaledH / 2)
            val targetScrollY = idealScrollY.coerceIn(0, maxScrollY)
            val viewportCenterY = targetScrollY + viewportH / 2f

            scrollView.scrollTo(0, targetScrollY)
            val containerLoc = IntArray(2)
            column.getLocationOnScreen(containerLoc)

            for (i in cardWrappers.indices) {
                val wrapper = cardWrappers[i]
                val widgetView = cardViews[i]
                val startLoc = startLocations[widgetView] ?: hostLoc
                val rectLeft = (viewportW - cardWidthPx) / 2
                val rectTop = topStart + i * step
                val startTx = (startLoc[0] - containerLoc[0] - rectLeft).toFloat()
                val startTy = (startLoc[1] - containerLoc[1] - rectTop).toFloat()
                val childCenterY = rectTop + cardHeightPx / 2f
                val fade = AlaiWidgetStackPhysics.calculateEdgeFade(
                    childCenterY = childCenterY,
                    viewportCenterY = viewportCenterY,
                    viewportHeight = viewportH.toFloat(),
                    config = expandConfig,
                )
                val targetScale = fade.scale * expandConfig.itemScale
                wrapper.translationX = startTx
                wrapper.translationY = startTy
                wrapper.translationZ = -abs(i - anchorIdx).toFloat()
                wrapper.scaleX = widgetView.scaleX.coerceAtLeast(0.7f)
                wrapper.scaleY = widgetView.scaleY.coerceAtLeast(0.7f)
                wrapper.rotation = widgetView.rotation
                wrapper.alpha = widgetView.alpha.coerceIn(0.2f, 1f)
                applyViewBlur(wrapper, 0f)

                // Reset inner child transform so wrapper owns the animated transform.
                widgetView.translationX = 0f
                widgetView.translationY = 0f
                widgetView.scaleX = 1f
                widgetView.scaleY = 1f
                widgetView.rotation = 0f
                widgetView.alpha = 1f
                widgetView.setRenderEffect(null)

                animateSpring(wrapper, DynamicAnimation.TRANSLATION_X, 0f, AlaiWidgetStackPhysics.EXPAND_TRANS_X)
                animateSpring(wrapper, DynamicAnimation.TRANSLATION_Y, fade.translationY, AlaiWidgetStackPhysics.EXPAND_TRANS_Y)
                animateSpring(wrapper, DynamicAnimation.SCALE_X, targetScale, AlaiWidgetStackPhysics.EXPAND_DEFAULT)
                animateSpring(wrapper, DynamicAnimation.SCALE_Y, targetScale, AlaiWidgetStackPhysics.EXPAND_DEFAULT)
                animateSpring(wrapper, DynamicAnimation.ROTATION, 0f, AlaiWidgetStackPhysics.EXPAND_DEFAULT)
                animateSpring(wrapper, DynamicAnimation.ALPHA, fade.alpha, AlaiWidgetStackPhysics.EXPAND_ALPHA)
                animateSpring(wrapper, DynamicAnimation.TRANSLATION_Z, fade.translationZ, AlaiWidgetStackPhysics.EXPAND_TRANS_Z)
                applyViewBlur(wrapper, fade.blurPx)
            }
            column.updateEdgeFade(targetScrollY, viewportH)
        }
    }

    private fun createCardWrapper(
        widgetView: View,
        info: LauncherAppWidgetInfo,
        radius: Float,
    ): FrameLayout {
        val wrapper = FrameLayout(launcher).apply {
            clipChildren = false
            clipToPadding = false
            tag = info
        }
        val cardFrame = FrameLayout(launcher).apply {
            clipToOutline = true
            outlineProvider = roundRectProvider(radius)
            addView(widgetView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            // Intercept clicks/touches inside arrange mode so widgets don't launch mid-reorder.
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        wrapper.addView(cardFrame, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val badge = RemoveBadgeView(launcher).apply {
            tag = TAG_DELETE_BADGE
            contentDescription = launcher.getString(R.string.widget_stack_remove_item)
            isClickable = true
            val offset = -dp(AlaiWidgetStackPhysics.EXPAND_BADGE_OFFSET_DP).roundToInt()
            layoutParams = FrameLayout.LayoutParams(badgeSizePx, badgeSizePx, Gravity.TOP or Gravity.END).apply {
                topMargin = offset
                marginEnd = offset
            }
            setOnClickListener { confirmRemoveCard(wrapper, widgetView, info) }
        }
        wrapper.addView(badge)
        updateBadgeInverseScale(wrapper)
        return wrapper
    }

    private fun updateBadgeInverseScale(wrapper: View) {
        val badge = wrapper.findViewWithTag<View>(TAG_DELETE_BADGE) ?: return
        val s = expandConfig.itemScale
        if (s > 0.01f) {
            badge.scaleX = 1f / s
            badge.scaleY = 1f / s
        }
    }

    private fun confirmRemoveCard(wrapper: FrameLayout, widgetView: View, info: LauncherAppWidgetInfo) {
        if (isClosing || deleteDialog?.isShowing == true) return
        deleteDialog = AlertDialog.Builder(launcher)
            .setMessage(R.string.widget_stack_remove_confirm)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.remove_drop_target_label) { _, _ ->
                performDeleteCard(wrapper, widgetView, info)
            }
            .create()
            .also { it.show() }
    }

    private fun performDeleteCard(wrapper: FrameLayout, widgetView: View, info: LauncherAppWidgetInfo) {
        val idx = cardWrappers.indexOf(wrapper)
        if (idx < 0) return

        // Alai delete animation: alpha -> 0, scale -> 0.5 (damping=1.0, response=0.33s)
        animateSpring(wrapper, DynamicAnimation.ALPHA, 0f, AlaiWidgetStackPhysics.GRID_DELETE)
        animateSpring(wrapper, DynamicAnimation.SCALE_X, AlaiWidgetStackPhysics.EXPAND_DELETE_SCALE, AlaiWidgetStackPhysics.GRID_DELETE)
        animateSpring(
            wrapper,
            DynamicAnimation.SCALE_Y,
            AlaiWidgetStackPhysics.EXPAND_DELETE_SCALE,
            AlaiWidgetStackPhysics.GRID_DELETE,
            onEnd = {
                if (restoredToHost) return@animateSpring
                val currentIdx = cardWrappers.indexOf(wrapper)
                if (currentIdx < 0) return@animateSpring
                cancelSpringsFor(wrapper)
                column.removeView(wrapper)
                cardWrappers.removeAt(currentIdx)
                cardViews.removeAt(currentIdx)
                cardInfos.removeAt(currentIdx)
                (widgetView.parent as? ViewGroup)?.removeView(widgetView)
                if (originalTopView === widgetView) {
                    originalTopView = cardViews.firstOrNull()
                }
                // Remove from stack DB immediately.
                val stack = stackView.stackInfo
                if (stack != null) {
                    if (cardViews.isEmpty()) {
                        finishRemove(restoreToHost = false)
                        launcher.removeItem(stackView, stack, true, "User removed last widget from stack")
                        return@animateSpring
                    }
                    stack.removeWidget(info)
                    launcher.modelWriter.deleteWidgetInfo(
                        info,
                        launcher.appWidgetHolder,
                        "User removed widget from stack",
                    )
                    stack.getWidgets().forEach { launcher.modelWriter.updateItemInDatabase(it) }
                    launcher.modelWriter.updateItemInDatabase(stack)
                }
                addButton.visibility =
                    if (cardViews.size < com.android.launcher3.model.data.WidgetStackInfo.MAX_STACK_SIZE) {
                        VISIBLE
                    } else {
                        GONE
                    }
                column.requestLayout()
                column.post { column.updateEdgeFade(scrollView.scrollY, scrollView.height) }
            },
        )
    }

    private fun showTopButtons() {
        cancelSpringsFor(topButtonBar)
        topButtonBar.alpha = 0f
        topButtonBar.visibility = VISIBLE
        addButton.isEnabled = true
        doneButton.isEnabled = true
        animateSpring(topButtonBar, DynamicAnimation.ALPHA, 1f, AlaiWidgetStackPhysics.TOP_BTN_ENTER)
    }

    private fun hideTopButtons() {
        if (topButtonBar.visibility != VISIBLE) return
        addButton.isEnabled = false
        doneButton.isEnabled = false
        animateSpring(
            topButtonBar,
            DynamicAnimation.ALPHA,
            0f,
            AlaiWidgetStackPhysics.TOP_BTN_DISMISS,
            onEnd = { topButtonBar.visibility = GONE },
        )
    }

    private fun animateBackdropTo(target: Float, durationMs: Long, onEnd: (() -> Unit)? = null) {
        backdropAnimator?.cancel()
        backdropAnimator = ValueAnimator.ofFloat(backdropAlpha, target).apply {
            duration = durationMs
            addUpdateListener { anim ->
                backdropAlpha = anim.animatedValue as Float
                backdropView.invalidate()
            }
            if (onEnd != null) {
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        onEnd()
                    }
                })
            }
            start()
        }
    }

    private fun collapseAndCommit(targetTopView: View?) {
        if (isClosing) return
        isClosing = true
        deleteDialog?.dismiss()
        deleteDialog = null
        hideTopButtons()
        mainHandler.removeCallbacksAndMessages(null)

        val targetIdx = cardViews.indexOf(targetTopView).let { if (it >= 0) it else 0 }
        val hostLoc = IntArray(2)
        stackView.getLocationOnScreen(hostLoc)
        val colLoc = IntArray(2)
        column.getLocationOnScreen(colLoc)

        if (cardWrappers.isEmpty()) {
            finishRemove(restoreToHost = true, targetIndex = 0)
            return
        }

        val viewportW = if (width > 0) width else resources.displayMetrics.widthPixels
        var remaining = cardWrappers.size
        var finished = false
        val completeCollapse = {
            if (!finished) {
                finished = true
                finishRemove(restoreToHost = true, targetIndex = targetIdx)
            }
        }

        for (i in cardWrappers.indices) {
            val wrapper = cardWrappers[i]
            val rectLeft = (viewportW - cardWidthPx) / 2
            val targetTx = (hostLoc[0] - colLoc[0] - rectLeft).toFloat()
            val targetTy = (hostLoc[1] - colLoc[1] - wrapper.top).toFloat()
            val isTarget = i == targetIdx
            wrapper.translationZ = if (isTarget) 3f else 0f
            applyViewBlur(wrapper, 0f)

            animateSpring(wrapper, DynamicAnimation.TRANSLATION_X, targetTx, AlaiWidgetStackPhysics.COLLAPSE_RESTORE)
            animateSpring(wrapper, DynamicAnimation.TRANSLATION_Y, targetTy, AlaiWidgetStackPhysics.COLLAPSE_RESTORE)
            animateSpring(wrapper, DynamicAnimation.SCALE_X, 1f, AlaiWidgetStackPhysics.COLLAPSE_RESTORE)
            animateSpring(wrapper, DynamicAnimation.SCALE_Y, 1f, AlaiWidgetStackPhysics.COLLAPSE_RESTORE)
            animateSpring(wrapper, DynamicAnimation.ROTATION, 0f, AlaiWidgetStackPhysics.COLLAPSE_RESTORE)
            animateSpring(
                wrapper,
                DynamicAnimation.ALPHA,
                if (isTarget) 1f else 0f,
                AlaiWidgetStackPhysics.COLLAPSE_RESTORE,
                onEnd = {
                    remaining--
                    if (remaining <= 0) completeCollapse()
                },
            )
        }
        animateBackdropTo(0f, durationMs = AlaiWidgetStackPhysics.EXPAND_COLLAPSE_BACKDROP_MS)
        // Safety fallback so overlay can never stall open if a spring settles early/gets skipped.
        postDelayed({ completeCollapse() }, 700L)
    }

    override fun handleClose(animate: Boolean) {
        if (animate) {
            collapseAndCommit(originalTopView)
        } else {
            isClosing = true
            deleteDialog?.dismiss()
            deleteDialog = null
            finishRemove(restoreToHost = true, targetIndex = cardViews.indexOf(originalTopView).coerceAtLeast(0))
        }
    }

    private fun finishRemove(restoreToHost: Boolean, targetIndex: Int = 0) {
        mainHandler.removeCallbacksAndMessages(null)
        backdropAnimator?.cancel()
        backdropAnimator = null
        cancelAllSprings()
        if (restoreToHost && !restoredToHost) {
            restoredToHost = true
            for (i in cardViews.indices) {
                val v = cardViews[i]
                (v.parent as? ViewGroup)?.removeView(v)
                v.translationX = 0f
                v.translationY = 0f
                v.scaleX = 1f
                v.scaleY = 1f
                v.rotation = 0f
                v.alpha = 1f
                v.setRenderEffect(null)
            }
            stackView.endReparent(cardViews.toList(), targetIndex.coerceIn(0, max(0, cardViews.size - 1)))
        }
        releaseBackdrop()
        mIsOpen = false
        (parent as? BaseDragLayer<*>)?.removeView(this)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val sizeChanged = w != lastWidth || h != lastHeight
        lastWidth = w
        lastHeight = h
        if (sizeChanged) {
            refreshDimens()
            for (wrapper in cardWrappers) {
                wrapper.layoutParams = ViewGroup.LayoutParams(cardWidthPx, cardHeightPx)
                updateBadgeInverseScale(wrapper)
            }
            column.requestLayout()
            post {
                captureBlurredBackdrop()
                backdropView.invalidate()
                column.updateEdgeFade(scrollView.scrollY, scrollView.height)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val uiMode = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (uiMode != lastUiMode) {
            lastUiMode = uiMode
            deleteDialog?.dismiss()
            deleteDialog = null
        }
        refreshDimens()
        for (wrapper in cardWrappers) {
            wrapper.layoutParams = ViewGroup.LayoutParams(cardWidthPx, cardHeightPx)
            updateBadgeInverseScale(wrapper)
        }
        column.requestLayout()
        post {
            captureBlurredBackdrop()
            backdropView.invalidate()
            column.updateEdgeFade(scrollView.scrollY, scrollView.height)
        }
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacksAndMessages(null)
        backdropAnimator?.cancel()
        backdropAnimator = null
        deleteDialog?.dismiss()
        deleteDialog = null
        cancelAllSprings()
        if (!restoredToHost && cardViews.isNotEmpty()) {
            restoredToHost = true
            for (v in cardViews) {
                (v.parent as? ViewGroup)?.removeView(v)
                v.translationX = 0f
                v.translationY = 0f
                v.scaleX = 1f
                v.scaleY = 1f
                v.rotation = 0f
                v.alpha = 1f
                v.setRenderEffect(null)
            }
            stackView.endReparent(cardViews.toList(), cardViews.indexOf(originalTopView).coerceAtLeast(0))
        }
        releaseBackdrop()
        mIsOpen = false
        super.onDetachedFromWindow()
    }

    override fun isOfType(type: Int): Boolean = (type and TYPE_WIDGET_STACK_EXPAND) != 0

    override fun onControllerInterceptTouchEvent(ev: MotionEvent): Boolean = false

    private fun animateSpring(
        view: View,
        property: DynamicAnimation.ViewProperty,
        target: Float,
        spec: SpringSpec,
        onEnd: (() -> Unit)? = null,
    ) {
        val key = Pair(view, property)
        delayedSpringRunnables.remove(key)?.let { mainHandler.removeCallbacks(it) }
        val runStart = Runnable {
            delayedSpringRunnables.remove(key)
            springMap.remove(key)?.cancel()
            val anim = SpringAnimation(view, property).apply {
                spring = SpringForce(target).apply {
                    stiffness = spec.stiffness
                    dampingRatio = spec.dampingRatio
                }
                if (property === DynamicAnimation.ALPHA) {
                    minimumVisibleChange = 0.01f
                } else if (property === DynamicAnimation.SCALE_X || property === DynamicAnimation.SCALE_Y) {
                    minimumVisibleChange = 0.004f
                } else if (property === DynamicAnimation.ROTATION) {
                    minimumVisibleChange = 0.1f
                }
                if (onEnd != null) {
                    addEndListener { _, canceled, _, _ ->
                        springMap.remove(key)
                        if (!canceled) onEnd()
                    }
                } else {
                    addEndListener { _, _, _, _ -> springMap.remove(key) }
                }
            }
            springMap[key] = anim
            anim.start()
        }
        if (spec.delayMs > 0L) {
            delayedSpringRunnables[key] = runStart
            mainHandler.postDelayed(runStart, spec.delayMs)
        } else {
            runStart.run()
        }
    }

    private fun cancelSpringsFor(view: View) {
        val delayedIter = delayedSpringRunnables.entries.iterator()
        while (delayedIter.hasNext()) {
            val entry = delayedIter.next()
            if (entry.key.first === view) {
                mainHandler.removeCallbacks(entry.value)
                delayedIter.remove()
            }
        }
        val iter = springMap.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.key.first === view) {
                entry.value.cancel()
                iter.remove()
            }
        }
    }

    private fun cancelAllSprings() {
        for (r in delayedSpringRunnables.values) {
            mainHandler.removeCallbacks(r)
        }
        delayedSpringRunnables.clear()
        for (anim in springMap.values) {
            anim.cancel()
        }
        springMap.clear()
    }

    private fun applyViewBlur(view: View, radiusPx: Float) {
        if (radiusPx > 0.5f) {
            val clamped = radiusPx.coerceIn(0.5f, AlaiWidgetStackPhysics.MAX_BLUR_RADIUS)
            view.setRenderEffect(RenderEffect.createBlurEffect(clamped, clamped, Shader.TileMode.CLAMP))
        } else {
            view.setRenderEffect(null)
        }
    }

    /**
     * Vertical scrollable container implementing Alai widget stack `StackGridContainer`:
     * edge-fade depth/blur/overscroll, inverse-scaled delete badge hit-testing,
     * long-press card lift, 2D drag-reorder with spring slot shifting and tap-to-focus.
     */
    private inner class StackColumn(context: Context) : ViewGroup(context) {
        private var draggingView: FrameLayout? = null
        private var dragStartIndex = -1
        private var virtualTargetIndex = -1
        private var downX = 0f
        private var downY = 0f
        private var lastRawX = 0f
        private var lastRawY = 0f
        private var dragStartRawX = 0f
        private var dragStartRawY = 0f
        private var dragOriginTx = 0f
        private var dragOriginTy = 0f
        private var isLongPressing = false
        private var isDragging = false
        private var redirectingToBadge = false
        private var badgeTarget: View? = null

        private val longPressRunnable = Runnable {
            val hit = findChildAt(downX, downY) ?: return@Runnable
            isLongPressing = true
            isDragging = true
            draggingView = hit
            dragStartIndex = indexOfChild(hit)
            virtualTargetIndex = dragStartIndex
            dragOriginTx = hit.translationX
            dragOriginTy = hit.translationY
            dragStartRawX = lastRawX
            dragStartRawY = lastRawY
            parent?.requestDisallowInterceptTouchEvent(true)
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            cancelSpringsFor(hit)
            hit.translationZ = dp(AlaiWidgetStackPhysics.EXPAND_DRAG_LIFT_Z_DP)
            applyViewBlur(hit, 0f)
            val liftScale = expandConfig.itemScale * AlaiWidgetStackPhysics.EXPAND_PRESS_SCALE_MULTIPLIER
            animateSpring(hit, DynamicAnimation.SCALE_X, liftScale, AlaiWidgetStackPhysics.GRID_REORDER)
            animateSpring(hit, DynamicAnimation.SCALE_Y, liftScale, AlaiWidgetStackPhysics.GRID_REORDER)
            animateSpring(hit, DynamicAnimation.ALPHA, 1f, AlaiWidgetStackPhysics.GRID_REORDER)
        }

        init {
            clipChildren = false
            clipToPadding = false
            isClickable = true
        }

        private fun slotRect(index: Int): Rect {
            val itemScaledH = (cardHeightPx * expandConfig.itemScale).roundToInt()
            val topStart = (expandConfig.top.paddingPx + expandConfig.top.layoutOffsetPx).roundToInt()
            val left = (measuredWidth - cardWidthPx) / 2
            val top = topStart + index * (itemScaledH + itemMarginPx)
            return Rect(left, top, left + cardWidthPx, top + cardHeightPx)
        }

        private fun findChildAt(x: Float, y: Float): FrameLayout? {
            for (i in childCount - 1 downTo 0) {
                val child = getChildAt(i) as? FrameLayout ?: continue
                if (child.visibility != VISIBLE) continue
                val sx = if (child.scaleX == 0f) 1f else child.scaleX
                val sy = if (child.scaleY == 0f) 1f else child.scaleY
                val localX = child.pivotX + ((x - child.left - child.translationX) - child.pivotX) / sx
                val localY = child.pivotY + ((y - child.top - child.translationY) - child.pivotY) / sy
                if (localX >= 0f && localX < child.width && localY >= 0f && localY < child.height) {
                    return child
                }
            }
            return null
        }

        private fun findDeleteBadgeAt(x: Float, y: Float): View? {
            for (i in childCount - 1 downTo 0) {
                val child = getChildAt(i) ?: continue
                if (child.visibility != VISIBLE) continue
                val badge = child.findViewWithTag<View>(TAG_DELETE_BADGE) ?: continue
                if (badge.visibility != VISIBLE) continue
                val sx = if (child.scaleX == 0f) 1f else child.scaleX
                val sy = if (child.scaleY == 0f) 1f else child.scaleY
                val px = child.pivotX + ((x - child.left - child.translationX) - child.pivotX) / sx
                val py = child.pivotY + ((y - child.top - child.translationY) - child.pivotY) / sy
                val exp = badgeTouchExpandPx
                if (px >= badge.left - exp && px < badge.right + exp &&
                    py >= badge.top - exp && py < badge.bottom + exp
                ) {
                    return badge
                }
            }
            return null
        }

        private fun offsetEventForView(ev: MotionEvent, target: View): MotionEvent {
            val copy = MotionEvent.obtain(ev)
            var ox = 0f
            var oy = 0f
            var v: View? = target
            while (v != null && v !== this) {
                ox += v.left
                oy += v.top
                v = v.parent as? View
            }
            copy.offsetLocation(-ox, -oy)
            return copy
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    redirectingToBadge = false
                    badgeTarget = null
                    val badge = findDeleteBadgeAt(ev.x, ev.y)
                    if (badge != null) {
                        redirectingToBadge = true
                        badgeTarget = badge
                        val mapped = offsetEventForView(ev, badge)
                        val res = badge.dispatchTouchEvent(mapped)
                        mapped.recycle()
                        return res
                    }
                }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val target = badgeTarget
                    if (redirectingToBadge && target != null) {
                        val mapped = offsetEventForView(ev, target)
                        val res = target.dispatchTouchEvent(mapped)
                        mapped.recycle()
                        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                            redirectingToBadge = false
                            badgeTarget = null
                        }
                        return res
                    }
                }
            }
            return super.dispatchTouchEvent(ev)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            val h = MeasureSpec.getSize(heightMeasureSpec)
            val itemScaledH = (cardHeightPx * expandConfig.itemScale).roundToInt()
            val childWSpec = MeasureSpec.makeMeasureSpec(cardWidthPx, MeasureSpec.EXACTLY)
            val childHSpec = MeasureSpec.makeMeasureSpec(cardHeightPx, MeasureSpec.EXACTLY)
            for (i in 0 until childCount) {
                getChildAt(i).measure(childWSpec, childHSpec)
            }
            val topStart = (expandConfig.top.paddingPx + expandConfig.top.layoutOffsetPx).roundToInt()
            val bottomPad = expandConfig.bottom.paddingPx.roundToInt()
            val totalItemsH = if (childCount == 0) 0 else childCount * itemScaledH + (childCount - 1) * itemMarginPx
            setMeasuredDimension(w, max(h, topStart + totalItemsH + bottomPad))
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child === draggingView) continue
                val rect = slotRect(i)
                child.layout(rect.left, rect.top, rect.right, rect.bottom)
            }
            if (!isDragging) {
                updateEdgeFade(scrollView.scrollY, scrollView.height)
            }
        }

        fun updateEdgeFade(scrollY: Int, viewportHeight: Int) {
            if (viewportHeight <= 0) return
            val viewportCenterY = scrollY + viewportHeight / 2f
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child === draggingView) continue
                val centerY = child.top + child.height / 2f
                val fade = AlaiWidgetStackPhysics.calculateEdgeFade(
                    childCenterY = centerY,
                    viewportCenterY = viewportCenterY,
                    viewportHeight = viewportHeight.toFloat(),
                    config = expandConfig,
                )
                val s = fade.scale * expandConfig.itemScale
                child.scaleX = s
                child.scaleY = s
                child.translationZ = fade.translationZ
                child.alpha = fade.alpha
                child.translationY = fade.translationY
                applyViewBlur(child, fade.blurPx)
                updateBadgeInverseScale(child)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (isClosing) return true
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    lastRawX = ev.rawX
                    lastRawY = ev.rawY
                    isLongPressing = false
                    isDragging = false
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (findChildAt(ev.x, ev.y) != null) {
                        mainHandler.postDelayed(longPressRunnable, longPressTimeoutMs)
                    }
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    lastRawX = ev.rawX
                    lastRawY = ev.rawY
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    if (!isDragging) {
                        if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                            mainHandler.removeCallbacks(longPressRunnable)
                            return false
                        }
                    } else {
                        val dragView = draggingView ?: return true
                        dragView.translationX = dragOriginTx + (ev.rawX - dragStartRawX)
                        dragView.translationY = dragOriginTy + (ev.rawY - dragStartRawY)
                        updateVirtualReorder(dragView)
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (isDragging) {
                        val released = draggingView
                        if (released != null) {
                            finishReorderDrag(released)
                        }
                        isDragging = false
                        isLongPressing = false
                        parent?.requestDisallowInterceptTouchEvent(false)
                        return true
                    }
                    if (ev.actionMasked == MotionEvent.ACTION_UP) {
                        val hit = findChildAt(ev.x, ev.y)
                        if (hit != null) {
                            val idx = cardWrappers.indexOf(hit)
                            if (idx >= 0) {
                                collapseAndCommit(cardViews[idx])
                            }
                        } else {
                            collapseAndCommit(originalTopView)
                        }
                    }
                    return true
                }
            }
            return true
        }

        private fun updateVirtualReorder(dragView: FrameLayout) {
            val dragCenterY = dragView.top + dragView.translationY + dragView.height / 2f
            var targetIdx = dragStartIndex
            var bestDist = Int.MAX_VALUE
            for (i in 0 until childCount) {
                val dist = abs(dragCenterY - slotRect(i).centerY()).roundToInt()
                if (dist < bestDist) {
                    bestDist = dist
                    targetIdx = i
                }
            }
            if (targetIdx == virtualTargetIndex) return
            virtualTargetIndex = targetIdx
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)

            val viewportCenterY = scrollView.scrollY + scrollView.height / 2f
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child === dragView) continue
                val visualIdx = when {
                    dragStartIndex == virtualTargetIndex -> i
                    dragStartIndex < virtualTargetIndex && i in (dragStartIndex + 1)..virtualTargetIndex -> i - 1
                    dragStartIndex > virtualTargetIndex && i in virtualTargetIndex until dragStartIndex -> i + 1
                    else -> i
                }
                val rect = slotRect(visualIdx)
                val targetTy = (rect.top - child.top).toFloat()
                val fade = AlaiWidgetStackPhysics.calculateEdgeFade(
                    childCenterY = rect.centerY().toFloat(),
                    viewportCenterY = viewportCenterY,
                    viewportHeight = scrollView.height.toFloat(),
                    config = expandConfig,
                )
                animateSpring(child, DynamicAnimation.TRANSLATION_X, 0f, AlaiWidgetStackPhysics.GRID_REORDER)
                animateSpring(child, DynamicAnimation.TRANSLATION_Y, targetTy + fade.translationY, AlaiWidgetStackPhysics.GRID_REORDER)
                animateSpring(child, DynamicAnimation.SCALE_X, fade.scale * expandConfig.itemScale, AlaiWidgetStackPhysics.GRID_REORDER)
                animateSpring(child, DynamicAnimation.SCALE_Y, fade.scale * expandConfig.itemScale, AlaiWidgetStackPhysics.GRID_REORDER)
                animateSpring(child, DynamicAnimation.TRANSLATION_Z, fade.translationZ, AlaiWidgetStackPhysics.GRID_REORDER)
                animateSpring(child, DynamicAnimation.ALPHA, fade.alpha, AlaiWidgetStackPhysics.GRID_REORDER)
                applyViewBlur(child, fade.blurPx)
            }
        }

        private fun finishReorderDrag(released: FrameLayout) {
            val from = dragStartIndex
            val to = virtualTargetIndex
            draggingView = null
            dragStartIndex = -1
            virtualTargetIndex = -1

            if (from in cardWrappers.indices && to in cardWrappers.indices && from != to) {
                // Preserve current visual positions so views glide smoothly into relaid-out slots.
                val visualTops = HashMap<View, Float>(childCount)
                val visualLefts = HashMap<View, Float>(childCount)
                for (i in 0 until childCount) {
                    val v = getChildAt(i)
                    visualTops[v] = v.top + v.translationY
                    visualLefts[v] = v.left + v.translationX
                }

                val movedWrapper = cardWrappers.removeAt(from)
                val movedView = cardViews.removeAt(from)
                val movedInfo = cardInfos.removeAt(from)
                cardWrappers.add(to, movedWrapper)
                cardViews.add(to, movedView)
                cardInfos.add(to, movedInfo)

                removeViewAt(from)
                addView(released, to)

                val viewportCenterY = scrollView.scrollY + scrollView.height / 2f
                for (i in 0 until childCount) {
                    val child = getChildAt(i)
                    val rect = slotRect(i)
                    child.layout(rect.left, rect.top, rect.right, rect.bottom)
                    val prevTop = visualTops[child] ?: rect.top.toFloat()
                    val prevLeft = visualLefts[child] ?: rect.left.toFloat()
                    cancelSpringsFor(child)
                    child.translationY = prevTop - rect.top
                    child.translationX = prevLeft - rect.left

                    val fade = AlaiWidgetStackPhysics.calculateEdgeFade(
                        childCenterY = rect.centerY().toFloat(),
                        viewportCenterY = viewportCenterY,
                        viewportHeight = scrollView.height.toFloat(),
                        config = expandConfig,
                    )
                    animateSpring(child, DynamicAnimation.TRANSLATION_X, 0f, AlaiWidgetStackPhysics.GRID_REORDER)
                    animateSpring(child, DynamicAnimation.TRANSLATION_Y, fade.translationY, AlaiWidgetStackPhysics.GRID_REORDER)
                    animateSpring(child, DynamicAnimation.SCALE_X, fade.scale * expandConfig.itemScale, AlaiWidgetStackPhysics.GRID_REORDER)
                    animateSpring(child, DynamicAnimation.SCALE_Y, fade.scale * expandConfig.itemScale, AlaiWidgetStackPhysics.GRID_REORDER)
                    animateSpring(child, DynamicAnimation.TRANSLATION_Z, fade.translationZ, AlaiWidgetStackPhysics.GRID_REORDER)
                    animateSpring(child, DynamicAnimation.ALPHA, fade.alpha, AlaiWidgetStackPhysics.GRID_REORDER)
                    applyViewBlur(child, fade.blurPx)
                }

                // Persist new order in Launcher DB.
                stackView.reorderWidget(from, to)
            } else {
                val rect = slotRect(indexOfChild(released).coerceAtLeast(0))
                val viewportCenterY = scrollView.scrollY + scrollView.height / 2f
                val fade = AlaiWidgetStackPhysics.calculateEdgeFade(
                    childCenterY = rect.centerY().toFloat(),
                    viewportCenterY = viewportCenterY,
                    viewportHeight = scrollView.height.toFloat(),
                    config = expandConfig,
                )
                animateSpring(released, DynamicAnimation.TRANSLATION_X, 0f, AlaiWidgetStackPhysics.GRID_REORDER)
                animateSpring(released, DynamicAnimation.TRANSLATION_Y, fade.translationY, AlaiWidgetStackPhysics.GRID_REORDER)
                animateSpring(released, DynamicAnimation.SCALE_X, fade.scale * expandConfig.itemScale, AlaiWidgetStackPhysics.GRID_REORDER)
                animateSpring(released, DynamicAnimation.SCALE_Y, fade.scale * expandConfig.itemScale, AlaiWidgetStackPhysics.GRID_REORDER)
                animateSpring(released, DynamicAnimation.TRANSLATION_Z, fade.translationZ, AlaiWidgetStackPhysics.GRID_REORDER)
                animateSpring(released, DynamicAnimation.ALPHA, fade.alpha, AlaiWidgetStackPhysics.GRID_REORDER)
                applyViewBlur(released, fade.blurPx)
            }
        }
    }

    /** Red circular remove badge matching `widget_stack_expand_remove_icon.webp`. */
    private class RemoveBadgeView(context: Context) : View(context) {
        private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFF3B30.toInt()
            style = Paint.Style.FILL
        }
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x44FFFFFF
            style = Paint.Style.STROKE
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(width, height) / 2f - 1f
            if (r <= 0f) return
            canvas.drawCircle(cx, cy, r, circlePaint)
            borderPaint.strokeWidth = max(1f, r * 0.08f)
            canvas.drawCircle(cx, cy, r, borderPaint)
            barPaint.strokeWidth = max(2f, r * 0.22f)
            val halfBar = r * 0.45f
            canvas.drawLine(cx - halfBar, cy, cx + halfBar, cy, barPaint)
        }
    }

    companion object {
        private const val TAG = "WidgetStackExpandOverlay"
        private const val TAG_DELETE_BADGE = "delete_badge"

        @JvmStatic
        fun show(launcher: Launcher, stackView: WidgetStackView): WidgetStackExpandOverlay? {
            if (stackView.widgetCount <= 0) return null
            closeOpenViews(launcher, false, TYPE_WIDGET_STACK_EXPAND)
            val overlay = WidgetStackExpandOverlay(launcher, stackView)
            overlay.show()
            return overlay
        }

        @JvmStatic
        fun isOpen(launcher: Launcher): Boolean =
            getOpenView<WidgetStackExpandOverlay>(launcher, TYPE_WIDGET_STACK_EXPAND) != null
    }
}
