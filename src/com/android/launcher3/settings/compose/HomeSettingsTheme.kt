/*
 * Copyright (C) 2024-2026 Lunaris AOSP
 * Copyright (C) 2025 AxionOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
    androidx.compose.ui.text.ExperimentalTextApi::class,
)

package com.android.launcher3.settings.compose

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.DeviceFontFamilyName
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import com.android.launcher3.util.LauncherOverscroll
import java.util.function.Consumer

private val CommandDarkColorScheme = darkColorScheme(
    primary = Color(0xFFF3F4F7),
    onPrimary = Color(0xFF08090C),
    primaryContainer = Color(0xFF191C23),
    onPrimaryContainer = Color(0xFFF3F4F7),
    secondary = Color(0xFF939AAA),
    onSecondary = Color(0xFF08090C),
    secondaryContainer = Color(0xFF1E222B),
    onSecondaryContainer = Color(0xFFF3F4F7),
    tertiary = Color(0xFF34C759),
    onTertiary = Color(0xFF06210E),
    tertiaryContainer = Color(0xFF0F3320),
    onTertiaryContainer = Color(0xFF4ADE80),
    error = Color(0xFFFF5B57),
    onError = Color(0xFF2B0909),
    errorContainer = Color(0xFF361416),
    onErrorContainer = Color(0xFFFF9B98),
    background = Color(0xFF08090C),
    onBackground = Color(0xFFF3F4F7),
    surface = Color(0xFF08090C),
    onSurface = Color(0xFFF3F4F7),
    surfaceVariant = Color(0xFF191C23),
    onSurfaceVariant = Color(0xFF939AAA),
    surfaceContainerLowest = Color(0xFF0D0F14),
    surfaceContainerLow = Color(0xFF111318),
    surfaceContainer = Color(0xFF161920),
    surfaceContainerHigh = Color(0xFF191C23),
    surfaceContainerHighest = Color(0xFF20232C),
    surfaceBright = Color(0xFF111318),
    outline = Color(0xFF3D4352),
    outlineVariant = Color(0x14FFFFFF),
)

private val CommandLightColorScheme = lightColorScheme(
    primary = Color(0xFF0F1116),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFF2F3F6),
    onPrimaryContainer = Color(0xFF0F1116),
    secondary = Color(0xFF555C6B),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFECEEF3),
    onSecondaryContainer = Color(0xFF0F1116),
    tertiary = Color(0xFF1B8A3E),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFE1F4E6),
    onTertiaryContainer = Color(0xFF0D4B21),
    error = Color(0xFFC62828),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFDE8E8),
    onErrorContainer = Color(0xFF7F1D1D),
    background = Color(0xFFF6F6F8),
    onBackground = Color(0xFF0F1116),
    surface = Color(0xFFF6F6F8),
    onSurface = Color(0xFF0F1116),
    surfaceVariant = Color(0xFFF2F3F6),
    onSurfaceVariant = Color(0xFF555C6B),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFF1F2F6),
    surfaceContainerHigh = Color(0xFFF2F3F6),
    surfaceContainerHighest = Color(0xFFE7E9EF),
    surfaceBright = Color(0xFFFFFFFF),
    outline = Color(0xFFAEB5C2),
    outlineVariant = Color(0x170F1219),
)

internal val LocalHomeSettingsBlurEnabled = staticCompositionLocalOf { false }

@Composable
internal fun commandSectionLabelColor(): Color =
    if (isSystemInDarkTheme()) Color(0xFF6B7282) else Color(0xFF7E8594)

@Composable
internal fun rememberHomeCrossWindowBlurEnabled(): Boolean {
    val context = LocalContext.current
    val wm = remember(context) { context.getSystemService(WindowManager::class.java) }
    var enabled by remember(wm) { mutableStateOf(wm?.isCrossWindowBlurEnabled == true) }
    DisposableEffect(wm) {
        if (wm == null) return@DisposableEffect onDispose {}
        val listener = Consumer<Boolean> { enabled = it }
        wm.addCrossWindowBlurEnabledListener(context.mainExecutor, listener)
        enabled = wm.isCrossWindowBlurEnabled
        onDispose { wm.removeCrossWindowBlurEnabledListener(listener) }
    }
    return enabled
}

@Composable
internal fun ApplyHomeSheetBlur(
    isDark: Boolean,
    blurEnabled: Boolean = LocalHomeSettingsBlurEnabled.current,
) {
    val view = LocalView.current
    val density = LocalDensity.current
    val blurRadiusPx = remember(density) { with(density) { 14.dp.roundToPx().coerceIn(24, 56) } }
    DisposableEffect(view, isDark, blurEnabled, blurRadiusPx) {
        val window = (view.parent as? DialogWindowProvider)?.window ?: return@DisposableEffect onDispose {}
        val params = window.attributes
        val hadBlurFlag = (params.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND) != 0
        val prevRadius = params.blurBehindRadius
        val prevDim = params.dimAmount
        if (blurEnabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            window.attributes = window.attributes.apply {
                blurBehindRadius = blurRadiusPx
                dimAmount = if (isDark) 0.40f else 0.24f
            }
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            window.attributes = window.attributes.apply {
                blurBehindRadius = 0
                dimAmount = if (isDark) 0.56f else 0.36f
            }
        }
        onDispose {
            val restore = window.attributes
            if (hadBlurFlag) {
                window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            }
            restore.blurBehindRadius = prevRadius
            restore.dimAmount = prevDim
            window.attributes = restore
        }
    }
}

internal fun commandGroupedShape(first: Boolean, last: Boolean, radius: Dp = 16.dp) =
    RoundedCornerShape(
        topStart = if (first) radius else 0.dp,
        topEnd = if (first) radius else 0.dp,
        bottomStart = if (last) radius else 0.dp,
        bottomEnd = if (last) radius else 0.dp,
    )

@Composable
internal fun Modifier.commandGroupSlice(
    first: Boolean,
    last: Boolean,
    radiusDp: Dp = 16.dp,
): Modifier {
    val stroke = MaterialTheme.colorScheme.outlineVariant
    val shape = commandGroupedShape(first, last, radiusDp)
    return this
        .clip(shape)
        .drawBehind {
            val s = 1.dp.toPx()
            val half = s / 2f
            val r = radiusDp.toPx()
            drawLine(stroke, Offset(half, if (first) r else 0f), Offset(half, if (last) size.height - r else size.height), s)
            drawLine(stroke, Offset(size.width - half, if (first) r else 0f), Offset(size.width - half, if (last) size.height - r else size.height), s)
            if (first && !last) {
                drawLine(stroke, Offset(r, half), Offset(size.width - r, half), s)
            }
            if (last && !first) {
                drawLine(stroke, Offset(r, size.height - half), Offset(size.width - r, size.height - half), s)
            }
            if (!last) {
                val inset = 14.dp.toPx()
                drawLine(stroke, Offset(inset, size.height - half), Offset(size.width - inset, size.height - half), s)
            }
        }
        .then(if (first && last) Modifier.border(1.dp, stroke, shape) else Modifier)
}

@Composable
fun HomeSettingsTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val colors = if (dark) CommandDarkColorScheme else CommandLightColorScheme
    val blurEnabled = rememberHomeCrossWindowBlurEnabled()
    val view = LocalView.current
    if (!view.isInEditMode) {
        val activity = context.findActivity()
        if (activity != null) {
            SideEffect {
                val controller = WindowCompat.getInsetsController(activity.window, view)
                controller.isAppearanceLightStatusBars = !dark
                controller.isAppearanceLightNavigationBars = !dark
            }
        }
    }
    val typography =
        remember(context) {
            val base = Typography()
            val brand =
                configuredFont(
                    context,
                    "config_headlineFontFamily",
                    "config_headlineFontFamilyMedium",
                )
            val plain =
                configuredFont(context, "config_bodyFontFamily", "config_bodyFontFamilyMedium")
            fun adapt(
                style: TextStyle,
                family: FontFamily?,
                token: String,
                emphasized: Boolean,
            ): TextStyle =
                style.copy(
                    fontFamily =
                        family
                            ?: FontFamily(
                                Font(
                                    DeviceFontFamilyName(
                                        "variable-$token" + if (emphasized) "-emphasized" else ""
                                    )
                                )
                            ),
                    fontWeight = if (emphasized) FontWeight.SemiBold else style.fontWeight,
                    hyphens = Hyphens.Auto,
                )
            base.copy(
                displayLarge = adapt(base.displayLarge, brand, "display-large", false),
                displayLargeEmphasized =
                    adapt(base.displayLargeEmphasized, brand, "display-large", true),
                displayMedium = adapt(base.displayMedium, brand, "display-medium", false),
                displayMediumEmphasized =
                    adapt(base.displayMediumEmphasized, brand, "display-medium", true),
                displaySmall = adapt(base.displaySmall, brand, "display-small", false),
                displaySmallEmphasized =
                    adapt(base.displaySmallEmphasized, brand, "display-small", true),
                headlineLarge = adapt(base.headlineLarge, brand, "headline-large", false),
                headlineLargeEmphasized =
                    adapt(base.headlineLargeEmphasized, brand, "headline-large", true),
                headlineMedium = adapt(base.headlineMedium, brand, "headline-medium", false),
                headlineMediumEmphasized =
                    adapt(base.headlineMediumEmphasized, brand, "headline-medium", true),
                headlineSmall = adapt(base.headlineSmall, brand, "headline-small", false),
                headlineSmallEmphasized =
                    adapt(base.headlineSmallEmphasized, brand, "headline-small", true),
                titleLarge = adapt(base.titleLarge, brand, "title-large", false),
                titleLargeEmphasized = adapt(base.titleLargeEmphasized, brand, "title-large", true),
                titleMedium = adapt(base.titleMedium, brand, "title-medium", false),
                titleMediumEmphasized =
                    adapt(base.titleMediumEmphasized, brand, "title-medium", true),
                titleSmall = adapt(base.titleSmall, brand, "title-small", false),
                titleSmallEmphasized = adapt(base.titleSmallEmphasized, brand, "title-small", true),
                bodyLarge = adapt(base.bodyLarge, plain, "body-large", false),
                bodyLargeEmphasized = adapt(base.bodyLargeEmphasized, plain, "body-large", true),
                bodyMedium = adapt(base.bodyMedium, plain, "body-medium", false),
                bodyMediumEmphasized = adapt(base.bodyMediumEmphasized, plain, "body-medium", true),
                bodySmall = adapt(base.bodySmall, plain, "body-small", false),
                bodySmallEmphasized = adapt(base.bodySmallEmphasized, plain, "body-small", true),
                labelLarge = adapt(base.labelLarge, plain, "label-large", false),
                labelLargeEmphasized = adapt(base.labelLargeEmphasized, plain, "label-large", true),
                labelMedium = adapt(base.labelMedium, plain, "label-medium", false),
                labelMediumEmphasized =
                    adapt(base.labelMediumEmphasized, plain, "label-medium", true),
                labelSmall = adapt(base.labelSmall, plain, "label-small", false),
                labelSmallEmphasized = adapt(base.labelSmallEmphasized, plain, "label-small", true),
            )
        }
    CompositionLocalProvider(LocalHomeSettingsBlurEnabled provides blurEnabled) {
        MaterialExpressiveTheme(
            colorScheme = colors,
            typography = typography,
            motionScheme = MotionScheme.standard(),
            shapes =
                Shapes(
                    extraSmall = RoundedCornerShape(8.dp),
                    small = RoundedCornerShape(10.dp),
                    medium = RoundedCornerShape(12.dp),
                    large = RoundedCornerShape(16.dp),
                    extraLarge = RoundedCornerShape(22.dp),
                ),
            content = { LauncherOverscroll(content) },
        )
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private fun configuredFont(context: Context, normalKey: String, mediumKey: String): FontFamily? {
    fun config(name: String): String {
        val id = context.resources.getIdentifier(name, "string", "android")
        return if (id != 0) context.getString(id) else ""
    }
    val normal = config(normalKey)
    val medium = config(mediumKey)
    if (
        normal.isEmpty() ||
            medium.isEmpty() ||
            normal == "sans-serif" && medium == "sans-serif-medium"
    )
        return null
    return FontFamily(
        Font(DeviceFontFamilyName(normal), FontWeight.Normal),
        Font(DeviceFontFamilyName(medium), FontWeight.Medium),
        Font(DeviceFontFamilyName(medium), FontWeight.SemiBold),
    )
}
