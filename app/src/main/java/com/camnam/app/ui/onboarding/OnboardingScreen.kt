package com.camnam.app.ui.onboarding

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.camnam.app.R
import com.camnam.app.compat.LocaleCompat
import com.camnam.app.ui.theme.CamNamCard
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamShapes
import com.camnam.app.ui.theme.CamNamSpacing

/**
 * `S01` — Onboarding & Privacy Pledge (`docs/UI_UX_SPEC.md §3 S01`).
 *
 * Establishes CamNam's 100% offline privacy contract with a live EN/AR toggle,
 * 3 pledge cards, OS privacy-dot transparency note, and sticky primary CTA.
 * Requests strictly ZERO runtime permissions.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnboardingScreen(
    onSelectLanguage: (String) -> Unit,
    onStartSetup: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val activeLanguage = remember(configuration) {
        LocaleCompat.getCurrentLanguageTag(context)
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = CamNamColors.SurfaceBase,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = CamNamColors.SurfaceBase,
                    titleContentColor = CamNamColors.OnSurface,
                ),
                title = {},
                actions = {
                    LanguageSegmentedToggle(
                        activeLanguageTag = activeLanguage,
                        onSelectLanguage = onSelectLanguage,
                        modifier = Modifier.padding(end = CamNamSpacing.Sm),
                    )
                },
            )
        },
        bottomBar = {
            Surface(
                color = CamNamColors.SurfaceBase,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    HorizontalDivider(
                        color = CamNamColors.OutlineVariant,
                        thickness = CamNamSpacing.CardBorderWidth,
                    )
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxWidth()
                            .windowInsetsPadding(
                                WindowInsets.navigationBars
                                    .union(WindowInsets.displayCutout)
                                    .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
                            ),
                    ) {
                        val horizontalPadding = if (maxWidth >= CamNamSpacing.AdaptiveRailBreakpoint) {
                            CamNamSpacing.Xxl
                        } else {
                            CamNamSpacing.Lg
                        }
                        Button(
                            onClick = onStartSetup,
                            shape = CamNamShapes.HeroButton,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = CamNamColors.Primary,
                                contentColor = CamNamColors.OnPrimary,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    horizontal = horizontalPadding,
                                    vertical = CamNamSpacing.Lg,
                                )
                                .heightIn(min = CamNamSpacing.StickyCtaMinHeight),
                        ) {
                            Text(
                                text = stringResource(R.string.onboarding_start_setup),
                                style = MaterialTheme.typography.labelLarge,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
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
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xl),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.VerifiedUser,
                        contentDescription = null,
                        tint = CamNamColors.Primary,
                        modifier = Modifier.size(64.dp),
                    )
                    Text(
                        text = stringResource(R.string.onboarding_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = CamNamColors.OnSurface,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = stringResource(R.string.onboarding_subtitle),
                        style = MaterialTheme.typography.bodyLarge,
                        color = CamNamColors.OnSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
                ) {
                    PledgeCard(
                        icon = Icons.Rounded.CloudOff,
                        title = stringResource(R.string.onboarding_pledge_offline_title),
                        body = stringResource(R.string.onboarding_pledge_offline_body),
                    )
                    PledgeCard(
                        icon = Icons.Rounded.Lock,
                        title = stringResource(R.string.onboarding_pledge_vault_title),
                        body = stringResource(R.string.onboarding_pledge_vault_body),
                    )
                    PledgeCard(
                        icon = Icons.Rounded.Shield,
                        title = stringResource(R.string.onboarding_pledge_banking_title),
                        body = stringResource(R.string.onboarding_pledge_banking_body),
                    )
                }

                CamNamCard(
                    containerColor = CamNamColors.SurfaceContainerLow,
                    borderColor = CamNamColors.OutlineVariant,
                ) {
                    Row(
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Info,
                            contentDescription = null,
                            tint = CamNamColors.OnSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = stringResource(R.string.onboarding_os_privacy_note),
                            style = MaterialTheme.typography.bodyMedium,
                            color = CamNamColors.OnSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PledgeCard(
    icon: ImageVector,
    title: String,
    body: String,
) {
    CamNamCard {
        Row(
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
        ) {
            Surface(
                color = CamNamColors.PrimaryContainer,
                contentColor = CamNamColors.OnPrimaryContainer,
                shape = CamNamShapes.MaterialShapes.small,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(CamNamSpacing.Sm)
                        .size(24.dp),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = CamNamColors.OnSurface,
                )
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = CamNamColors.OnSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun LanguageSegmentedToggle(
    activeLanguageTag: String,
    onSelectLanguage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val toggleDesc = stringResource(R.string.lang_toggle_content_desc)
    val isArabic = activeLanguageTag == LocaleCompat.LANG_AR

    Surface(
        modifier = modifier
            .selectableGroup()
            .semantics { contentDescription = toggleDesc },
        shape = CamNamShapes.Pill,
        color = CamNamColors.SurfaceContainer,
        border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.OutlineVariant),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LanguageOptionPill(
                label = stringResource(R.string.lang_toggle_en),
                selected = !isArabic,
                onClick = { onSelectLanguage(LocaleCompat.LANG_EN) },
            )
            LanguageOptionPill(
                label = stringResource(R.string.lang_toggle_ar),
                selected = isArabic,
                onClick = { onSelectLanguage(LocaleCompat.LANG_AR) },
            )
        }
    }
}

@Composable
private fun LanguageOptionPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val containerColor: Color = if (selected) CamNamColors.PrimaryContainer else Color.Transparent
    val contentColor: Color = if (selected) CamNamColors.OnPrimaryContainer else CamNamColors.OnSurfaceVariant
    Surface(
        shape = CamNamShapes.Pill,
        color = containerColor,
        contentColor = contentColor,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = Modifier
            .widthIn(min = CamNamSpacing.MinTouchTarget)
            .heightIn(min = CamNamSpacing.MinTouchTarget)
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = CamNamSpacing.Md, vertical = CamNamSpacing.Sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
