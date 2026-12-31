/*
 * Copyright (C) 2026 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */
@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
)

package com.android.launcher3.settings.compose

import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DragHandle
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.preference.ListPreference
import androidx.preference.Preference
import com.android.launcher3.LauncherAppState
import com.android.launcher3.LauncherPrefs
import com.android.launcher3.R
import com.android.launcher3.notification.NotificationListener
import com.android.launcher3.qsb.DockSearchWidgetHelper
import com.android.launcher3.search.universal.UniversalSearchResults
import com.android.launcher3.settings.NotificationDotsPreference
import com.android.launcher3.settings.SearchProviderPreference
import com.android.launcher3.settings.SearchSectionOrderPreference
import com.android.launcher3.settings.preferences.ColorPreference
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SettingsDialog(pref: Preference, onDismiss: () -> Unit) {
    when (pref) {
        is ColorPreference -> ColorSheet(pref, onDismiss)
        is SearchProviderPreference -> SearchWidgetSheet(pref, onDismiss)
        is SearchSectionOrderPreference -> SearchOrderSheet(pref, onDismiss)
        is ListPreference ->
            ChoiceSheet(
                title = pref.dialogTitle?.toString() ?: pref.title.toString(),
                options =
                    pref.entries.mapIndexed { i, label ->
                        pref.entryValues[i].toString() to label.toString()
                    },
                selected = pref.value,
                onDismiss = onDismiss,
            ) { value ->
                if (pref.callChangeListener(value)) pref.value = value
            }
        else -> {
            val context = LocalContext.current
            val message =
                when {
                    pref is NotificationDotsPreference ->
                        context.getString(
                            R.string.msg_missing_notification_access,
                            context.getString(R.string.derived_app_name),
                        )
                    pref.key == "pref_clear_home_screen" ->
                        stringResource(R.string.remove_all_views_from_home_screen_desc)
                    else -> pref.summary?.toString().orEmpty()
                }
            val colors = MaterialTheme.colorScheme
            AlertDialog(
                onDismissRequest = onDismiss,
                shape = RoundedCornerShape(18.dp),
                containerColor = colors.surfaceContainerLow,
                titleContentColor = colors.onSurface,
                textContentColor = colors.onSurfaceVariant,
                title = {
                    Text(
                        pref.title.toString(),
                        style =
                            MaterialTheme.typography.titleMedium.copy(
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 18.sp,
                            ),
                    )
                },
                text = { Text(message, style = MaterialTheme.typography.bodyMedium) },
                confirmButton = {
                    Button(
                        shape = RoundedCornerShape(10.dp),
                        colors =
                            ButtonDefaults.buttonColors(
                                containerColor = colors.primary,
                                contentColor = colors.onPrimary,
                            ),
                        onClick = {
                            when {
                                pref is NotificationDotsPreference ->
                                    context.startActivity(
                                        Intent(
                                                Settings
                                                    .ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS
                                            )
                                            .putExtra(
                                                Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                                                ComponentName(
                                                        context,
                                                        NotificationListener::class.java,
                                                    )
                                                    .flattenToString(),
                                            )
                                    )
                                pref.key == "pref_clear_home_screen" ->
                                    LauncherAppState.getInstance(context)
                                        .clearAllViewsFromHomeScreen()
                                else -> pref.performClick()
                            }
                            onDismiss()
                        },
                    ) {
                        Text(
                            stringResource(android.R.string.ok),
                            style =
                                MaterialTheme.typography.labelLarge.copy(
                                    fontWeight = FontWeight.SemiBold
                                ),
                        )
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = onDismiss,
                        colors =
                            ButtonDefaults.textButtonColors(
                                contentColor = colors.onSurfaceVariant
                            ),
                    ) {
                        Text(stringResource(android.R.string.cancel))
                    }
                },
            )
        }
    }
}

@Composable
private fun Sheet(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.(dismiss: () -> Unit) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val isDark = isSystemInDarkTheme()
    val blurEnabled = LocalHomeSettingsBlurEnabled.current
    val sheetContainer =
        if (blurEnabled) {
            if (isDark) Color(0xFF111318).copy(alpha = 0.78f)
            else Color(0xFFFFFFFF).copy(alpha = 0.82f)
        } else colors.surfaceContainerLow
    val sheetScrim =
        if (blurEnabled) {
            if (isDark) Color.Black.copy(alpha = 0.28f) else Color.Black.copy(alpha = 0.14f)
        } else {
            if (isDark) Color.Black.copy(alpha = 0.52f) else Color.Black.copy(alpha = 0.32f)
        }
    val topSheen =
        if (blurEnabled) {
            Brush.verticalGradient(
                listOf(
                    Color.White.copy(alpha = if (isDark) 0.06f else 0.30f),
                    Color.Transparent,
                )
            )
        } else null
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val contentMotionScheme = MaterialTheme.motionScheme
    val sheetMotionScheme =
        remember(contentMotionScheme) {
            object : MotionScheme by contentMotionScheme {
                override fun <T> defaultSpatialSpec(): FiniteAnimationSpec<T> =
                    tween(durationMillis = 220)
            }
        }
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    val dismiss: () -> Unit = {
        if (!closing) {
            closing = true
            scope.launch {
                state.hide()
                onDismiss()
            }
        }
    }
    val sheetShape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)
    MaterialTheme(motionScheme = sheetMotionScheme) {
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            modifier =
                Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
            sheetState = state,
            shape = sheetShape,
            containerColor = sheetContainer,
            contentColor = colors.onSurface,
            scrimColor = sheetScrim,
            tonalElevation = 0.dp,
            dragHandle = null,
        ) {
            ApplyHomeSheetBlur(isDark = isDark, blurEnabled = blurEnabled)
            CompositionLocalProvider(LocalOverscrollFactory provides null) {
                MaterialTheme(motionScheme = contentMotionScheme) {
                    Box(Modifier.fillMaxWidth()) {
                        if (topSheen != null) {
                            Box(Modifier.fillMaxWidth().height(48.dp).background(topSheen))
                        }
                        Box(
                            Modifier.fillMaxWidth()
                                .height(1.dp)
                                .background(
                                    if (blurEnabled && isDark) Color.White.copy(alpha = 0.12f)
                                    else colors.outlineVariant
                                )
                        )
                        Column(
                            Modifier.fillMaxWidth()
                                .padding(horizontal = 20.dp)
                                .padding(top = 10.dp, bottom = 24.dp)
                        ) {
                            Box(
                                Modifier.align(Alignment.CenterHorizontally)
                                    .padding(bottom = 16.dp)
                                    .width(40.dp)
                                    .height(4.dp)
                                    .clip(RoundedCornerShape(2.dp))
                                    .background(colors.onSurfaceVariant.copy(alpha = 0.35f))
                            )
                            Text(
                                title,
                                style =
                                    MaterialTheme.typography.titleMedium.copy(
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 18.sp,
                                    ),
                                color = colors.onSurface,
                                modifier = Modifier.padding(bottom = 14.dp),
                            )
                            content(dismiss)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChoiceSheet(
    title: String,
    options: List<Pair<String, String>>,
    selected: String?,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    Sheet(title, onDismiss) { dismiss ->
        val colors = MaterialTheme.colorScheme
        val blurEnabled = LocalHomeSettingsBlurEnabled.current
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f, fill = false).selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            itemsIndexed(options, key = { _, it -> it.first }) { index, (value, label) ->
                val checked = selected == value
                val first = index == 0
                val last = index == options.lastIndex
                val rowColor =
                    when {
                        checked -> colors.surfaceContainerHigh.copy(alpha = if (blurEnabled) 0.72f else 1f)
                        else -> colors.surfaceContainerLow.copy(alpha = if (blurEnabled) 0.45f else 1f)
                    }
                Surface(
                    modifier = Modifier.commandGroupSlice(first, last, 14.dp),
                    shape = commandGroupedShape(first, last, 14.dp),
                    color = rowColor,
                ) {
                    Row(
                        Modifier.fillMaxWidth()
                            .selectable(
                                checked,
                                role = Role.RadioButton,
                                onClick = {
                                    onSelect(value)
                                    dismiss()
                                },
                            )
                            .padding(horizontal = 14.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        RadioButton(checked, onClick = null, colors = settingsRadioColors())
                        Text(
                            label,
                            style =
                                if (checked) {
                                    MaterialTheme.typography.titleSmall.copy(
                                        fontWeight = FontWeight.SemiBold
                                    )
                                } else MaterialTheme.typography.bodyMedium,
                            color = colors.onSurface,
                        )
                    }
                }
            }
        }
        TextButton(
            onClick = dismiss,
            colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant),
            modifier = Modifier.align(Alignment.End).padding(top = 12.dp),
        ) {
            Text(stringResource(android.R.string.cancel))
        }
    }
}

private data class SearchWidgetChoice(
    val value: String,
    val label: String,
    val info: AppWidgetProviderInfo? = null,
)

@Composable
private fun SearchWidgetSheet(pref: SearchProviderPreference, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val options by
        produceState<List<SearchWidgetChoice>?>(null, context) {
            value =
                withContext(Dispatchers.IO) {
                    listOf(
                        SearchWidgetChoice(
                            "",
                            context.getString(R.string.dock_search_widget_default),
                        )
                    ) +
                        DockSearchWidgetHelper.getEligibleSearchWidgets(context).map {
                            SearchWidgetChoice(
                                it.provider.flattenToString(),
                                DockSearchWidgetHelper.getWidgetLabel(context, it),
                                it,
                            )
                        }
                }
        }
    val choices = options
    val selected = DockSearchWidgetHelper.getSelectedProviderFlattened(context)
    Sheet(stringResource(R.string.dock_search_widget_picker_title), onDismiss) { dismiss ->
        val colors = MaterialTheme.colorScheme
        val blurEnabled = LocalHomeSettingsBlurEnabled.current
        if (choices == null) {
            LoadingIndicator(Modifier.align(Alignment.CenterHorizontally).padding(32.dp))
        } else {
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f, fill = false).selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(choices, key = { _, it -> it.value }) { _, choice ->
                    val checked = selected == choice.value
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color =
                            if (checked) {
                                colors.surfaceContainerHigh.copy(
                                    alpha = if (blurEnabled) 0.78f else 1f
                                )
                            } else {
                                colors.surfaceContainerLow.copy(
                                    alpha = if (blurEnabled) 0.50f else 1f
                                )
                            },
                        border =
                            BorderStroke(
                                if (checked) 1.5.dp else 1.dp,
                                if (checked) colors.primary else colors.outlineVariant,
                            ),
                    ) {
                        Column(
                            Modifier.fillMaxWidth()
                                .selectable(
                                    checked,
                                    role = Role.RadioButton,
                                    onClick = {
                                        val provider = choice.info?.provider
                                        DockSearchWidgetHelper.setSelectedProvider(
                                            context,
                                            provider,
                                        )
                                        if (
                                            DockSearchWidgetHelper.supportsConfiguration(
                                                choice.info
                                            )
                                        ) {
                                            DockSearchWidgetHelper.setPendingConfiguration(
                                                context,
                                                true,
                                            )
                                        }
                                        pref.summary =
                                            DockSearchWidgetHelper.getSelectedWidgetLabel(context)
                                        dismiss()
                                    },
                                )
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            DockSearchWidgetPreview(choice.info)
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                RadioButton(checked, onClick = null, colors = settingsRadioColors())
                                Text(
                                    choice.label,
                                    Modifier.weight(1f),
                                    style =
                                        MaterialTheme.typography.titleSmall.copy(
                                            fontWeight = FontWeight.SemiBold
                                        ),
                                    color = colors.onSurface,
                                )
                            }
                        }
                    }
                }
            }
        }
        TextButton(
            onClick = dismiss,
            colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant),
            modifier = Modifier.align(Alignment.End).padding(top = 12.dp),
        ) {
            Text(stringResource(android.R.string.cancel))
        }
    }
}

@Composable
private fun ColorSheet(pref: ColorPreference, onDismiss: () -> Unit) {
    var color by rememberSaveable(pref.key) { mutableIntStateOf(pref.value) }
    var hex by rememberSaveable(pref.key) { mutableStateOf("%08X".format(pref.value)) }
    var hsb by rememberSaveable { mutableStateOf(false) }
    val initialHsv =
        remember(pref.key) {
            FloatArray(3).also { android.graphics.Color.colorToHSV(pref.value, it) }
        }
    var hue by rememberSaveable(pref.key) { mutableFloatStateOf(initialHsv[0]) }
    var saturation by rememberSaveable(pref.key) { mutableFloatStateOf(initialHsv[1]) }
    var brightness by rememberSaveable(pref.key) { mutableFloatStateOf(initialHsv[2]) }
    val valid = hex.matches(Regex("[0-9a-fA-F]{6}([0-9a-fA-F]{2})?"))
    fun syncHsv(value: Int) {
        val hsv = FloatArray(3).also { android.graphics.Color.colorToHSV(value, it) }
        hue = hsv[0]
        saturation = hsv[1]
        brightness = hsv[2]
    }
    fun update(value: Int, sync: Boolean = true) {
        color = value
        hex = "%08X".format(value)
        if (sync) syncHsv(value)
    }
    Sheet(pref.title.toString(), onDismiss) { dismiss ->
        val colors = MaterialTheme.colorScheme
        Column(
            Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.fillMaxWidth()
                    .height(72.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(color))
                    .border(1.dp, colors.outlineVariant, RoundedCornerShape(14.dp))
            )
            OutlinedTextField(
                value = hex,
                onValueChange = {
                    hex = it.removePrefix("#").take(8)
                    if (hex.matches(Regex("[0-9a-fA-F]{6}([0-9a-fA-F]{2})?"))) {
                        color = android.graphics.Color.parseColor("#$hex")
                        syncHsv(color)
                    }
                },
                label = { Text(stringResource(R.string.color_picker_hex)) },
                prefix = { Text("#", fontFamily = FontFamily.Monospace) },
                textStyle =
                    MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                isError = !valid,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors =
                    OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = colors.surfaceContainerLow,
                        unfocusedContainerColor = colors.surfaceContainerLow,
                        focusedTextColor = colors.onSurface,
                        unfocusedTextColor = colors.onSurface,
                        cursorColor = colors.primary,
                        focusedBorderColor = colors.outline,
                        unfocusedBorderColor = colors.outlineVariant,
                    ),
            )
            Surface(
                modifier = Modifier.fillMaxWidth().selectableGroup(),
                shape = RoundedCornerShape(10.dp),
                color = colors.surfaceContainerHigh,
                border = BorderStroke(1.dp, colors.outlineVariant),
            ) {
                Row(Modifier.fillMaxWidth().padding(3.dp)) {
                    listOf(R.string.color_picker_rgb, R.string.color_picker_hsb).forEachIndexed {
                        index,
                        label ->
                        val selected = hsb == (index == 1)
                        Box(
                            Modifier.weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (selected) colors.primary else Color.Transparent)
                                .selectable(
                                    selected = selected,
                                    role = Role.RadioButton,
                                    onClick = { hsb = index == 1 },
                                )
                                .padding(vertical = 9.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                stringResource(label),
                                style =
                                    MaterialTheme.typography.labelLarge.copy(
                                        fontWeight = FontWeight.SemiBold
                                    ),
                                color = if (selected) colors.onPrimary else colors.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            if (hsb) {
                val hsv = floatArrayOf(hue, saturation, brightness)
                listOf(
                        R.string.color_picker_hue,
                        R.string.color_picker_saturation,
                        R.string.color_picker_brightness,
                    )
                    .forEachIndexed { index, label ->
                        ColorChannel(
                            stringResource(label),
                            hsv[index] * if (index == 0) 1f else 100f,
                            if (index == 0) 360f else 100f,
                        ) { value ->
                            hsv[index] = value / if (index == 0) 1f else 100f
                            hue = hsv[0]
                            saturation = hsv[1]
                            brightness = hsv[2]
                            update(
                                android.graphics.Color.HSVToColor(
                                    android.graphics.Color.alpha(color),
                                    hsv,
                                ),
                                false,
                            )
                        }
                    }
            } else {
                listOf(
                        R.string.color_picker_red,
                        R.string.color_picker_green,
                        R.string.color_picker_blue,
                    )
                    .forEachIndexed { index, label ->
                        val shift = (2 - index) * 8
                        ColorChannel(
                            stringResource(label),
                            ((color ushr shift) and 255).toFloat(),
                            255f,
                        ) { value ->
                            update(
                                (color and (255 shl shift).inv()) or (value.roundToInt() shl shift)
                            )
                        }
                    }
            }
            ColorChannel(
                stringResource(R.string.background_opacity_title),
                android.graphics.Color.alpha(color) / 255f * 100f,
                100f,
            ) {
                update((color and 0x00FFFFFF) or ((it / 100f * 255f).roundToInt() shl 24), false)
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
        ) {
            TextButton(
                onClick = dismiss,
                colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant),
            ) {
                Text(stringResource(android.R.string.cancel))
            }
            Button(
                shape = RoundedCornerShape(10.dp),
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = colors.primary,
                        contentColor = colors.onPrimary,
                    ),
                enabled = valid,
                onClick = {
                    pref.commitValue(color)
                    dismiss()
                },
            ) {
                Text(
                    stringResource(android.R.string.ok),
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                )
            }
        }
    }
}

@Composable
private fun ColorChannel(label: String, value: Float, max: Float, onChange: (Float) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            Text(
                value.roundToInt().toString(),
                style =
                    MaterialTheme.typography.labelMedium.copy(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        fontFeatureSettings = "tnum",
                    ),
                color = colors.onSurface,
            )
        }
        Slider(
            value = value.coerceIn(0f, max),
            onValueChange = onChange,
            valueRange = 0f..max,
            colors = settingsSliderColors(),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
        )
    }
}

@Composable
private fun SearchOrderSheet(pref: SearchSectionOrderPreference, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var order by rememberSaveable {
        mutableStateOf(ArrayList(UniversalSearchResults.sectionOrder(context)))
    }
    val state = rememberLazyListState()
    var dragged by remember { mutableStateOf<Int?>(null) }
    var dragTop by remember { mutableFloatStateOf(0f) }
    var dragDelta by remember { mutableFloatStateOf(0f) }
    val edge = with(LocalDensity.current) { 48.dp.toPx() }
    fun move(from: Int, to: Int) {
        if (from in order.indices && to in order.indices && from != to) {
            order = ArrayList(order).apply { add(to, removeAt(from)) }
        }
    }
    LaunchedEffect(dragged) {
        while (dragged != null) {
            withFrameNanos {}
            val item = state.layoutInfo.visibleItemsInfo.find { it.key == dragged }
            val center = dragTop + dragDelta + (item?.size ?: 0) / 2
            val scroll =
                when {
                    center < state.layoutInfo.viewportStartOffset + edge -> -edge / 5
                    center > state.layoutInfo.viewportEndOffset - edge -> edge / 5
                    else -> 0f
                }
            if (scroll != 0f) {
                state.scrollBy(scroll)
                val target =
                    state.layoutInfo.visibleItemsInfo.find {
                        center >= it.offset && center < it.offset + it.size
                    }
                if (target != null) move(order.indexOf(dragged), order.indexOf(target.key))
            }
        }
    }
    Sheet(pref.title.toString(), onDismiss) { dismiss ->
        val colors = MaterialTheme.colorScheme
        val blurEnabled = LocalHomeSettingsBlurEnabled.current
        LazyColumn(
            state = state,
            modifier = Modifier.weight(1f, fill = false),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            itemsIndexed(order, key = { _, it -> it }) { index, section ->
                val label = UniversalSearchResults.getSectionTitle(context, section).toString()
                val dragging = dragged == section
                val first = index == 0
                val last = index == order.lastIndex
                val spatial =
                    MaterialTheme.motionScheme.defaultSpatialSpec<
                        androidx.compose.ui.unit.IntOffset
                    >()
                val rowShape =
                    if (dragging) RoundedCornerShape(14.dp)
                    else commandGroupedShape(first, last, 14.dp)
                val rowModifier =
                    Modifier.fillMaxWidth()
                        .zIndex(if (dragging) 1f else 0f)
                        .animateItem(placementSpec = if (dragging) null else spatial)
                        .graphicsLayer {
                            if (dragging)
                                translationY =
                                    dragTop + dragDelta -
                                        (state.layoutInfo.visibleItemsInfo
                                            .find { it.key == section }
                                            ?.offset ?: 0)
                        }
                        .let {
                            if (dragging) it else it.commandGroupSlice(first, last, 14.dp)
                        }
                Surface(
                    rowModifier,
                    shape = rowShape,
                    border = if (dragging) BorderStroke(1.dp, colors.primary) else null,
                    color =
                        if (dragging) colors.surfaceContainerHigh
                        else colors.surfaceContainerLow.copy(alpha = if (blurEnabled) 0.50f else 1f),
                ) {
                    Row(
                        Modifier.padding(start = 14.dp, end = 4.dp).heightIn(min = 56.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            label,
                            Modifier.weight(1f),
                            style =
                                MaterialTheme.typography.titleSmall.copy(
                                    fontWeight = FontWeight.Medium
                                ),
                            color = colors.onSurface,
                        )
                        IconButton(
                            enabled = index > 0,
                            onClick = { move(index, index - 1) },
                        ) {
                            Icon(
                                Icons.Rounded.KeyboardArrowUp,
                                "$label: ${stringResource(R.string.search_section_order_drag)} ↑",
                                Modifier.size(18.dp),
                            )
                        }
                        IconButton(
                            enabled = index < order.lastIndex,
                            onClick = { move(index, index + 1) },
                        ) {
                            Icon(
                                Icons.Rounded.KeyboardArrowDown,
                                "$label: ${stringResource(R.string.search_section_order_drag)} ↓",
                                Modifier.size(18.dp),
                            )
                        }
                        Box(
                            Modifier.size(48.dp).pointerInput(section) {
                                detectDragGesturesAfterLongPress(
                                    onDragStart = {
                                        dragged = section
                                        dragTop =
                                            state.layoutInfo.visibleItemsInfo
                                                .find { it.key == section }
                                                ?.offset
                                                ?.toFloat() ?: 0f
                                        dragDelta = 0f
                                    },
                                    onDragEnd = { dragged = null },
                                    onDragCancel = { dragged = null },
                                    onDrag = { change, amount ->
                                        change.consume()
                                        dragDelta += amount.y
                                        val item =
                                            state.layoutInfo.visibleItemsInfo.find {
                                                it.key == section
                                            }
                                        val center = dragTop + dragDelta + (item?.size ?: 0) / 2
                                        val target =
                                            state.layoutInfo.visibleItemsInfo.find {
                                                center >= it.offset && center < it.offset + it.size
                                            }
                                        if (target != null)
                                            move(order.indexOf(section), order.indexOf(target.key))
                                    },
                                )
                            },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Rounded.DragHandle,
                                stringResource(R.string.search_section_order_drag),
                                Modifier.size(18.dp),
                                tint = commandSectionLabelColor(),
                            )
                        }
                    }
                }
            }
        }
        FlowRow(
            Modifier.fillMaxWidth().padding(top = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            TextButton(
                colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant),
                onClick = {
                    LauncherPrefs.get(context).put(LauncherPrefs.SEARCH_SECTION_ORDER, "")
                    dismiss()
                },
            ) {
                Text(stringResource(R.string.search_section_order_reset))
            }
            TextButton(
                onClick = dismiss,
                colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant),
            ) {
                Text(stringResource(android.R.string.cancel))
            }
            Button(
                shape = RoundedCornerShape(10.dp),
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = colors.primary,
                        contentColor = colors.onPrimary,
                    ),
                onClick = {
                    LauncherPrefs.get(context)
                        .put(LauncherPrefs.SEARCH_SECTION_ORDER, order.joinToString(","))
                    dismiss()
                },
            ) {
                Text(
                    stringResource(android.R.string.ok),
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                )
            }
        }
    }
}
