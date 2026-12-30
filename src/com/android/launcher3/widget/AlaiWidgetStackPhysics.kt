/*
 * Copyright (C) 2026 Lunaris CLO
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.launcher3.widget

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Pure physics, layout strategy and spring constants derived from the Alai dump
 * (`MIUIGlobalMinusScreenWidget.apk`: AbstractStackLayout, l5/{a,b,c,d}, g5/{b,c,d,e},
 * StackGridContainer, StackExpandLayer, h5/g StackExpandController and m5/{d,g}).
 */
object AlaiWidgetStackPhysics {

    /** Equivalent unit-mass AndroidX SpringForce params converted from FolmeEase.spring(damping, response). */
    data class SpringSpec(
        val dampingRatio: Float,
        val response: Float,
        val delayMs: Long = 0L,
    ) {
        val stiffness: Float
            get() = folmeToStiffness(response)
    }

    /** Per-span rest-stack visual offsets, rotations, scales, alphas and blur radii (l5/{a,b,c}.java + dimens.xml). */
    data class LayerStrategy(
        val key: String,
        val maxVisibleLayers: Int,
        val scales: FloatArray,
        val rotationsDeg: FloatArray,
        val alphas: FloatArray,
        val leftDp: FloatArray,
        val topDp: FloatArray,
        val blurDp: FloatArray,
        val expandDistFactor: Float,
        val centerL2OffsetX: Boolean = false,
    ) {
        fun scale(layer: Int): Float = scales[layer.coerceIn(0, scales.lastIndex)]
        fun rotation(layer: Int): Float = rotationsDeg[layer.coerceIn(0, rotationsDeg.lastIndex)]
        fun alpha(layer: Int): Float = alphas[layer.coerceIn(0, alphas.lastIndex)]
        fun blurPx(layer: Int, density: Float): Float =
            blurDp[layer.coerceIn(0, blurDp.lastIndex)] * density

        fun offsetX(layer: Int, childWidthPx: Int, density: Float): Float {
            val base = leftDp[layer.coerceIn(0, leftDp.lastIndex)] * density
            if (!centerL2OffsetX || layer != 2) return base
            val s = scale(layer)
            val delta = (childWidthPx - childWidthPx * s) / 2f
            return if (base >= 0f) base + delta else base - delta
        }

        fun offsetY(layer: Int, density: Float): Float =
            topDp[layer.coerceIn(0, topDp.lastIndex)] * density
    }

    enum class SizeGroup { SMALL, MEDIUM, LARGE, XLARGE }

    data class FadeEdgeConfig(
        val paddingPx: Float,
        val maxScrollOffsetPx: Float,
        val layoutOffsetPx: Float,
    )

    data class ExpandConfig(
        val sizeGroup: SizeGroup,
        val top: FadeEdgeConfig,
        val bottom: FadeEdgeConfig,
        val depthScaleMin: Float,
        val depthScaleDecayZ: Float,
        val rubberBandFactor: Float,
        val itemScale: Float,
    )

    data class DragOffsets(
        val dampX: Float,
        val dampY: Float,
        val dist: Float,
        val frontTx: Float,
        val frontTy: Float,
        val prevTx: Float,
        val prevTy: Float,
        val prevBlurPx: Float,
        val prevPrevTx: Float,
        val prevPrevTy: Float,
        val prevPrevBlurPx: Float,
        val shouldExpand: Boolean,
    )

    data class FlipDecision(
        val doPageChange: Boolean,
        val goForward: Boolean,
        val fromSpeedPrimary: Float,
        val fromSpeedCross: Float,
        val dist: Float,
        val distThreshold: Float,
    )

    data class EdgeFadeResult(
        val scale: Float,
        val blurPx: Float,
        val translationZ: Float,
        val alpha: Float,
        val translationY: Float,
    )

    // --- Spring specs from Alai FolmeEase.spring(damping, response) ---
    val FOLLOW_HAND = SpringSpec(dampingRatio = 1.00f, response = 0.12f)
    val FLIP_TRANSLATION = SpringSpec(dampingRatio = 1.00f, response = 0.36f)
    val FLIP_ALPHA = SpringSpec(dampingRatio = 1.00f, response = 0.25f, delayMs = 100L)
    val FLIP_SCALE = SpringSpec(dampingRatio = 1.00f, response = 0.30f)
    val FLIP_ROTATION_BLUR = SpringSpec(dampingRatio = 1.00f, response = 0.30f, delayMs = 60L)
    val NON_ACTIVE_SETTLE = SpringSpec(dampingRatio = 1.00f, response = 0.35f)
    val EXPAND_DEFAULT = SpringSpec(dampingRatio = 1.00f, response = 0.38f)
    val EXPAND_TRANS_X = SpringSpec(dampingRatio = 1.00f, response = 0.35f)
    val EXPAND_TRANS_Y = SpringSpec(dampingRatio = 1.00f, response = 0.45f)
    val EXPAND_ALPHA = SpringSpec(dampingRatio = 1.00f, response = 0.25f, delayMs = 100L)
    val EXPAND_TRANS_Z = SpringSpec(dampingRatio = 1.00f, response = 0.15f, delayMs = 300L)
    val COLLAPSE_RESTORE = SpringSpec(dampingRatio = 1.00f, response = 0.35f)
    val TOP_BTN_ENTER = SpringSpec(dampingRatio = 1.00f, response = 0.33f)
    val TOP_BTN_DISMISS = SpringSpec(dampingRatio = 1.00f, response = 0.28f)
    val GRID_REORDER = SpringSpec(dampingRatio = 0.90f, response = 0.30f)
    val GRID_DELETE = SpringSpec(dampingRatio = 1.00f, response = 0.33f)
    val GRID_BACKDROP = SpringSpec(dampingRatio = 0.90f, response = 0.30f)

    // --- Gesture, timing and visual constants ---
    const val AUTO_COLLAPSE_DELAY_MS = 1_500L
    const val INDICATOR_SHOW_DURATION_MS = 200L
    const val INDICATOR_HIDE_DURATION_MS = 250L
    const val INDICATOR_AUTO_HIDE_DELAY_MS = 1_500L
    const val INDICATOR_DOT_SIZE_DP = 5f
    const val INDICATOR_DOT_MARGIN_DP = 8f
    const val INDICATOR_PAD_DP = 8f

    const val FOLLOW_CROSS_FACTOR = 0.15f
    const val PREV_FOLLOW_FACTOR = 0.10f
    const val PREV_PREV_FOLLOW_FACTOR = 0.01f
    const val FLIP_DISTANCE_RATIO = 0.75f
    const val FLIP_VELOCITY_THRESHOLD = 3_000f
    const val FLIP_VEL_PRIMARY_SCALE = 4.0f
    const val FLIP_VEL_PRIMARY_MIN = -30_000f
    const val FLIP_VEL_PRIMARY_MAX = 20_000f
    const val FLIP_VEL_CROSS_SCALE = 2.0f

    const val LAYER1_BLUR_DP = 4f
    const val LAYER2_BLUR_DP = 5f
    const val LAYER1_BLUR_DIVISOR = 2_000f
    const val LAYER2_BLUR_DIVISOR = 1_000f
    const val MAX_BLUR_RADIUS = 100f

    const val DEFAULT_CARD_RADIUS_DP = 20f
    const val BACKDROP_BLUR_DP = 28f
    const val BACKDROP_SCRIM_COLOR = 0x59000000

    const val EXPAND_TOP_MARGIN_DP = 10f
    const val EXPAND_BTN_BAR_MARGIN_DP = 28f
    const val EXPAND_BTN_WIDTH_DP = 82f
    const val EXPAND_BTN_HEIGHT_DP = 36f
    const val EXPAND_ITEM_MARGIN_DP = 20f
    const val EXPAND_DRAG_SAFETY_DP = 20f
    const val EXPAND_BADGE_SIZE_DP = 24f
    const val EXPAND_BADGE_OFFSET_DP = 5f
    const val EXPAND_BADGE_TOUCH_EXPAND_DP = 11f
    const val EXPAND_PRESS_SCALE_MULTIPLIER = 1.05f
    const val EXPAND_BTN_ADD_BG = 0x24FFFFFF
    const val EXPAND_BTN_APPLY_BG = 0xFF3482FF.toInt()
    const val EXPAND_DELETE_SCALE = 0.5f
    const val EXPAND_COLLAPSE_BACKDROP_MS = 300L
    const val EXPAND_DRAG_LIFT_Z_DP = 10f

    private const val EDGE_FADE_Z_MULTIPLIER = 1.5f
    private const val EDGE_FADE_ALPHA_DIVISOR = 1_300f
    private const val EDGE_FADE_BLUR_DIVISOR = 1_000f
    private const val EDGE_FADE_BLUR_MULTIPLIER = 30f
    private const val COMPACT_VIEWPORT_HEIGHT_DP = 700f

    private val DEFAULT_ALPHAS = floatArrayOf(1.0f, 1.0f, 0.6f, 0.0f)
    private val DEFAULT_BLUR_DP = floatArrayOf(0.0f, LAYER1_BLUR_DP, LAYER2_BLUR_DP, 0.0f)
    private val DEFAULT_SCALES = floatArrayOf(1.0f, 0.95f, 0.91f)
    private val COMPACT_SCALES = floatArrayOf(1.0f, 0.95f, 0.80f)
    private val XLARGE_SCALES = floatArrayOf(1.0f, 0.94f, 0.90f)
    private val DEFAULT_ROTATIONS = floatArrayOf(0.0f, 3.0f, -5.0f)
    private val WIDE_ROTATIONS = floatArrayOf(0.0f, 3.0f, -3.0f)

    private val STRATEGY_2X1 = LayerStrategy(
        key = "2x1",
        maxVisibleLayers = 4,
        scales = COMPACT_SCALES,
        rotationsDeg = WIDE_ROTATIONS,
        alphas = DEFAULT_ALPHAS,
        leftDp = floatArrayOf(0f, -0.18f, -21.27f),
        topDp = floatArrayOf(0f, -5.40f, 2.22f),
        blurDp = DEFAULT_BLUR_DP,
        expandDistFactor = 2.4f,
    )

    private val STRATEGY_4X1 = LayerStrategy(
        key = "4x1",
        maxVisibleLayers = 4,
        scales = COMPACT_SCALES,
        rotationsDeg = WIDE_ROTATIONS,
        alphas = DEFAULT_ALPHAS,
        leftDp = floatArrayOf(0f, 8.45f, -44.0f),
        topDp = floatArrayOf(0f, -4.70f, -0.76f),
        blurDp = DEFAULT_BLUR_DP,
        expandDistFactor = 2.4f,
    )

    private val STRATEGY_2X2 = LayerStrategy(
        key = "2x2",
        maxVisibleLayers = 7,
        scales = DEFAULT_SCALES,
        rotationsDeg = DEFAULT_ROTATIONS,
        alphas = DEFAULT_ALPHAS,
        leftDp = floatArrayOf(0f, 8.0f, -14.0f),
        topDp = floatArrayOf(0f, -11.0f, 3.0f),
        blurDp = DEFAULT_BLUR_DP,
        expandDistFactor = 1.2f,
    )

    private val STRATEGY_2X3 = LayerStrategy(
        key = "2x3",
        maxVisibleLayers = 7,
        scales = DEFAULT_SCALES,
        rotationsDeg = DEFAULT_ROTATIONS,
        alphas = DEFAULT_ALPHAS,
        leftDp = floatArrayOf(0f, 7.0f, -13.0f),
        topDp = floatArrayOf(0f, -5.0f, 5.0f),
        blurDp = DEFAULT_BLUR_DP,
        expandDistFactor = 0.8f,
    )

    private val STRATEGY_4X2 = LayerStrategy(
        key = "4x2",
        maxVisibleLayers = 7,
        scales = DEFAULT_SCALES,
        rotationsDeg = WIDE_ROTATIONS,
        alphas = DEFAULT_ALPHAS,
        leftDp = floatArrayOf(0f, 14.0f, -7.0f),
        topDp = floatArrayOf(0f, -5.0f, 0.0f),
        blurDp = DEFAULT_BLUR_DP,
        expandDistFactor = 1.2f,
        centerL2OffsetX = true,
    )

    private val STRATEGY_4X4 = LayerStrategy(
        key = "4x4",
        maxVisibleLayers = 7,
        scales = XLARGE_SCALES,
        rotationsDeg = DEFAULT_ROTATIONS,
        alphas = DEFAULT_ALPHAS,
        leftDp = floatArrayOf(0f, 14.0f, -17.0f),
        topDp = floatArrayOf(0f, 1.6f, 4.0f),
        blurDp = DEFAULT_BLUR_DP,
        expandDistFactor = 0.6f,
    )

    private val STRATEGY_DEFAULT = LayerStrategy(
        key = "default",
        maxVisibleLayers = 7,
        scales = DEFAULT_SCALES,
        rotationsDeg = DEFAULT_ROTATIONS,
        alphas = DEFAULT_ALPHAS,
        leftDp = floatArrayOf(0f, 0f, 0f),
        topDp = floatArrayOf(0f, 0f, 0f),
        blurDp = DEFAULT_BLUR_DP,
        expandDistFactor = 1.2f,
    )

    fun folmeToStiffness(response: Float): Float {
        val omega = (2.0 * PI) / response.coerceAtLeast(0.01f).toDouble()
        return (omega * omega).toFloat()
    }

    fun resolveLayerStrategy(spanX: Int, spanY: Int): LayerStrategy = when {
        spanX == 2 && spanY == 1 -> STRATEGY_2X1
        spanX == 2 && spanY == 2 -> STRATEGY_2X2
        spanX == 2 && spanY == 3 -> STRATEGY_2X3
        spanX == 4 && spanY == 1 -> STRATEGY_4X1
        spanX == 4 && spanY == 2 -> STRATEGY_4X2
        spanX == 4 && spanY == 4 -> STRATEGY_4X4
        else -> STRATEGY_DEFAULT
    }

    /**
     * Exact cubic saturation rubber-band from `com.bumptech.glide.d.d(v, M)`.
     * Derivative is 1 at 0 and 0 at |v| == M, saturating smoothly at M / 3.
     */
    fun rubberBand(delta: Float, maxExtent: Float): Float {
        if (maxExtent <= 0f) return 0f
        val sign = if (delta >= 0f) 1f else -1f
        val t = min(abs(delta) / maxExtent, 1f)
        val t2 = t * t
        return ((t2 * t) / 3f - t2 + t) * maxExtent * sign
    }

    /**
     * Exact follow-hand multiplier from `AbstractStackLayout.onTouchEvent`.
     * Gives 0.50 on first swipe, stiffening progressively to 0.20 on swipe 4+.
     */
    fun followFactor(swipeCount: Int): Float {
        val normalized = when {
            swipeCount >= 4 -> 0f
            swipeCount <= -4 -> 1f
            else -> (1f - swipeCount / 4f) / 2f
        }
        return 0.2f + 0.8f * normalized
    }

    fun computeDrag(
        primaryDelta: Float,
        crossDelta: Float,
        primaryScreenExtent: Float,
        crossScreenExtent: Float,
        cardPrimaryExtent: Float,
        cardCrossExtent: Float,
        swipeCount: Int,
        strategy: LayerStrategy,
        density: Float,
        verticalAxis: Boolean,
    ): DragOffsets {
        val dampPrimary = rubberBand(primaryDelta, primaryScreenExtent)
        val dampCross = rubberBand(crossDelta, crossScreenExtent)
        val dist = hypot(dampCross.toDouble(), dampPrimary.toDouble()).toFloat()
        val factor = followFactor(swipeCount)

        val frontPrimary = dampPrimary * factor
        val frontCross = dampCross * FOLLOW_CROSS_FACTOR

        val l1RestX = strategy.offsetX(1, if (verticalAxis) cardCrossExtent.toInt() else cardPrimaryExtent.toInt(), density)
        val l1RestY = strategy.offsetY(1, density)
        val l2RestX = strategy.offsetX(2, if (verticalAxis) cardCrossExtent.toInt() else cardPrimaryExtent.toInt(), density)
        val l2RestY = strategy.offsetY(2, density)

        val prevTx: Float
        val prevTy: Float
        val prevPrevTx: Float
        val prevPrevTy: Float
        if (verticalAxis) {
            prevTx = l1RestX + dampCross * FOLLOW_CROSS_FACTOR * PREV_FOLLOW_FACTOR
            prevTy = l1RestY + dampPrimary * PREV_FOLLOW_FACTOR
            prevPrevTx = l2RestX + dampCross * PREV_PREV_FOLLOW_FACTOR
            prevPrevTy = l2RestY + dampPrimary * PREV_PREV_FOLLOW_FACTOR
        } else {
            prevTx = l1RestX + dampPrimary * PREV_FOLLOW_FACTOR
            prevTy = l1RestY + dampCross * FOLLOW_CROSS_FACTOR * PREV_FOLLOW_FACTOR
            prevPrevTx = l2RestX + dampPrimary * PREV_PREV_FOLLOW_FACTOR
            prevPrevTy = l2RestY + dampCross * PREV_PREV_FOLLOW_FACTOR
        }

        val prevBlur = (strategy.blurPx(1, density) - dist / LAYER1_BLUR_DIVISOR)
            .coerceIn(0f, MAX_BLUR_RADIUS)
        val prevPrevBlur = (strategy.blurPx(2, density) - dist / LAYER2_BLUR_DIVISOR)
            .coerceIn(0f, MAX_BLUR_RADIUS)

        val expandThreshold = cardPrimaryExtent * strategy.expandDistFactor
        val shouldExpand = expandThreshold > 0f && abs(dist) > expandThreshold

        return DragOffsets(
            dampX = if (verticalAxis) dampCross else dampPrimary,
            dampY = if (verticalAxis) dampPrimary else dampCross,
            dist = dist,
            frontTx = if (verticalAxis) frontCross else frontPrimary,
            frontTy = if (verticalAxis) frontPrimary else frontCross,
            prevTx = prevTx,
            prevTy = prevTy,
            prevBlurPx = prevBlur,
            prevPrevTx = prevPrevTx,
            prevPrevTy = prevPrevTy,
            prevPrevBlurPx = prevPrevBlur,
            shouldExpand = shouldExpand,
        )
    }

    fun computeFlipDecision(
        primaryDelta: Float,
        primaryScreenExtent: Float,
        crossDelta: Float,
        crossScreenExtent: Float,
        primaryVelocity: Float,
        crossVelocity: Float,
        cardPrimaryExtent: Float,
    ): FlipDecision {
        val dampPrimary = rubberBand(primaryDelta, primaryScreenExtent)
        val dampCross = rubberBand(crossDelta, crossScreenExtent)
        val dist = hypot(dampCross.toDouble(), dampPrimary.toDouble()).toFloat()
        val distThreshold = (cardPrimaryExtent / 4f) * 3f
        val fastFling = abs(primaryVelocity) > FLIP_VELOCITY_THRESHOLD
        val doPageChange = dist > distThreshold || fastFling
        val goForward = if (fastFling) primaryVelocity < 0f else primaryDelta < 0f
        val clampedPrimarySpeed =
            (primaryVelocity * FLIP_VEL_PRIMARY_SCALE).coerceIn(FLIP_VEL_PRIMARY_MIN, FLIP_VEL_PRIMARY_MAX)
        return FlipDecision(
            doPageChange = doPageChange,
            goForward = goForward,
            fromSpeedPrimary = clampedPrimarySpeed,
            fromSpeedCross = crossVelocity * FLIP_VEL_CROSS_SCALE,
            dist = dist,
            distThreshold = distThreshold,
        )
    }

    fun resolveExpandConfig(
        spanX: Int,
        spanY: Int,
        viewportHeightPx: Int,
        density: Float,
    ): ExpandConfig {
        val group = when {
            spanY == 1 && (spanX <= 2 || spanX == 4) -> SizeGroup.SMALL
            spanY == 2 && (spanX <= 2 || spanX == 4) -> SizeGroup.MEDIUM
            spanX == 2 && spanY == 3 -> SizeGroup.LARGE
            else -> SizeGroup.XLARGE
        }
        val heightDp = if (density > 0f && viewportHeightPx > 0) {
            viewportHeightPx / density
        } else {
            COMPACT_VIEWPORT_HEIGHT_DP
        }
        // Adapt paddings proportionally on short/landscape/split-screen viewports.
        val padScale = (heightDp / COMPACT_VIEWPORT_HEIGHT_DP).coerceIn(0.45f, 1.0f)

        return when (group) {
            SizeGroup.SMALL -> ExpandConfig(
                sizeGroup = group,
                top = FadeEdgeConfig(190f * padScale * density, 40f * density, 60f * padScale * density),
                bottom = FadeEdgeConfig(120f * padScale * density, 40f * density, 0f),
                depthScaleMin = 0.55f,
                depthScaleDecayZ = 1_500f,
                rubberBandFactor = 1.0f,
                itemScale = 1.0f,
            )
            SizeGroup.MEDIUM -> ExpandConfig(
                sizeGroup = group,
                top = FadeEdgeConfig(230f * padScale * density, 40f * density, 20f * padScale * density),
                bottom = FadeEdgeConfig(160f * padScale * density, 40f * density, 0f),
                depthScaleMin = 0.55f,
                depthScaleDecayZ = 1_500f,
                rubberBandFactor = 1.0f,
                itemScale = 1.0f,
            )
            SizeGroup.LARGE -> ExpandConfig(
                sizeGroup = group,
                top = FadeEdgeConfig(250f * padScale * density, 40f * density, 0f),
                bottom = FadeEdgeConfig(160f * padScale * density, 40f * density, 0f),
                depthScaleMin = 0.55f,
                depthScaleDecayZ = 1_500f,
                rubberBandFactor = 1.0f,
                itemScale = 1.0f,
            )
            SizeGroup.XLARGE -> ExpandConfig(
                sizeGroup = group,
                top = FadeEdgeConfig(259f * padScale * density, 50f * density, -50f * padScale * density),
                bottom = FadeEdgeConfig(160f * padScale * density, 50f * density, 0f),
                depthScaleMin = 0.65f,
                depthScaleDecayZ = 1_400f,
                rubberBandFactor = 0.6f,
                itemScale = 0.756f,
            )
        }
    }

    /**
     * Exact edge-fade depth curve from `StackGridContainer.b(childCenterY, viewportCenterY, viewportHeight)`.
     */
    fun calculateEdgeFade(
        childCenterY: Float,
        viewportCenterY: Float,
        viewportHeight: Float,
        config: ExpandConfig,
    ): EdgeFadeResult {
        val offsetY = childCenterY - viewportCenterY
        val halfViewport = viewportHeight / 2f
        val topFlatRange = max(0f, halfViewport - config.top.paddingPx)
        val bottomFlatRange = max(0f, halfViewport - config.bottom.paddingPx)

        val isTopOvershoot: Boolean
        val rawOffset: Float
        when {
            offsetY <= -topFlatRange -> {
                rawOffset = -offsetY - topFlatRange
                isTopOvershoot = true
            }
            offsetY >= bottomFlatRange -> {
                rawOffset = offsetY - bottomFlatRange
                isTopOvershoot = false
            }
            else -> {
                return EdgeFadeResult(
                    scale = 1f,
                    blurPx = 0f,
                    translationZ = 0f,
                    alpha = 1f,
                    translationY = 0f,
                )
            }
        }

        val maxScroll = max(
            1f,
            if (isTopOvershoot) config.top.maxScrollOffsetPx else config.bottom.maxScrollOffsetPx,
        )
        val inv = 1f - (rawOffset / maxScroll).coerceIn(0f, 1f)
        val rawZ = rawOffset * (1f - inv * inv * inv)
        val targetZ = EDGE_FADE_Z_MULTIPLIER * rawZ
        val alpha = (1f - targetZ / EDGE_FADE_ALPHA_DIVISOR).coerceIn(0f, 1f)
        val blur = ((targetZ / EDGE_FADE_BLUR_DIVISOR) * EDGE_FADE_BLUR_MULTIPLIER)
            .coerceIn(0f, MAX_BLUR_RADIUS)

        val decay = max(1f, maxScroll * config.rubberBandFactor)
        var ty = rawOffset - decay * (1f - exp((-rawOffset / decay).toDouble()).toFloat())
        if (!isTopOvershoot) ty = -ty

        val minScale = config.depthScaleMin.coerceIn(0f, 1f)
        val scaleDecay = max(1f, config.depthScaleDecayZ)
        val scale = (minScale + (1f - minScale) * exp((-max(0f, targetZ) / scaleDecay).toDouble()).toFloat())
            .coerceIn(minScale, 1f)

        return EdgeFadeResult(
            scale = scale,
            blurPx = blur,
            translationZ = -targetZ,
            alpha = alpha,
            translationY = ty,
        )
    }
}
