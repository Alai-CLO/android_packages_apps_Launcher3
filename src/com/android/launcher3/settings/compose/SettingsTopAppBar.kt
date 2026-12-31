/*
 * Copyright (C) 2026 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */
@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package com.android.launcher3.settings.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun SettingsTopAppBar(
    title: String,
    onBack: () -> Unit,
    scrollBehavior: TopAppBarScrollBehavior,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.background) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            TopAppBar(
                modifier = Modifier.widthIn(max = 840.dp).fillMaxWidth(),
                title = {
                    Text(
                        title,
                        modifier = Modifier.padding(start = 6.dp).semantics { heading() },
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    Surface(
                        onClick = onBack,
                        shape = RoundedCornerShape(11.dp),
                        color = colors.surfaceContainerLow,
                        contentColor = colors.onSurface,
                        border = BorderStroke(1.dp, colors.outlineVariant),
                        modifier = Modifier.padding(start = 12.dp, end = 4.dp).size(40.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.AutoMirrored.Rounded.ArrowBack,
                                stringResource(
                                    androidx.appcompat.R.string.abc_action_bar_up_description
                                ),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                },
                actions = actions,
                colors =
                    TopAppBarDefaults.topAppBarColors(
                        containerColor = colors.background,
                        scrolledContainerColor = colors.background,
                        titleContentColor = colors.onSurface,
                        actionIconContentColor = colors.onSurface,
                        navigationIconContentColor = colors.onSurface,
                    ),
                scrollBehavior = scrollBehavior,
            )
        }
    }
}
