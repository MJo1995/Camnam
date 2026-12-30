package com.camnam.app.ui.antitheft

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Contacts
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.camnam.app.R
import com.camnam.app.ui.theme.CamNamCard
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamShapes
import com.camnam.app.ui.theme.CamNamSpacing
import com.camnam.app.ui.theme.LtrIsolated
import com.camnam.app.ui.theme.tabularNumbers
import kotlin.math.roundToInt

/**
 * `S09` — Battery & Safe-Charging Alerts (`docs/UI_UX_SPEC.md §3 S09`, `src/direct` ONLY).
 *
 * - Detail route reached from `S08` (Anti-Theft Control Center).
 * - Consumes `statusBars` top inset iff `applyTopInset == true` (when `MainShell` has no active
 *   top banner above the `NavHost`), preventing double top insets on Android 15–16 edge-to-edge.
 * - Zero `http://`/`https://` URLs in any SMS alert description (strict Zero-URL SMS rule).
 * - Re-checks `SEND_SMS` permission on `ON_RESUME` so returning from `S10` Readiness Shield
 *   immediately clears the warning banner.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun BatteryAlertsScreen(
    viewModel: BatteryAlertsViewModel,
    applyTopInset: Boolean,
    onBack: () -> Unit,
    onOpenReadinessShield: () -> Unit,
    onOpenSosContacts: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshPermissions()
    }

    val scaffoldInsets = WindowInsets.navigationBars
        .union(WindowInsets.displayCutout)
        .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)

    val topBarInsets = if (applyTopInset) {
        WindowInsets.statusBars
            .union(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
    } else {
        WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = CamNamColors.SurfaceBase,
        contentWindowInsets = scaffoldInsets,
        topBar = {
            TopAppBar(
                windowInsets = topBarInsets,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = CamNamColors.SurfaceContainerHigh,
                    titleContentColor = CamNamColors.OnSurface,
                    navigationIconContentColor = CamNamColors.OnSurface,
                ),
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                },
                title = {
                    Text(
                        text = stringResource(R.string.screen_title_battery_alerts),
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
            )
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
                    .padding(horizontal = horizontalPadding, vertical = CamNamSpacing.Lg),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Lg),
            ) {
                // Validation Banner 1: Missing SEND_SMS permission
                if (!uiState.hasSendSmsPermission) {
                    BatteryValidationBanner(
                        icon = Icons.Rounded.Warning,
                        title = stringResource(R.string.battery_alerts_missing_sms_title),
                        body = stringResource(R.string.battery_alerts_missing_sms_body),
                        ctaLabel = stringResource(R.string.battery_alerts_fix_readiness_cta),
                        containerColor = CamNamColors.StatusErrorContainer,
                        contentColor = CamNamColors.OnStatusErrorContainer,
                        borderColor = CamNamColors.StatusError,
                        buttonContainerColor = CamNamColors.StatusError,
                        buttonContentColor = CamNamColors.OnSos,
                        onCtaClick = onOpenReadinessShield,
                    )
                }

                // Validation Banner 2: 0 Emergency Contacts (guarded by contactsLoaded)
                if (uiState.showZeroContactsWarning) {
                    BatteryValidationBanner(
                        icon = Icons.Rounded.Contacts,
                        title = stringResource(R.string.battery_alerts_zero_contacts_title),
                        body = stringResource(R.string.battery_alerts_zero_contacts_body),
                        ctaLabel = stringResource(R.string.battery_alerts_add_contacts_cta),
                        containerColor = CamNamColors.StatusWarningContainer,
                        contentColor = CamNamColors.OnStatusWarningContainer,
                        borderColor = CamNamColors.StatusWarning,
                        buttonContainerColor = CamNamColors.StatusWarning,
                        buttonContentColor = CamNamColors.SurfaceBase,
                        onCtaClick = onOpenSosContacts,
                    )
                }

                // Card 1: Low-Battery Distress
                LowBatteryDistressCard(
                    enabled = uiState.lowBatteryAlertEnabled,
                    thresholdPct = uiState.thresholdPct,
                    latchSent = uiState.lowBatteryAlertSentLatch,
                    emergencyContactsCount = uiState.emergencyContactsCount,
                    onToggle = viewModel::onToggleLowBatteryAlert,
                    onThresholdPreview = viewModel::onThresholdPreview,
                    onThresholdCommit = { viewModel.onThresholdCommitted() },
                )

                // Card 2: Safe-Charging Reassurance
                SafeChargingReassuranceCard(
                    checked = uiState.safeChargingReassuranceEnabled,
                    switchEnabled = uiState.safeChargingSwitchEnabled,
                    onToggle = viewModel::onToggleSafeChargingReassurance,
                )

                // Card 3: Mandatory 3% Recording Protection (non-toggleable)
                Mandatory3PctProtectionCard()
            }
        }
    }
}

@Composable
private fun BatteryValidationBanner(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    body: String,
    ctaLabel: String,
    containerColor: Color,
    contentColor: Color,
    borderColor: Color,
    buttonContainerColor: Color,
    buttonContentColor: Color,
    onCtaClick: () -> Unit,
) {
    CamNamCard(
        containerColor = containerColor,
        contentColor = contentColor,
        borderColor = borderColor,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = contentColor,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = contentColor,
            )
            FilledTonalButton(
                onClick = onCtaClick,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = CamNamSpacing.MinTouchTarget),
                shape = CamNamShapes.HeroButton,
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = buttonContainerColor,
                    contentColor = buttonContentColor,
                ),
            ) {
                Text(
                    text = ctaLabel,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LowBatteryDistressCard(
    enabled: Boolean,
    thresholdPct: Int,
    latchSent: Boolean,
    emergencyContactsCount: Int,
    onToggle: (Boolean) -> Unit,
    onThresholdPreview: (Int) -> Unit,
    onThresholdCommit: () -> Unit,
) {
    CamNamCard {
        Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
            ) {
                Icon(
                    imageVector = Icons.Rounded.BatteryAlert,
                    contentDescription = null,
                    tint = if (enabled) CamNamColors.StatusWarning else CamNamColors.OnSurfaceVariant,
                    modifier = Modifier.size(24.dp),
                )
                Text(
                    text = stringResource(R.string.battery_alerts_distress_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = CamNamColors.OnSurface,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = enabled,
                    onCheckedChange = onToggle,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = CamNamColors.OnPrimary,
                        checkedTrackColor = CamNamColors.Primary,
                        uncheckedThumbColor = CamNamColors.OnSurfaceVariant,
                        uncheckedTrackColor = CamNamColors.SurfaceContainerHighest,
                    ),
                )
            }

            // Live Latch Status Pill
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
            ) {
                val pillContainer = if (latchSent) {
                    CamNamColors.StatusWarningContainer
                } else {
                    CamNamColors.SurfaceContainerHighest
                }
                val pillContent = if (latchSent) {
                    CamNamColors.OnStatusWarningContainer
                } else {
                    CamNamColors.OnSurfaceVariant
                }
                val pillBorder = if (latchSent) {
                    CamNamColors.StatusWarning
                } else {
                    CamNamColors.OutlineVariant
                }
                Surface(
                    shape = CamNamShapes.Pill,
                    color = pillContainer,
                    contentColor = pillContent,
                    border = BorderStroke(CamNamSpacing.CardBorderWidth, pillBorder),
                ) {
                    Text(
                        text = stringResource(
                            if (latchSent) {
                                R.string.battery_alerts_latch_sent
                            } else {
                                R.string.battery_alerts_latch_standby
                            },
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(
                            horizontal = CamNamSpacing.Md,
                            vertical = CamNamSpacing.Xs,
                        ),
                    )
                }
            }

            // Threshold Slider Row (5% - 15%, discrete 1% steps)
            Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.battery_alerts_threshold_label),
                        style = MaterialTheme.typography.labelLarge,
                        color = if (enabled) CamNamColors.OnSurface else CamNamColors.OnSurfaceVariant,
                    )
                    Surface(
                        shape = CamNamShapes.Pill,
                        color = if (enabled) {
                            CamNamColors.PrimaryContainer
                        } else {
                            CamNamColors.SurfaceContainerHighest
                        },
                        contentColor = if (enabled) {
                            CamNamColors.OnPrimaryContainer
                        } else {
                            CamNamColors.OnSurfaceVariant
                        },
                    ) {
                        LtrIsolated {
                            Text(
                                text = stringResource(R.string.battery_alerts_threshold_pct, thresholdPct),
                                style = MaterialTheme.typography.labelLarge.tabularNumbers(),
                                modifier = Modifier.padding(
                                    horizontal = CamNamSpacing.Md,
                                    vertical = CamNamSpacing.Xs,
                                ),
                            )
                        }
                    }
                }

                Slider(
                    value = thresholdPct.toFloat(),
                    onValueChange = { raw -> onThresholdPreview(raw.roundToInt()) },
                    onValueChangeFinished = onThresholdCommit,
                    valueRange = BatteryAlertsPolicy.MIN_THRESHOLD_PCT.toFloat()..
                        BatteryAlertsPolicy.MAX_THRESHOLD_PCT.toFloat(),
                    steps = BatteryAlertsPolicy.SLIDER_INTERIOR_STEPS,
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth(),
                    colors = SliderDefaults.colors(
                        thumbColor = CamNamColors.Primary,
                        activeTrackColor = CamNamColors.Primary,
                        inactiveTrackColor = CamNamColors.SurfaceContainerHighest,
                    ),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    LtrIsolated {
                        Text(
                            text = stringResource(
                                R.string.battery_alerts_threshold_pct,
                                BatteryAlertsPolicy.MIN_THRESHOLD_PCT,
                            ),
                            style = MaterialTheme.typography.labelSmall.tabularNumbers(),
                            color = CamNamColors.OnSurfaceVariant,
                        )
                    }
                    LtrIsolated {
                        Text(
                            text = stringResource(
                                R.string.battery_alerts_threshold_pct,
                                BatteryAlertsPolicy.MAX_THRESHOLD_PCT,
                            ),
                            style = MaterialTheme.typography.labelSmall.tabularNumbers(),
                            color = CamNamColors.OnSurfaceVariant,
                        )
                    }
                }
            }

            Text(
                text = pluralStringResource(
                    id = R.plurals.battery_alerts_distress_footer,
                    count = emergencyContactsCount,
                    emergencyContactsCount,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = CamNamColors.OnSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SafeChargingReassuranceCard(
    checked: Boolean,
    switchEnabled: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    CamNamCard {
        Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
            ) {
                Icon(
                    imageVector = Icons.Rounded.BatteryChargingFull,
                    contentDescription = null,
                    tint = if (switchEnabled && checked) {
                        CamNamColors.StatusReady
                    } else {
                        CamNamColors.OnSurfaceVariant
                    },
                    modifier = Modifier.size(24.dp),
                )
                Text(
                    text = stringResource(R.string.battery_alerts_safe_charging_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = if (switchEnabled) CamNamColors.OnSurface else CamNamColors.OnSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = checked,
                    onCheckedChange = onToggle,
                    enabled = switchEnabled,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = CamNamColors.OnPrimary,
                        checkedTrackColor = CamNamColors.Primary,
                        uncheckedThumbColor = CamNamColors.OnSurfaceVariant,
                        uncheckedTrackColor = CamNamColors.SurfaceContainerHighest,
                    ),
                )
            }
            Text(
                text = stringResource(
                    if (switchEnabled) {
                        R.string.battery_alerts_safe_charging_body
                    } else {
                        R.string.battery_alerts_safe_charging_disabled_hint
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = CamNamColors.OnSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Mandatory3PctProtectionCard() {
    CamNamCard(
        containerColor = CamNamColors.SurfaceContainerLow,
        contentColor = CamNamColors.OnSurface,
        borderColor = CamNamColors.OutlineVariant,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    tint = CamNamColors.StatusReady,
                    modifier = Modifier.size(24.dp),
                )
                Text(
                    text = stringResource(R.string.battery_alerts_emergency_3pct_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = CamNamColors.OnSurface,
                    modifier = Modifier.weight(1f),
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
            ) {
                Surface(
                    shape = CamNamShapes.Pill,
                    color = CamNamColors.StatusReadyContainer,
                    contentColor = CamNamColors.OnStatusReadyContainer,
                    border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.StatusReady),
                ) {
                    Text(
                        text = stringResource(R.string.battery_alerts_emergency_3pct_badge),
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(
                            horizontal = CamNamSpacing.Md,
                            vertical = CamNamSpacing.Xs,
                        ),
                    )
                }
            }
            Text(
                text = stringResource(R.string.battery_alerts_emergency_3pct_body),
                style = MaterialTheme.typography.bodyMedium,
                color = CamNamColors.OnSurfaceVariant,
            )
        }
    }
}
