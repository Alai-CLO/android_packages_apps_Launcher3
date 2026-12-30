/*
 * Copyright (C) 2025 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.launcher3.widget

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.appwidget.AppWidgetProviderInfo
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Bundle
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.HapticFeedbackConstants
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.android.launcher3.Launcher
import com.android.launcher3.LauncherPrefChangeListener
import com.android.launcher3.LauncherPrefs
import com.android.launcher3.Reorderable
import com.android.launcher3.dragndrop.DraggableView
import com.android.launcher3.folder.FolderJellyAnimator
import com.android.launcher3.model.data.ItemInfo
import com.android.launcher3.model.data.LauncherAppWidgetInfo
import com.android.launcher3.model.data.WidgetStackInfo
import com.android.launcher3.popup.Poppable
import com.android.launcher3.popup.PoppableType
import com.android.launcher3.util.ItemInflater
import com.android.launcher3.util.MultiTranslateDelegate
import com.android.launcher3.views.ActivityContext
import com.android.launcher3.widget.util.WidgetSizeHandler.Companion.updateSizeRanges
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * View that displays a stack of widgets (up to [WidgetStackInfo.MAX_STACK_SIZE]) of the same size,
 * allowing the user to swipe horizontally between them with a smooth animation and page indicator dots.
 */
class WidgetStackView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr),
    DraggableView,
    Reorderable,
    Poppable,
    WidgetStackInfo.OnStackChangeListener {

    var stackInfo: WidgetStackInfo? = null
        private set

    val childViews = mutableListOf<View>()
    var currentPage = 0
        private set

    private var currentScroll = 0f
    private var lastTouchPos = 0f
    private var downX = 0f
    private var downY = 0f
    private var isSwiping = false
    private var snapAnimator: ValueAnimator? = null
    private var itemInflater: ItemInflater<*>? = null
    private val activityContext: ActivityContext = ActivityContext.lookupContext(context)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var velocityTracker: VelocityTracker? = null

    private var isAlaiWidgetStack = LauncherPrefs.ALAI_WIDGET_STACK.get(context)
    private var isStackFanned = false
    private var isReparenting = false
    private var alaiSwipeCount = 0
    private var expandTriggeredThisGesture = false
    private var alaiStrategy = AlaiWidgetStackPhysics.resolveLayerStrategy(2, 2)
    private val alaiSprings = HashMap<Pair<View, DynamicAnimation.ViewProperty>, SpringAnimation>()
    private val alaiDelayedRuns = ArrayList<Runnable>()
    private val autoCollapseRunnable = Runnable { collapseAlaiFan(animated = true) }
    private val prefListener = LauncherPrefChangeListener { key ->
        if (key == LauncherPrefs.ALAI_WIDGET_STACK.sharedPrefKey) {
            applyAlaiStyleMode(LauncherPrefs.ALAI_WIDGET_STACK.get(context))
        }
    }

    private var pageIndicatorAlpha = 0f
    private var pageIndicatorFadeAnimator: ValueAnimator? = null
    private val dimPageIndicator = Runnable {
        if (pageIndicatorAlpha <= PAGE_INDICATOR_IDLE_ALPHA) return@Runnable
        pageIndicatorFadeAnimator?.cancel()
        pageIndicatorFadeAnimator =
            ValueAnimator.ofFloat(pageIndicatorAlpha, PAGE_INDICATOR_IDLE_ALPHA).apply {
                duration = if (isAlaiWidgetStack) {
                    AlaiWidgetStackPhysics.INDICATOR_HIDE_DURATION_MS
                } else {
                    PAGE_INDICATOR_FADE_DURATION_MS
                }
                addUpdateListener {
                    pageIndicatorAlpha = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
    }

    private val translateDelegate = MultiTranslateDelegate(this)
    private var scaleToFit = 1f
    private var reorderBounceScale = 1f
    private var jellyAnimator: FolderJellyAnimator? = null

    // Paints for page indicator dots
    private val dotsBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x59000000 // 35% translucent black capsule background
        style = Paint.Style.FILL
    }
    private val activeDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt() // Solid white active pill
        style = Paint.Style.FILL
    }
    private val inactiveDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66FFFFFF // 40% translucent white inactive dot
        style = Paint.Style.FILL
    }

    val widgetCount: Int
        get() = childViews.size

    val isVerticalSwipe: Boolean
        get() = stackInfo?.isVerticalSwipe == true

    private fun usesVerticalAxis(): Boolean = isAlaiWidgetStack || isVerticalSwipe

    private fun pageExtent(): Float = (if (usesVerticalAxis()) height else width).toFloat()

    init {
        setWillNotDraw(false)
        isFocusable = true
        accessibilityDelegate = activityContext.accessibilityDelegate
        refreshStrategyFromStack()
        updateClippingAndOutlines()
    }

    private fun refreshStrategyFromStack() {
        val stack = stackInfo
        alaiStrategy = AlaiWidgetStackPhysics.resolveLayerStrategy(
            stack?.spanX ?: 2,
            stack?.spanY ?: 2,
        )
    }

    private fun resolveCardCornerRadius(): Float {
        val enforced = RoundedCornerEnforcement.computeEnforcedRadius(context)
        return if (enforced > 0f) {
            enforced
        } else {
            AlaiWidgetStackPhysics.DEFAULT_CARD_RADIUS_DP * resources.displayMetrics.density
        }
    }

    private fun updateClippingAndOutlines() {
        if (isAlaiWidgetStack) {
            clipChildren = false
            clipToPadding = false
            clipToOutline = false
            outlineProvider = null
            val radius = resolveCardCornerRadius()
            childViews.forEach { applyChildOutline(it, radius) }
        } else {
            clipChildren = true
            clipToPadding = false
            val enforcedRadius = RoundedCornerEnforcement.computeEnforcedRadius(context)
            if (enforcedRadius > 0) {
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, enforcedRadius)
                    }
                }
                clipToOutline = true
            } else {
                outlineProvider = null
                clipToOutline = false
            }
            childViews.forEach {
                it.clipToOutline = false
                it.outlineProvider = null
                it.setRenderEffect(null)
            }
        }
    }

    private fun applyChildOutline(child: View, radius: Float) {
        child.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        child.clipToOutline = true
    }

    private fun applyAlaiStyleMode(enabled: Boolean) {
        if (isAlaiWidgetStack == enabled) return
        cancelAlaiAnimations()
        snapAnimator?.cancel()
        snapAnimator = null
        isSwiping = false
        isStackFanned = false
        alaiSwipeCount = 0
        translationZ = 0f
        isAlaiWidgetStack = enabled
        updateClippingAndOutlines()
        val extent = pageExtent()
        currentScroll = if (extent > 0f) currentPage * extent else 0f
        if (enabled) {
            applyAlaiRestState(fanned = false)
        } else {
            childViews.forEach {
                it.rotation = 0f
                it.setRenderEffect(null)
            }
            updateViewsForScroll(currentScroll)
        }
        invalidate()
    }

    fun bindStack(info: WidgetStackInfo, itemInflater: ItemInflater<*>) {
        this.stackInfo?.removeListener(this)
        this.stackInfo = info
        this.itemInflater = itemInflater

        removeAllViews()
        childViews.clear()

        val widgets = info.getWidgets().toList()
        for (wInfo in widgets) {
            val hostView = itemInflater.inflateAppWidgetView(wInfo)
            if (hostView != null) {
                childViews.add(hostView)
                addView(hostView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                prepareChildView(hostView)
            } else {
                info.removeWidget(wInfo)
            }
        }

        currentPage = max(0, min(info.currentIndex, childViews.size - 1))
        refreshStrategyFromStack()
        updateClippingAndOutlines()
        val extent = pageExtent()
        currentScroll = if (extent > 0f) currentPage * extent else 0f
        if (isAlaiWidgetStack) {
            applyAlaiRestState(fanned = false)
        } else {
            updateViewsForScroll(currentScroll)
        }
        invalidate()

        if (childViews.isEmpty()) {
            visibility = GONE
            post {
                if (stackInfo === info && childViews.isEmpty()) {
                    (activityContext as? Launcher)?.removeItem(
                        this, info, true, "Empty widget stack removed")
                }
            }
        }
    }

    private fun prepareChildView(child: View) {
        child.animate().cancel()
        if (child is NavigableAppWidgetHostView) {
            child.setScaleToFit(1f)
            child.reorderBounceScale = 1f
            for (index in 0 until MultiTranslateDelegate.COUNT) {
                child.translateDelegate.setTranslation(index, 0f, 0f)
            }
        }
        child.translationX = 0f
        child.translationY = 0f
        child.translationZ = 0f
        child.scaleX = 1f
        child.scaleY = 1f
        child.rotation = 0f
        child.alpha = 1f
        child.setRenderEffect(null)
        if (isAlaiWidgetStack) {
            applyChildOutline(child, resolveCardCornerRadius())
        }
        child.setOnLongClickListener {
            // Forward long clicks to the stack view so Launcher popup menu triggers
            performLongClick()
        }
    }

    fun getActiveWidgetInfo(): LauncherAppWidgetInfo? {
        return getActiveWidgetView()?.tag as? LauncherAppWidgetInfo
    }

    fun getActiveWidgetView(): View? = childViews.getOrNull(currentPage)

    fun addWidgetView(info: LauncherAppWidgetInfo, view: View) {
        val stack = stackInfo ?: return
        val providerInfo = resolveProviderInfo(info, view)
        if (!WidgetStackInfo.canFitInSize(info, stack.spanX, stack.spanY, providerInfo)) return
        if (stack.spanX > 0 && stack.spanY > 0) {
            info.spanX = stack.spanX
            info.spanY = stack.spanY
        }
        if (!stack.getWidgets().contains(info)) {
            if (!stack.add(info, providerInfo)) return
        }
        val previousView = childViews.firstOrNull { it.tag == info }
        if (previousView == view) return
        val replacing = previousView != null
        previousView?.let {
            removeView(it)
            childViews.remove(it)
        }
        (view.parent as? ViewGroup)?.removeView(view)
        val index = stack.getWidgets().indexOf(info).coerceAtMost(childViews.size)
        childViews.add(index, view)
        addView(view, index, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        prepareChildView(view)
        if (view is LauncherAppWidgetHostView) {
            view.updateSizeRanges(info.spanX, info.spanY)
        }
        visibility = VISIBLE
        snapToPage(if (replacing) currentPage else index, !replacing)
    }

    private fun resolveProviderInfo(
        info: LauncherAppWidgetInfo,
        view: View?,
    ): LauncherAppWidgetProviderInfo? {
        val fromView = (view as? LauncherAppWidgetHostView)?.appWidgetInfo as? LauncherAppWidgetProviderInfo
        if (fromView != null) return fromView
        return WidgetManagerHelper(context).getLauncherAppWidgetInfo(info.appWidgetId, info.targetComponent)
    }

    fun reorderWidget(fromIndex: Int, toIndex: Int) {
        val stack = stackInfo ?: return
        if (!stack.moveWidget(fromIndex, toIndex)) return
        val launcher = activityContext as? Launcher ?: return
        stack.getWidgets().forEach { launcher.modelWriter.updateItemInDatabase(it) }
        launcher.modelWriter.updateItemInDatabase(stack)
    }

    fun computeResizeBounds(context: Context): StackResizeBounds {
        val stack = stackInfo ?: return StackResizeBounds(1, 1, 1, 1, false, false)
        val currentX = max(1, stack.spanX)
        val currentY = max(1, stack.spanY)
        val idp = Launcher.getLauncher(context).deviceProfile.inv
        if (LauncherPrefs.FREE_WIDGET_RESIZE.get(context)) {
            val maxX = max(currentX, idp.numColumns)
            val maxY = max(currentY, idp.numRows)
            return StackResizeBounds(
                minSpanX = 1,
                maxSpanX = maxX,
                minSpanY = 1,
                maxSpanY = maxY,
                canResizeHorizontal = maxX > 1,
                canResizeVertical = maxY > 1,
            )
        }
        var minX = 1
        var maxX = max(currentX, idp.numColumns)
        var minY = 1
        var maxY = max(currentY, idp.numRows)
        var canH = true
        var canV = true

        val widgetHelper = WidgetManagerHelper(context)
        for (widgetInfo in stack.getWidgets()) {
            val view = childViews.firstOrNull { it.tag === widgetInfo }
            val provider =
                (view as? LauncherAppWidgetHostView)?.appWidgetInfo as? LauncherAppWidgetProviderInfo
                    ?: widgetHelper.getLauncherAppWidgetInfo(
                        widgetInfo.appWidgetId,
                        widgetInfo.targetComponent,
                    )
            if (provider == null) {
                canH = false
                canV = false
                break
            }
            if ((provider.resizeMode and AppWidgetProviderInfo.RESIZE_HORIZONTAL) == 0) {
                canH = false
            } else {
                minX = max(minX, max(1, provider.minSpanX))
                if (provider.maxSpanX > 0) {
                    maxX = min(maxX, provider.maxSpanX)
                }
            }
            if ((provider.resizeMode and AppWidgetProviderInfo.RESIZE_VERTICAL) == 0) {
                canV = false
            } else {
                minY = max(minY, max(1, provider.minSpanY))
                if (provider.maxSpanY > 0) {
                    maxY = min(maxY, provider.maxSpanY)
                }
            }
        }

        if (!canH || minX > maxX) {
            minX = currentX
            maxX = currentX
            canH = false
        } else {
            minX = min(minX, currentX)
            maxX = max(maxX, currentX)
            canH = maxX > minX
        }

        if (!canV || minY > maxY) {
            minY = currentY
            maxY = currentY
            canV = false
        } else {
            minY = min(minY, currentY)
            maxY = max(maxY, currentY)
            canV = maxY > minY
        }

        return StackResizeBounds(
            minSpanX = minX,
            maxSpanX = maxX,
            minSpanY = minY,
            maxSpanY = maxY,
            canResizeHorizontal = canH,
            canResizeVertical = canV,
        )
    }

    fun onStackResized(newSpanX: Int, newSpanY: Int, committed: Boolean) {
        val stack = stackInfo ?: return
        cancelAlaiAnimations()
        snapAnimator?.cancel()
        snapAnimator = null
        isSwiping = false
        isStackFanned = false
        alaiSwipeCount = 0
        translationZ = 0f
        alaiStrategy = AlaiWidgetStackPhysics.resolveLayerStrategy(newSpanX, newSpanY)
        val extent = pageExtent()
        currentScroll = if (extent > 0f) currentPage * extent else 0f
        if (isAlaiWidgetStack) {
            applyAlaiRestState(fanned = false)
        } else {
            updateViewsForScroll(currentScroll)
        }
        childViews.forEach { child ->
            if (child is LauncherAppWidgetHostView) {
                child.updateSizeRanges(newSpanX, newSpanY)
            }
        }
        if (committed) {
            stack.resize(newSpanX, newSpanY)
            val launcher = activityContext as? Launcher
            if (launcher != null) {
                launcher.modelWriter.updateItemInDatabase(stack)
                stack.getWidgets().forEach { launcher.modelWriter.updateItemInDatabase(it) }
            }
            requestLayout()
        }
    }

    data class StackResizeBounds(
        val minSpanX: Int,
        val maxSpanX: Int,
        val minSpanY: Int,
        val maxSpanY: Int,
        val canResizeHorizontal: Boolean,
        val canResizeVertical: Boolean,
    )

    fun removeCurrentWidget(deleteFromDb: Boolean) {
        getActiveWidgetInfo()?.let { removeWidget(it, deleteFromDb) }
    }

    fun removeWidget(info: LauncherAppWidgetInfo, deleteFromDb: Boolean) {
        val stack = stackInfo ?: return
        if (!stack.getWidgets().contains(info)) return
        val currentView = childViews.firstOrNull { it.tag == info }
        val launcher = activityContext as? Launcher ?: return
        snapAnimator?.cancel()

        if (stack.getWidgets().size <= 1) {
            // Removing the last widget removes the entire stack
            launcher.removeItem(this, stack, deleteFromDb, "User removed last widget from stack")
            return
        }

        // Remove active widget from stack
        if (currentView != null) {
            removeView(currentView)
            childViews.remove(currentView)
        }
        stack.removeWidget(info)

        if (deleteFromDb) {
            launcher.modelWriter.deleteWidgetInfo(
                info,
                launcher.appWidgetHolder,
                "User removed widget from stack"
            )
            stack.getWidgets().forEach { launcher.modelWriter.updateItemInDatabase(it) }
            launcher.modelWriter.updateItemInDatabase(stack)
        }

        currentPage = stack.currentIndex
        val extent = pageExtent()
        currentScroll = if (extent > 0f) currentPage * extent else 0f
        snapToPage(currentPage, false)
    }

    fun setVerticalSwipe(vertical: Boolean) {
        val stack = stackInfo ?: return
        if (stack.isVerticalSwipe == vertical) return
        stack.isVerticalSwipe = vertical
        (activityContext as? Launcher)?.modelWriter?.updateItemInDatabase(stack)
        if (childViews.size > 1) {
            showPageIndicator()
            schedulePageIndicatorDim()
        }
    }

    override fun onWidgetAdded(info: LauncherAppWidgetInfo) {
        post {
            val extent = pageExtent()
            currentScroll = if (extent > 0f) currentPage * extent else 0f
            if (isAlaiWidgetStack) {
                if (!isReparenting) applyAlaiRestState(fanned = isStackFanned)
            } else {
                updateViewsForScroll(currentScroll)
            }
            invalidate()
        }
    }

    override fun onWidgetRemoved(info: LauncherAppWidgetInfo) {
        post {
            currentPage = max(0, min(currentPage, childViews.size - 1))
            val extent = pageExtent()
            currentScroll = if (extent > 0f) currentPage * extent else 0f
            if (isAlaiWidgetStack) {
                if (!isReparenting) applyAlaiRestState(fanned = false)
            } else {
                updateViewsForScroll(currentScroll)
            }
            invalidate()
        }
    }

    override fun onSwipeOrientationChanged(isVertical: Boolean) {
        cancelAlaiAnimations()
        snapAnimator?.cancel()
        isSwiping = false
        childViews.forEach { child ->
            child.translationX = 0f
            child.translationY = 0f
        }
        val extent = (if (usesVerticalAxis()) height else width).toFloat()
        currentScroll = if (extent > 0f) currentPage * extent else 0f
        if (isAlaiWidgetStack) {
            applyAlaiRestState(fanned = false)
        } else {
            updateViewsForScroll(currentScroll)
        }
        invalidate()
    }

    override fun onCurrentIndexChanged(index: Int) {
        val launcher = activityContext as? Launcher
        stackInfo?.let { launcher?.modelWriter?.updateItemInDatabase(it) }
        if (index != currentPage && index in 0 until childViews.size) {
            snapToPage(index, true)
        }
        sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SCROLLED)
    }

    override fun onStackReordered(fromIndex: Int, toIndex: Int) {
        if (isReparenting) return
        val stack = stackInfo ?: return
        cancelAlaiAnimations()
        snapAnimator?.cancel()
        val orderedInfos = stack.getWidgets()
        val reorderedViews = mutableListOf<View>()
        for (wInfo in orderedInfos) {
            childViews.firstOrNull { it.tag === wInfo }?.let { reorderedViews.add(it) }
        }
        if (reorderedViews.size != childViews.size) return

        removeAllViews()
        childViews.clear()
        childViews.addAll(reorderedViews)
        for (view in childViews) {
            addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            prepareChildView(view)
        }
        currentPage = stack.currentIndex.coerceIn(0, max(0, childViews.size - 1))
        val extent = pageExtent()
        currentScroll = if (extent > 0f) currentPage * extent else 0f
        if (isAlaiWidgetStack) {
            applyAlaiRestState(fanned = false)
        } else {
            updateViewsForScroll(currentScroll)
        }
        invalidate()
    }

    /** Detach and return live child views for [WidgetStackExpandOverlay]. */
    fun beginReparent(): List<View> {
        cancelAlaiAnimations()
        snapAnimator?.cancel()
        snapAnimator = null
        isSwiping = false
        isStackFanned = false
        alaiSwipeCount = 0
        translationZ = 0f
        isReparenting = true
        val handedOff = childViews.toList()
        removeAllViews()
        for (v in handedOff) {
            v.setRenderEffect(null)
            v.clipToOutline = false
            v.outlineProvider = null
        }
        return handedOff
    }

    /** Reclaim child views from [WidgetStackExpandOverlay] in their final arranged order. */
    fun endReparent(views: List<View>, targetPage: Int) {
        val stack = stackInfo
        removeAllViews()
        childViews.clear()
        val ordered = if (stack != null) {
            val map = views.associateBy { it.tag }
            stack.getWidgets().mapNotNull { map[it] }.ifEmpty { views }
        } else {
            views
        }
        for (view in ordered) {
            (view.parent as? ViewGroup)?.removeView(view)
            childViews.add(view)
            addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            prepareChildView(view)
        }
        isReparenting = false
        currentPage = targetPage.coerceIn(0, max(0, childViews.size - 1))
        stack?.currentIndex = currentPage
        (activityContext as? Launcher)?.let { launcher ->
            stack?.let { launcher.modelWriter.updateItemInDatabase(it) }
        }
        refreshStrategyFromStack()
        updateClippingAndOutlines()
        val extent = pageExtent()
        currentScroll = if (extent > 0f) currentPage * extent else 0f
        if (isAlaiWidgetStack) {
            applyAlaiRestState(fanned = false)
        } else {
            updateViewsForScroll(currentScroll)
        }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        LauncherPrefs.get(context).addListener(prefListener, LauncherPrefs.ALAI_WIDGET_STACK)
        val latestPref = LauncherPrefs.ALAI_WIDGET_STACK.get(context)
        if (latestPref != isAlaiWidgetStack) {
            applyAlaiStyleMode(latestPref)
        }
        val holder = activityContext.appWidgetHolder
        if (holder != null) {
            childViews.toList().forEach { child ->
                val info = child.tag as? LauncherAppWidgetInfo ?: return@forEach
                if (child is LauncherAppWidgetHostView && !info.isCustomWidget) {
                    val attached = holder.attachViewToHostAndGetAttachedView(child)
                    itemInflater?.prepareAppWidget(attached, info)
                    if (attached !== child) addWidgetView(info, attached)
                }
            }
        }
        updateWidgetSizes()
        stackInfo?.addListener(this)
    }

    fun updateWidgetSizes() {
        childViews.forEach { child ->
            val info = child.tag as? LauncherAppWidgetInfo ?: return@forEach
            if (child is LauncherAppWidgetHostView) {
                child.updateSizeRanges(info.spanX, info.spanY)
            }
        }
    }

    fun updateWidgetStates(updates: Set<ItemInfo>) {
        childViews.toList().forEach { child ->
            if (child is PendingAppWidgetHostView && child.tag in updates) {
                child.applyState()
                child.postProviderAvailabilityCheck()
            }
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isScrollable = childViews.size > 1
        if (currentPage > 0) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        }
        if (currentPage < childViews.lastIndex) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val targetPage = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> currentPage + 1
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> currentPage - 1
            else -> return super.performAccessibilityAction(action, arguments)
        }
        if (targetPage !in childViews.indices) return false
        snapToPage(targetPage, true)
        return true
    }

    override fun performLongClick(): Boolean {
        val handled = super.performLongClick()
        if (handled) {
            releaseInterceptForDrag()
        }
        return handled
    }

    private fun releaseInterceptForDrag() {
        snapAnimator?.cancel()
        isSwiping = false
        // Clear disallow-intercept up to DragLayer so ACTION_UP ends the drag/pre-drag cleanly.
        parent?.requestDisallowInterceptTouchEvent(false)
        activityContext.dragLayer.requestDisallowInterceptTouchEvent(false)
    }

    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        if (childViews.size > 1) {
            parent?.requestDisallowInterceptTouchEvent(disallowIntercept || isSwiping)
        } else {
            super.requestDisallowInterceptTouchEvent(disallowIntercept)
        }
    }

    override fun onDetachedFromWindow() {
        LauncherPrefs.get(context).removeListener(prefListener, LauncherPrefs.ALAI_WIDGET_STACK)
        cancelClickJelly()
        cancelAlaiAnimations()
        snapAnimator?.cancel()
        removeCallbacks(dimPageIndicator)
        pageIndicatorFadeAnimator?.cancel()
        pageIndicatorFadeAnimator = null
        velocityTracker?.recycle()
        velocityTracker = null
        isSwiping = false
        translationZ = 0f
        stackInfo?.removeListener(this)
        super.onDetachedFromWindow()
    }

    private fun showPageIndicator() {
        removeCallbacks(dimPageIndicator)
        if (pageIndicatorAlpha >= 0.99f) {
            pageIndicatorFadeAnimator?.cancel()
            pageIndicatorFadeAnimator = null
            pageIndicatorAlpha = 1f
            invalidate()
            return
        }
        pageIndicatorFadeAnimator?.cancel()
        pageIndicatorFadeAnimator =
            ValueAnimator.ofFloat(pageIndicatorAlpha, 1f).apply {
                duration = if (isAlaiWidgetStack) {
                    AlaiWidgetStackPhysics.INDICATOR_SHOW_DURATION_MS
                } else {
                    PAGE_INDICATOR_SHOW_DURATION_MS
                }
                addUpdateListener {
                    pageIndicatorAlpha = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
    }

    private fun schedulePageIndicatorDim() {
        removeCallbacks(dimPageIndicator)
        if (isAttachedToWindow) {
            val delayMs = if (isAlaiWidgetStack) {
                AlaiWidgetStackPhysics.INDICATOR_AUTO_HIDE_DELAY_MS
            } else {
                PAGE_INDICATOR_DIM_DELAY_MS
            }
            postDelayed(dimPageIndicator, delayMs)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshStrategyFromStack()
        updateClippingAndOutlines()
        if (isAlaiWidgetStack && !isReparenting) {
            cancelAlaiAnimations()
            isStackFanned = false
            alaiSwipeCount = 0
            translationZ = 0f
            applyAlaiRestState(fanned = false)
            invalidate()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(width, height)

        val childWidthSpec = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY)
        val childHeightSpec = MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)

        for (i in 0 until childCount) {
            getChildAt(i).measure(childWidthSpec, childHeightSpec)
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val width = right - left
        val height = bottom - top
        for (i in 0 until childCount) {
            getChildAt(i).layout(0, 0, width, height)
        }
        if (changed) {
            refreshStrategyFromStack()
            if (isAlaiWidgetStack) {
                val radius = resolveCardCornerRadius()
                childViews.forEach { applyChildOutline(it, radius) }
            } else {
                invalidateOutline()
            }
            cancelAlaiAnimations()
            snapAnimator?.cancel()
            snapAnimator = null
            isSwiping = false
            isStackFanned = false
            alaiSwipeCount = 0
            translationZ = 0f
        }
        if (isReparenting) return
        if (!isSwiping && snapAnimator?.isRunning != true) {
            currentScroll = currentPage * pageExtent()
        }
        if (isAlaiWidgetStack) {
            if (!isSwiping && alaiSprings.isEmpty()) {
                applyAlaiRestState(fanned = isStackFanned)
            }
        } else {
            updateViewsForScroll(currentScroll)
        }
    }

    private fun updateViewsForScroll(scroll: Float) {
        val extent = pageExtent()
        if (extent <= 0f) return
        val maxScroll = ((childViews.size - 1) * extent).coerceAtLeast(0f)
        val effectiveScroll = if (!isSwiping && snapAnimator?.isRunning != true) {
            scroll.coerceIn(0f, maxScroll)
        } else {
            scroll
        }
        val vertical = isVerticalSwipe

        for (i in childViews.indices) {
            val child = childViews[i]
            val pageOffset = (i * extent) - effectiveScroll
            if (vertical) {
                child.translationX = 0f
                child.translationY = pageOffset
            } else {
                child.translationY = 0f
                child.translationX = pageOffset
            }

            if (abs(pageOffset) < extent) {
                child.visibility = VISIBLE
                val progress = abs(pageOffset) / extent
                // Subtle scale and alpha for depth and physical realism
                val scale = 1f - 0.04f * progress
                val alpha = 1f - 0.15f * progress
                child.scaleX = scale
                child.scaleY = scale
                child.alpha = alpha
            } else {
                child.visibility = INVISIBLE
                child.alpha = 0f
            }
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (childViews.size <= 1 || isReparenting) {
            return super.dispatchTouchEvent(ev)
        }

        val vertical = usesVerticalAxis()
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                lastTouchPos = if (vertical) ev.y else ev.x
                expandTriggeredThisGesture = false
                val wasAnimating = snapAnimator?.isRunning == true
                snapAnimator?.cancel()
                isSwiping = wasAnimating
                if (isSwiping) {
                    showPageIndicator()
                }
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                // Disallow parent page/drawer interception until axis is determined
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (!isSwiping) {
                    if (vertical) {
                        if (abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                            parent?.requestDisallowInterceptTouchEvent(false)
                        }
                    } else if (abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                        parent?.requestDisallowInterceptTouchEvent(false)
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }

        val handled = super.dispatchTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            velocityTracker?.recycle()
            velocityTracker = null
            if (snapAnimator?.isRunning != true && pageIndicatorAlpha > PAGE_INDICATOR_IDLE_ALPHA) {
                schedulePageIndicatorDim()
            }
        }
        // If child widget didn't consume ACTION_DOWN, consume it so we continue to receive MOVE events
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && !handled) {
            return true
        }
        return handled
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (childViews.size <= 1 || isReparenting) {
            return false
        }

        val vertical = usesVerticalAxis()
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                lastTouchPos = if (vertical) ev.y else ev.x
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                velocityTracker?.addMovement(ev)
                val primaryDelta = if (vertical) dy else dx
                val crossDelta = if (vertical) dx else dy
                if (!isSwiping && abs(primaryDelta) > touchSlop && abs(primaryDelta) >= abs(crossDelta)) {
                    if (isAlaiWidgetStack) {
                        beginAlaiDrag()
                        return true
                    }
                    val canScrollNext = primaryDelta < 0 && currentPage < childViews.size - 1
                    val canScrollPrev = primaryDelta > 0 && currentPage > 0
                    if (canScrollNext || canScrollPrev) {
                        isSwiping = true
                        showPageIndicator()
                        lastTouchPos = if (vertical) ev.y else ev.x
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    } else {
                        // At stack edge: allow workspace page / drawer / shade to intercept
                        parent?.requestDisallowInterceptTouchEvent(false)
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isSwiping = false
            }
        }
        return isSwiping
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (childViews.size <= 1 || isReparenting) {
            return super.onTouchEvent(ev)
        }

        velocityTracker?.addMovement(ev)
        val vertical = usesVerticalAxis()

        if (isAlaiWidgetStack) {
            return handleAlaiTouchEvent(ev, vertical)
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                lastTouchPos = if (vertical) ev.y else ev.x
                snapAnimator?.cancel()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                val primaryDelta = if (vertical) dy else dx
                val crossDelta = if (vertical) dx else dy
                val pos = if (vertical) ev.y else ev.x
                if (!isSwiping && abs(primaryDelta) > touchSlop && abs(primaryDelta) > abs(crossDelta)) {
                    val canScrollNext = primaryDelta < 0 && currentPage < childViews.size - 1
                    val canScrollPrev = primaryDelta > 0 && currentPage > 0
                    if (canScrollNext || canScrollPrev) {
                        isSwiping = true
                        showPageIndicator()
                        lastTouchPos = pos
                        parent?.requestDisallowInterceptTouchEvent(true)
                    } else {
                        parent?.requestDisallowInterceptTouchEvent(false)
                    }
                }
                if (isSwiping) {
                    val delta = lastTouchPos - pos
                    lastTouchPos = pos
                    val extent = pageExtent()
                    val maxScroll = ((childViews.size - 1) * extent).coerceAtLeast(0f)
                    val dampedDelta = if ((currentScroll <= 0f && delta < 0f) || (currentScroll >= maxScroll && delta > 0f)) {
                        delta * 0.3f
                    } else {
                        delta
                    }
                    currentScroll += dampedDelta
                    updateViewsForScroll(currentScroll)
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isSwiping) {
                    velocityTracker?.computeCurrentVelocity(1000)
                    val velocity =
                        (if (vertical) velocityTracker?.yVelocity else velocityTracker?.xVelocity)
                            ?: 0f
                    val extent = pageExtent()
                    val progress = if (extent > 0f) currentScroll / extent else currentPage.toFloat()

                    val deltaProgress = progress - currentPage
                    val targetPage = when {
                        ev.actionMasked == MotionEvent.ACTION_CANCEL -> currentPage
                        velocity < -500f -> currentPage + 1
                        velocity > 500f -> currentPage - 1
                        deltaProgress > 0.20f -> currentPage + kotlin.math.ceil(deltaProgress).toInt()
                        deltaProgress < -0.20f -> currentPage + kotlin.math.floor(deltaProgress).toInt()
                        else -> currentPage
                    }.coerceIn(0, childViews.size - 1)

                    if (targetPage != currentPage) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    snapToPage(targetPage, animated = true, velocity = velocity)
                    isSwiping = false
                    velocityTracker?.recycle()
                    velocityTracker = null
                    return true
                }
                isSwiping = false
                velocityTracker?.recycle()
                velocityTracker = null
            }
        }
        return super.onTouchEvent(ev)
    }

    private fun beginAlaiDrag() {
        removeCallbacks(autoCollapseRunnable)
        cancelAlaiDelayedRuns()
        isSwiping = true
        alaiSwipeCount++
        translationZ = 100f
        showPageIndicator()
        parent?.requestDisallowInterceptTouchEvent(true)
        if (!isStackFanned) {
            isStackFanned = true
            fanOutAlaiLayers()
        }
    }

    private fun handleAlaiTouchEvent(ev: MotionEvent, vertical: Boolean): Boolean {
        if (expandTriggeredThisGesture) return true
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                val primaryDelta = if (vertical) dy else dx
                val crossDelta = if (vertical) dx else dy
                if (!isSwiping) {
                    if (abs(primaryDelta) >= touchSlop && abs(primaryDelta) >= abs(crossDelta)) {
                        downX = ev.x
                        downY = ev.y
                        beginAlaiDrag()
                    } else {
                        return true
                    }
                }
                val dm = resources.displayMetrics
                val screenPrimary = (if (vertical) dm.heightPixels else dm.widthPixels).toFloat()
                val screenCross = (if (vertical) dm.widthPixels else dm.heightPixels).toFloat()
                val cardPrimary = (if (vertical) height else width).toFloat()
                val cardCross = (if (vertical) width else height).toFloat()
                val drag = AlaiWidgetStackPhysics.computeDrag(
                    primaryDelta = primaryDelta,
                    crossDelta = crossDelta,
                    primaryScreenExtent = screenPrimary,
                    crossScreenExtent = screenCross,
                    cardPrimaryExtent = cardPrimary,
                    cardCrossExtent = cardCross,
                    swipeCount = alaiSwipeCount,
                    strategy = alaiStrategy,
                    density = dm.density,
                    verticalAxis = vertical,
                )

                if (drag.shouldExpand) {
                    val launcher = activityContext as? Launcher
                    if (launcher != null) {
                        expandTriggeredThisGesture = true
                        isSwiping = false
                        isStackFanned = false
                        alaiSwipeCount = 0
                        translationZ = 0f
                        cancelAlaiAnimations()
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        WidgetStackExpandOverlay.show(launcher, this)
                        return true
                    }
                }

                val count = childViews.size
                val front = childViews.getOrNull(currentPage)
                val prev = if (count > 1) childViews.getOrNull((currentPage + 1) % count) else null
                val prevPrev = if (count > 2) childViews.getOrNull((currentPage + 2) % count) else null
                val follow = AlaiWidgetStackPhysics.FOLLOW_HAND

                if (front != null) {
                    front.visibility = VISIBLE
                    animateAlaiSpring(front, DynamicAnimation.TRANSLATION_X, drag.frontTx, follow)
                    animateAlaiSpring(front, DynamicAnimation.TRANSLATION_Y, drag.frontTy, follow)
                }
                if (prev != null) {
                    prev.visibility = VISIBLE
                    animateAlaiSpring(prev, DynamicAnimation.TRANSLATION_X, drag.prevTx, follow)
                    animateAlaiSpring(prev, DynamicAnimation.TRANSLATION_Y, drag.prevTy, follow)
                    applyChildBlur(prev, drag.prevBlurPx)
                }
                if (prevPrev != null) {
                    prevPrev.visibility = VISIBLE
                    animateAlaiSpring(prevPrev, DynamicAnimation.TRANSLATION_X, drag.prevPrevTx, follow)
                    animateAlaiSpring(prevPrev, DynamicAnimation.TRANSLATION_Y, drag.prevPrevTy, follow)
                    applyChildBlur(prevPrev, drag.prevPrevBlurPx)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!isSwiping) {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return true
                }
                velocityTracker?.computeCurrentVelocity(1000)
                val velX = velocityTracker?.xVelocity ?: 0f
                val velY = velocityTracker?.yVelocity ?: 0f
                val dx = ev.x - downX
                val dy = ev.y - downY
                val dm = resources.displayMetrics
                val primaryDelta = if (vertical) dy else dx
                val crossDelta = if (vertical) dx else dy
                val primaryVel = if (vertical) velY else velX
                val crossVel = if (vertical) velX else velY
                val screenPrimary = (if (vertical) dm.heightPixels else dm.widthPixels).toFloat()
                val screenCross = (if (vertical) dm.widthPixels else dm.heightPixels).toFloat()
                val cardPrimary = (if (vertical) height else width).toFloat()

                val decision = AlaiWidgetStackPhysics.computeFlipDecision(
                    primaryDelta = primaryDelta,
                    primaryScreenExtent = screenPrimary,
                    crossDelta = crossDelta,
                    crossScreenExtent = screenCross,
                    primaryVelocity = primaryVel,
                    crossVelocity = crossVel,
                    cardPrimaryExtent = cardPrimary,
                )

                val count = childViews.size
                val oldTop = childViews.getOrNull(currentPage)
                val willFlip = ev.actionMasked != MotionEvent.ACTION_CANCEL && decision.doPageChange && count > 1
                if (willFlip) {
                    currentPage = if (decision.goForward) {
                        (currentPage + 1) % count
                    } else {
                        (currentPage - 1 + count) % count
                    }
                    stackInfo?.currentIndex = currentPage
                    (activityContext as? Launcher)?.let { launcher ->
                        stackInfo?.let { launcher.modelWriter.updateItemInDatabase(it) }
                    }
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SCROLLED)
                }

                currentScroll = currentPage * pageExtent()
                settleAlaiLayers(
                    activeView = oldTop,
                    fromSpeedPrimary = if (primaryVel < 0f) decision.fromSpeedPrimary else 0f,
                    fromSpeedCross = if (primaryVel < 0f) decision.fromSpeedCross else 0f,
                    vertical = vertical,
                )
                isSwiping = false
                parent?.requestDisallowInterceptTouchEvent(false)
                scheduleAutoCollapse()
                schedulePageIndicatorDim()
                invalidate()
                return true
            }
        }
        return true
    }

    private fun fanOutAlaiLayers() {
        val density = resources.displayMetrics.density
        val count = childViews.size
        val defaultSpec = AlaiWidgetStackPhysics.NON_ACTIVE_SETTLE
        for (layer in 1 until min(count, 3)) {
            val idx = (currentPage + layer) % count
            val v = childViews[idx]
            v.visibility = VISIBLE
            v.translationZ = (3 - layer).toFloat()
            animateAlaiSpring(v, DynamicAnimation.SCALE_X, alaiStrategy.scale(layer), defaultSpec)
            animateAlaiSpring(v, DynamicAnimation.SCALE_Y, alaiStrategy.scale(layer), defaultSpec)
            animateAlaiSpring(v, DynamicAnimation.ALPHA, alaiStrategy.alpha(layer), defaultSpec)
            animateAlaiSpring(v, DynamicAnimation.ROTATION, alaiStrategy.rotation(layer), defaultSpec)
            animateAlaiSpring(v, DynamicAnimation.TRANSLATION_X, alaiStrategy.offsetX(layer, v.measuredWidth, density), defaultSpec)
            animateAlaiSpring(v, DynamicAnimation.TRANSLATION_Y, alaiStrategy.offsetY(layer, density), defaultSpec)
            applyChildBlur(v, alaiStrategy.blurPx(layer, density))
        }
    }

    private fun settleAlaiLayers(
        activeView: View?,
        fromSpeedPrimary: Float,
        fromSpeedCross: Float,
        vertical: Boolean,
    ) {
        val density = resources.displayMetrics.density
        val count = childViews.size
        val maxShow = 3.coerceAtMost(count)
        for (i in 0 until count) {
            val v = childViews[i]
            val layer = (i - currentPage + count) % count
            val isActive = v === activeView
            if (layer >= maxShow) {
                v.translationZ = 0f
                if (isActive) {
                    animateAlaiSpring(v, DynamicAnimation.ALPHA, 0f, AlaiWidgetStackPhysics.FLIP_ALPHA)
                    animateAlaiSpring(v, DynamicAnimation.SCALE_X, 1f, AlaiWidgetStackPhysics.FLIP_SCALE)
                    animateAlaiSpring(v, DynamicAnimation.SCALE_Y, 1f, AlaiWidgetStackPhysics.FLIP_SCALE)
                    animateAlaiSpring(v, DynamicAnimation.ROTATION, 0f, AlaiWidgetStackPhysics.FLIP_ROTATION_BLUR)
                    animateAlaiSpring(v, DynamicAnimation.TRANSLATION_X, 0f, AlaiWidgetStackPhysics.FLIP_TRANSLATION)
                    animateAlaiSpring(v, DynamicAnimation.TRANSLATION_Y, 0f, AlaiWidgetStackPhysics.FLIP_TRANSLATION)
                    applyChildBlur(v, 0f)
                } else {
                    cancelAlaiSpringsFor(v)
                    v.translationX = 0f
                    v.translationY = 0f
                    v.scaleX = 1f
                    v.scaleY = 1f
                    v.rotation = 0f
                    v.alpha = 0f
                    v.visibility = INVISIBLE
                    applyChildBlur(v, 0f)
                }
                continue
            }

            v.visibility = VISIBLE
            v.translationZ = (3 - layer).toFloat()
            val tx = alaiStrategy.offsetX(layer, v.measuredWidth, density)
            val ty = alaiStrategy.offsetY(layer, density)
            val scale = alaiStrategy.scale(layer)
            val rot = alaiStrategy.rotation(layer)
            val alpha = alaiStrategy.alpha(layer)
            val blur = alaiStrategy.blurPx(layer, density)

            if (isActive) {
                val speedX = if (vertical) fromSpeedCross else fromSpeedPrimary
                val speedY = if (vertical) fromSpeedPrimary else fromSpeedCross
                animateAlaiSpring(v, DynamicAnimation.TRANSLATION_X, tx, AlaiWidgetStackPhysics.FLIP_TRANSLATION, speedX)
                animateAlaiSpring(v, DynamicAnimation.TRANSLATION_Y, ty, AlaiWidgetStackPhysics.FLIP_TRANSLATION, speedY)
                animateAlaiSpring(v, DynamicAnimation.ALPHA, alpha, AlaiWidgetStackPhysics.FLIP_ALPHA)
                animateAlaiSpring(v, DynamicAnimation.SCALE_X, scale, AlaiWidgetStackPhysics.FLIP_SCALE)
                animateAlaiSpring(v, DynamicAnimation.SCALE_Y, scale, AlaiWidgetStackPhysics.FLIP_SCALE)
                animateAlaiSpring(v, DynamicAnimation.ROTATION, rot, AlaiWidgetStackPhysics.FLIP_ROTATION_BLUR)
                applyChildBlurDelayed(v, blur, AlaiWidgetStackPhysics.FLIP_ROTATION_BLUR.delayMs)
            } else {
                val spec = AlaiWidgetStackPhysics.NON_ACTIVE_SETTLE
                animateAlaiSpring(v, DynamicAnimation.TRANSLATION_X, tx, spec)
                animateAlaiSpring(v, DynamicAnimation.TRANSLATION_Y, ty, spec)
                animateAlaiSpring(v, DynamicAnimation.ALPHA, alpha, spec)
                animateAlaiSpring(v, DynamicAnimation.SCALE_X, scale, spec)
                animateAlaiSpring(v, DynamicAnimation.SCALE_Y, scale, spec)
                animateAlaiSpring(v, DynamicAnimation.ROTATION, rot, spec)
                applyChildBlur(v, blur)
            }
        }
    }

    private fun scheduleAutoCollapse() {
        removeCallbacks(autoCollapseRunnable)
        if (isAttachedToWindow && isAlaiWidgetStack && childViews.size > 1) {
            postDelayed(autoCollapseRunnable, AlaiWidgetStackPhysics.AUTO_COLLAPSE_DELAY_MS)
        }
    }

    private fun collapseAlaiFan(animated: Boolean) {
        if (!isAlaiWidgetStack) return
        isStackFanned = false
        alaiSwipeCount = 0
        translationZ = 0f
        if (!animated) {
            applyAlaiRestState(fanned = false)
            return
        }
        val count = childViews.size
        val spec = AlaiWidgetStackPhysics.NON_ACTIVE_SETTLE
        for (i in 0 until count) {
            val v = childViews[i]
            val layer = (i - currentPage + count) % count
            if (layer == 0) {
                v.visibility = VISIBLE
                v.translationZ = 3f
                animateAlaiSpring(v, DynamicAnimation.TRANSLATION_X, 0f, spec)
                animateAlaiSpring(v, DynamicAnimation.TRANSLATION_Y, 0f, spec)
                animateAlaiSpring(v, DynamicAnimation.SCALE_X, 1f, spec)
                animateAlaiSpring(v, DynamicAnimation.SCALE_Y, 1f, spec)
                animateAlaiSpring(v, DynamicAnimation.ROTATION, 0f, spec)
                animateAlaiSpring(v, DynamicAnimation.ALPHA, 1f, spec)
                applyChildBlur(v, 0f)
            } else {
                v.translationZ = 0f
                animateAlaiSpring(v, DynamicAnimation.TRANSLATION_X, 0f, spec)
                animateAlaiSpring(v, DynamicAnimation.TRANSLATION_Y, 0f, spec)
                animateAlaiSpring(v, DynamicAnimation.SCALE_X, 1f, spec)
                animateAlaiSpring(v, DynamicAnimation.SCALE_Y, 1f, spec)
                animateAlaiSpring(v, DynamicAnimation.ROTATION, 0f, spec)
                animateAlaiSpring(v, DynamicAnimation.ALPHA, 0f, spec)
                applyChildBlur(v, 0f)
            }
        }
    }

    private fun applyAlaiRestState(fanned: Boolean) {
        val density = resources.displayMetrics.density
        val count = childViews.size
        for (i in 0 until count) {
            val v = childViews[i]
            val layer = (i - currentPage + count) % count
            if (layer == 0) {
                v.visibility = VISIBLE
                v.translationZ = 3f
                v.translationX = 0f
                v.translationY = 0f
                v.scaleX = 1f
                v.scaleY = 1f
                v.rotation = 0f
                v.alpha = 1f
                applyChildBlur(v, 0f)
            } else if (fanned && layer < 3) {
                v.visibility = VISIBLE
                v.translationZ = (3 - layer).toFloat()
                v.translationX = alaiStrategy.offsetX(layer, v.measuredWidth, density)
                v.translationY = alaiStrategy.offsetY(layer, density)
                v.scaleX = alaiStrategy.scale(layer)
                v.scaleY = alaiStrategy.scale(layer)
                v.rotation = alaiStrategy.rotation(layer)
                v.alpha = alaiStrategy.alpha(layer)
                applyChildBlur(v, alaiStrategy.blurPx(layer, density))
            } else {
                v.visibility = INVISIBLE
                v.translationZ = 0f
                v.translationX = 0f
                v.translationY = 0f
                v.scaleX = 1f
                v.scaleY = 1f
                v.rotation = 0f
                v.alpha = 0f
                applyChildBlur(v, 0f)
            }
        }
    }

    private fun animateAlaiSpring(
        view: View,
        property: DynamicAnimation.ViewProperty,
        target: Float,
        spec: AlaiWidgetStackPhysics.SpringSpec,
        startVelocity: Float = 0f,
    ) {
        val key = Pair(view, property)
        val launch = Runnable {
            alaiSprings.remove(key)?.cancel()
            val anim = SpringAnimation(view, property).apply {
                spring = SpringForce(target).apply {
                    stiffness = spec.stiffness
                    dampingRatio = spec.dampingRatio
                }
                if (startVelocity != 0f) {
                    setStartVelocity(startVelocity)
                }
                if (property === DynamicAnimation.ALPHA) {
                    minimumVisibleChange = 0.01f
                } else if (property === DynamicAnimation.SCALE_X || property === DynamicAnimation.SCALE_Y) {
                    minimumVisibleChange = 0.004f
                } else if (property === DynamicAnimation.ROTATION) {
                    minimumVisibleChange = 0.1f
                }
                addEndListener { _, _, _, _ -> alaiSprings.remove(key) }
            }
            alaiSprings[key] = anim
            anim.start()
        }
        if (spec.delayMs > 0L) {
            alaiDelayedRuns.add(launch)
            postDelayed(launch, spec.delayMs)
        } else {
            launch.run()
        }
    }

    private fun applyChildBlur(view: View, radiusPx: Float) {
        if (radiusPx > 0.5f) {
            val clamped = radiusPx.coerceIn(0.5f, AlaiWidgetStackPhysics.MAX_BLUR_RADIUS)
            view.setRenderEffect(RenderEffect.createBlurEffect(clamped, clamped, Shader.TileMode.CLAMP))
        } else {
            view.setRenderEffect(null)
        }
    }

    private fun applyChildBlurDelayed(view: View, radiusPx: Float, delayMs: Long) {
        if (delayMs <= 0L) {
            applyChildBlur(view, radiusPx)
            return
        }
        val task = Runnable { applyChildBlur(view, radiusPx) }
        alaiDelayedRuns.add(task)
        postDelayed(task, delayMs)
    }

    private fun cancelAlaiDelayedRuns() {
        for (r in alaiDelayedRuns) {
            removeCallbacks(r)
        }
        alaiDelayedRuns.clear()
    }

    private fun cancelAlaiSpringsFor(view: View) {
        val iter = alaiSprings.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (e.key.first === view) {
                e.value.cancel()
                iter.remove()
            }
        }
    }

    private fun cancelAlaiAnimations() {
        removeCallbacks(autoCollapseRunnable)
        cancelAlaiDelayedRuns()
        for (anim in alaiSprings.values) {
            anim.cancel()
        }
        alaiSprings.clear()
    }

    fun snapToPage(targetPage: Int, animated: Boolean = true, velocity: Float = 0f) {
        cancelAlaiAnimations()
        snapAnimator?.cancel()
        val clampedPage = targetPage.coerceIn(0, max(0, childViews.size - 1))
        val extent = pageExtent()

        if (isAlaiWidgetStack) {
            val oldTop = childViews.getOrNull(currentPage)
            currentPage = clampedPage
            currentScroll = clampedPage * extent
            stackInfo?.currentIndex = currentPage
            if (!animated || extent <= 0f) {
                applyAlaiRestState(fanned = false)
            } else {
                showPageIndicator()
                isStackFanned = true
                settleAlaiLayers(
                    activeView = oldTop,
                    fromSpeedPrimary = velocity * AlaiWidgetStackPhysics.FLIP_VEL_PRIMARY_SCALE,
                    fromSpeedCross = 0f,
                    vertical = usesVerticalAxis(),
                )
                scheduleAutoCollapse()
                schedulePageIndicatorDim()
            }
            invalidate()
            return
        }

        if (!animated || extent <= 0f) {
            currentPage = clampedPage
            currentScroll = clampedPage * extent
            stackInfo?.currentIndex = currentPage
            updateViewsForScroll(currentScroll)
            invalidate()
            return
        }

        if (childViews.size > 1) {
            showPageIndicator()
        }
        val targetScroll = clampedPage * extent
        val startScroll = currentScroll
        val distance = abs(targetScroll - startScroll)

        if (distance < 1f) {
            currentPage = clampedPage
            currentScroll = targetScroll
            stackInfo?.currentIndex = currentPage
            updateViewsForScroll(currentScroll)
            invalidate()
            schedulePageIndicatorDim()
            return
        }

        val baseDuration = 240L + (distance / extent * 100L).toLong()
        val durationMs = if (abs(velocity) > 1200f) {
            (baseDuration * 0.8f).toLong()
        } else {
            baseDuration
        }.coerceIn(200L, 340L)

        // Apple / One UI fluid spring-like deceleration curve:
        // High initial responsiveness, zero jarring bounce, smooth settling
        val fluidInterpolator = PathInterpolator(0.16f, 1f, 0.3f, 1f)

        snapAnimator = ValueAnimator.ofFloat(startScroll, targetScroll).apply {
            duration = durationMs
            interpolator = fluidInterpolator
            var isCancelled = false
            addUpdateListener { anim ->
                currentScroll = anim.animatedValue as Float
                updateViewsForScroll(currentScroll)
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    isCancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    if (!isCancelled) {
                        currentPage = clampedPage
                        stackInfo?.currentIndex = currentPage
                        currentScroll = targetScroll
                        updateViewsForScroll(currentScroll)
                        invalidate()
                        schedulePageIndicatorDim()
                    }
                }
            })
            start()
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)

        val count = childViews.size
        if (count <= 1 || pageIndicatorAlpha <= 0.01f) return

        val extent = pageExtent()
        if (extent <= 0f) return

        val density = resources.displayMetrics.density
        if (isAlaiWidgetStack) {
            // Alai vertical dot indicator (pa_indicator_dot_size=5dp, margin=8dp, pad=8dp)
            val dotSize = AlaiWidgetStackPhysics.INDICATOR_DOT_SIZE_DP * density
            val dotRadius = dotSize / 2f
            val dotGap = AlaiWidgetStackPhysics.INDICATOR_DOT_MARGIN_DP * density
            val slotStep = dotSize + dotGap
            val totalSpan = (count - 1) * slotStep
            val pad = AlaiWidgetStackPhysics.INDICATOR_PAD_DP * density
            val centerX = width - pad - dotRadius
            val startY = (height - totalSpan) / 2f
            val layerAlpha = (pageIndicatorAlpha * 255).toInt().coerceIn(0, 255)
            val bounds = RectF(
                centerX - dotRadius - 2f,
                startY - dotRadius - 2f,
                centerX + dotRadius + 2f,
                startY + totalSpan + dotRadius + 2f,
            )
            val layer = canvas.saveLayerAlpha(bounds, layerAlpha)
            for (i in 0 until count) {
                val cy = startY + i * slotStep
                canvas.drawCircle(centerX, cy, dotRadius, if (i == currentPage) activeDotPaint else inactiveDotPaint)
            }
            canvas.restoreToCount(layer)
            return
        }
        val dotRadius = 3f * density
        val slotSpacing = 14f * density
        val activeLength = 14f * density
        val bgMainPad = 8f * density
        val bgCrossPad = 4f * density

        val totalTrackSpan = (count - 1) * slotSpacing
        val progress = (currentScroll / extent).coerceIn(0f, (count - 1).toFloat())
        val halfPill = activeLength / 2f

        if (isVerticalSwipe) {
            val centerX = width - (14f * density)
            val trackStartY = (height - totalTrackSpan) / 2f
            val bgRect = RectF(
                centerX - dotRadius - bgCrossPad,
                trackStartY - dotRadius - bgMainPad,
                centerX + dotRadius + bgCrossPad,
                trackStartY + totalTrackSpan + dotRadius + bgMainPad,
            )
            val indicatorLayer = canvas.saveLayerAlpha(bgRect, (pageIndicatorAlpha * 255).toInt())
            canvas.drawRoundRect(bgRect, dotRadius + bgCrossPad, dotRadius + bgCrossPad, dotsBgPaint)
            for (i in 0 until count) {
                val cy = trackStartY + i * slotSpacing
                canvas.drawCircle(centerX, cy, dotRadius, inactiveDotPaint)
            }
            val activeCenterY = trackStartY + progress * slotSpacing
            val activeRect = RectF(
                centerX - dotRadius,
                activeCenterY - halfPill,
                centerX + dotRadius,
                activeCenterY + halfPill,
            )
            canvas.drawRoundRect(activeRect, dotRadius, dotRadius, activeDotPaint)
            canvas.restoreToCount(indicatorLayer)
        } else {
            val trackStartX = (width - totalTrackSpan) / 2f
            val centerY = height - (14f * density)
            val bgRect = RectF(
                trackStartX - dotRadius - bgMainPad,
                centerY - dotRadius - bgCrossPad,
                trackStartX + totalTrackSpan + dotRadius + bgMainPad,
                centerY + dotRadius + bgCrossPad,
            )
            val indicatorLayer = canvas.saveLayerAlpha(bgRect, (pageIndicatorAlpha * 255).toInt())
            canvas.drawRoundRect(bgRect, dotRadius + bgCrossPad, dotRadius + bgCrossPad, dotsBgPaint)
            for (i in 0 until count) {
                val cx = trackStartX + i * slotSpacing
                canvas.drawCircle(cx, centerY, dotRadius, inactiveDotPaint)
            }
            val activeCenterX = trackStartX + progress * slotSpacing
            val activeRect = RectF(
                activeCenterX - halfPill,
                centerY - dotRadius,
                activeCenterX + halfPill,
                centerY + dotRadius,
            )
            canvas.drawRoundRect(activeRect, dotRadius, dotRadius, activeDotPaint)
            canvas.restoreToCount(indicatorLayer)
        }
    }

    override fun getWorkspaceVisualDragBounds(bounds: Rect) {
        bounds.set(0, 0, (measuredWidth * scaleToFit).toInt(), (measuredHeight * scaleToFit).toInt())
    }

    override fun getViewType(): Int = DraggableView.DRAGGABLE_WIDGET

    override fun getTranslateDelegate(): MultiTranslateDelegate = translateDelegate

    override fun setReorderBounceScale(scale: Float) {
        reorderBounceScale = scale
        updateScale()
    }

    override fun getReorderBounceScale(): Float = reorderBounceScale

    fun getScaleToFit(): Float = scaleToFit

    fun setScaleToFit(scale: Float) {
        if (scale == scaleToFit && jellyAnimator?.isRunning == true) return
        scaleToFit = scale
        updateScale()
    }

    fun playClickJelly() {
        getOrCreateJellyAnimator().playOpenJelly(0f, 0f, scaleToFit * reorderBounceScale)
    }

    fun playCloseJelly(travelDx: Float, travelDy: Float, pivotX: Float, pivotY: Float) {
        getOrCreateJellyAnimator().playCloseJelly(
            travelDx,
            travelDy,
            pivotX,
            pivotY,
            scaleToFit * reorderBounceScale,
            FolderJellyAnimator.MULTI_SPAN_CLOSE_AMPLITUDE,
        )
    }

    fun continueCloseJelly(state: FolderJellyAnimator.HandoffState, pivotX: Float, pivotY: Float) {
        getOrCreateJellyAnimator()
            .continueCloseJelly(state, pivotX, pivotY, scaleToFit * reorderBounceScale)
    }

    private fun getOrCreateJellyAnimator(): FolderJellyAnimator =
        jellyAnimator ?: FolderJellyAnimator(this).also { jellyAnimator = it }

    fun cancelClickJelly() {
        jellyAnimator?.takeIf { it.isRunning }?.reset(scaleToFit * reorderBounceScale)
    }

    private fun updateScale() {
        jellyAnimator?.reset()
        scaleX = scaleToFit * reorderBounceScale
        scaleY = scaleToFit * reorderBounceScale
    }

    override fun getPoppableType(): PoppableType = PoppableType.WIDGET

    companion object {
        private const val PAGE_INDICATOR_IDLE_ALPHA = 0f
        private const val PAGE_INDICATOR_DIM_DELAY_MS = 1_000L
        private const val PAGE_INDICATOR_SHOW_DURATION_MS = 120L
        private const val PAGE_INDICATOR_FADE_DURATION_MS = 220L

        @JvmStatic
        fun inflate(
            context: Context,
            parent: ViewGroup?,
            info: WidgetStackInfo,
            itemInflater: ItemInflater<*>,
        ): WidgetStackView {
            val view = WidgetStackView(context)
            view.tag = info
            view.bindStack(info, itemInflater)
            return view
        }
    }
}
