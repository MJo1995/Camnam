package com.camnam.app.ui.navigation

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.camnam.app.R
import com.camnam.app.ui.theme.CamNamCard
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamSpacing

/**
 * Clean themed host scaffold rendered for routes whose full feature UI is built in subsequent
 * Chat 9–10 tasks (`T-27`–`T-36`). Uses zero hardcoded strings and respects edge-to-edge insets.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CamNamRoutePlaceholder(
    @StringRes titleResId: Int,
    @StringRes subtitleResId: Int,
    modifier: Modifier = Modifier,
    showTopBar: Boolean = false,
    showBackButton: Boolean = false,
    onBack: () -> Unit = {},
) {
    val content: @Composable (Modifier) -> Unit = { bodyModifier ->
        BoxWithConstraints(modifier = bodyModifier.fillMaxSize()) {
            val horizontalPadding = if (maxWidth >= CamNamSpacing.AdaptiveRailBreakpoint) {
                CamNamSpacing.Xxl
            } else {
                CamNamSpacing.Lg
            }
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = horizontalPadding, vertical = CamNamSpacing.Xl),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
            ) {
                CamNamCard {
                    Icon(
                        imageVector = Icons.Rounded.Shield,
                        contentDescription = null,
                        tint = CamNamColors.Primary,
                        modifier = Modifier.size(32.dp),
                    )
                    Spacer(modifier = Modifier.height(CamNamSpacing.Md))
                    Text(
                        text = stringResource(id = titleResId),
                        style = MaterialTheme.typography.headlineMedium,
                        color = CamNamColors.OnSurface,
                    )
                    Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
                    Text(
                        text = stringResource(id = subtitleResId),
                        style = MaterialTheme.typography.bodyMedium,
                        color = CamNamColors.OnSurfaceVariant,
                    )
                }
            }
        }
    }

    if (showTopBar) {
        Scaffold(
            modifier = modifier.fillMaxSize(),
            containerColor = CamNamColors.SurfaceBase,
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = CamNamColors.SurfaceContainerHigh,
                        titleContentColor = CamNamColors.OnSurface,
                        navigationIconContentColor = CamNamColors.OnSurface,
                    ),
                    title = {
                        Text(
                            text = stringResource(id = titleResId),
                            style = MaterialTheme.typography.titleLarge,
                        )
                    },
                    navigationIcon = {
                        if (showBackButton) {
                            IconButton(
                                onClick = onBack,
                                modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                    contentDescription = stringResource(id = R.string.action_back),
                                )
                            }
                        }
                    },
                )
            },
        ) { innerPadding ->
            content(Modifier.padding(innerPadding))
        }
    } else {
        content(modifier)
    }
}
