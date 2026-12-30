package com.camnam.app.ui.simulation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ElectricBolt
import androidx.compose.material.icons.rounded.Emergency
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.camnam.app.R
import com.camnam.app.data.SimulationLogEntry
import com.camnam.app.ui.theme.CamNamCard
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamShapes
import com.camnam.app.ui.theme.CamNamSpacing
import com.camnam.app.ui.theme.CamNamTextStyles
import com.camnam.app.ui.theme.LtrIsolated
import com.camnam.app.ui.theme.bidiLtrIsolate
import com.camnam.app.ui.theme.tabularNumbers

/**
 * `S11` — Safe Simulation Mode & Event Log (`docs/UI_UX_SPEC.md §3 S11, §5.2`).
 *
 * - Master toggle card synchronizes encrypted DataStore and `SafetyCoordinator` fail-closed.
 * - 2-column flavor-filtered trigger grid (`direct`: 7 triggers; `play`: 2 shared triggers).
 * - Muted (`0.45f` alpha) trigger cards when OFF, prompting to enable Safe Simulation Mode.
 * - `ModalBottomSheet` picker for all 8 simulated SMS commands (`direct` only).
 * - Live `SimulationLogStore` feed with LTR `tabularNumbers()` timestamps and `MonoCode` lines.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SafeSimulationScreen(
    viewModel: SafeSimulationViewModel,
    applyTopInset: Boolean,
    onBack: () -> Unit,
    onOpenReadinessShield: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current

    LaunchedEffect(viewModel, context) {
        viewModel.feedback.collect { event ->
            val (message, actionLabel, onAction) = when (event) {
                SimulationFeedback.EnableSimulationFirst -> Triple(
                    context.getString(R.string.simulation_enable_first_snackbar),
                    null,
                    null,
                )

                SimulationFeedback.Power4xDisabledInSettings -> Triple(
                    context.getString(R.string.simulation_power4x_disabled_snackbar),
                    context.getString(R.string.nav_settings),
                    onOpenSettings,
                )

                SimulationFeedback.DeviceAdminRequired -> Triple(
                    context.getString(R.string.simulation_device_admin_required_snackbar),
                    context.getString(R.string.screen_title_readiness),
                    onOpenReadinessShield,
                )

                is SimulationFeedback.SosCooldownActive -> Triple(
                    context.getString(
                        R.string.simulation_sos_cooldown_snackbar,
                        bidiLtrIsolate("${event.remainingSeconds}s"),
                    ),
                    null,
                    null,
                )

                SimulationFeedback.BlockedByHigherPriorityMode -> Triple(
                    context.getString(R.string.simulation_blocked_higher_priority_snackbar),
                    null,
                    null,
                )

                SimulationFeedback.RequiresIdleState -> Triple(
                    context.getString(R.string.simulation_requires_idle_snackbar),
                    null,
                    null,
                )

                is SimulationFeedback.TriggerDispatched -> Triple(
                    context.getString(
                        R.string.simulation_trigger_dispatched_snackbar,
                        context.getString(triggerTitleRes(event.triggerId)),
                    ),
                    null,
                    null,
                )

                is SimulationFeedback.SmsCommandDispatched -> Triple(
                    context.getString(
                        R.string.simulation_sms_dispatched_snackbar,
                        bidiLtrIsolate(event.command.token),
                    ),
                    null,
                    null,
                )

                SimulationFeedback.LogCleared -> Triple(
                    context.getString(R.string.simulation_log_cleared_snackbar),
                    null,
                    null,
                )

                SimulationFeedback.UnavailableInFlavor -> Triple(
                    context.getString(R.string.simulation_unavailable_in_flavor_snackbar),
                    null,
                    null,
                )

                SimulationFeedback.PersistenceFailed -> Triple(
                    context.getString(R.string.simulation_persistence_failed_snackbar),
                    null,
                    null,
                )
            }

            snackbarHostState.currentSnackbarData?.dismiss()
            val result = snackbarHostState.showSnackbar(
                message = message,
                actionLabel = actionLabel,
                duration = if (actionLabel != null) SnackbarDuration.Long else SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) {
                onAction?.invoke()
            }
        }
    }

    val topBarInsets = if (applyTopInset) {
        WindowInsets.statusBars.union(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
    } else {
        WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
    }
    val bottomInsets = WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = CamNamColors.SurfaceBase,
        contentWindowInsets = bottomInsets,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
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
                        text = stringResource(R.string.screen_title_simulation),
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
            )
        },
    ) { innerPadding ->
        val triggerRows = remember(uiState.triggers) { uiState.triggers.chunked(2) }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(
                horizontal = CamNamSpacing.Lg,
                vertical = CamNamSpacing.Lg,
            ),
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
        ) {
            item(key = "master_toggle_card") {
                SimulationMasterToggleCard(
                    enabled = uiState.isSimulationActive,
                    isToggleBusy = uiState.isToggleBusy,
                    isDirectFlavor = uiState.isDirectFlavor,
                    onToggle = viewModel::setSafeSimulationEnabled,
                )
            }

            item(key = "triggers_header") {
                Text(
                    text = stringResource(R.string.simulation_triggers_section_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = CamNamColors.OnSurface,
                    modifier = Modifier.padding(top = CamNamSpacing.Sm),
                )
            }

            items(
                items = triggerRows,
                key = { row -> row.joinToString("_") { it.name } },
            ) { rowTriggers ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
                ) {
                    rowTriggers.forEach { triggerId ->
                        SimulationTriggerCard(
                            triggerId = triggerId,
                            simulationActive = uiState.isSimulationActive,
                            onClick = { viewModel.onTriggerClicked(triggerId) },
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        )
                    }
                    if (rowTriggers.size == 1) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }

            item(key = "log_header") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = CamNamSpacing.Sm),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.simulation_log_section_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = CamNamColors.OnSurface,
                    )
                    TextButton(
                        onClick = viewModel::clearLog,
                        enabled = uiState.logEntries.isNotEmpty(),
                        modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    ) {
                        Text(
                            text = stringResource(R.string.simulation_clear_log),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }

            if (uiState.logEntries.isEmpty()) {
                item(key = "log_empty_state") {
                    SimulationEmptyLogCard()
                }
            } else {
                items(
                    items = uiState.logEntries,
                    key = { entry -> entry.id },
                ) { entry ->
                    SimulationLogEntryCard(entry = entry)
                }
            }
        }
    }

    if (uiState.showSmsPickerSheet && uiState.isDirectFlavor) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = viewModel::dismissSmsPickerSheet,
            sheetState = sheetState,
            containerColor = CamNamColors.SurfaceContainerHigh,
            contentColor = CamNamColors.OnSurface,
            shape = CamNamShapes.BottomSheet,
        ) {
            SimulatedSmsPickerSheetContent(
                onSelectCommand = viewModel::onSmsCommandSelected,
            )
        }
    }
}

@Composable
private fun SimulationMasterToggleCard(
    enabled: Boolean,
    isToggleBusy: Boolean,
    isDirectFlavor: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    val containerColor = if (enabled) {
        CamNamColors.SimulationContainer
    } else {
        CamNamColors.SurfaceContainer
    }
    val contentColor = if (enabled) {
        CamNamColors.OnSimulationContainer
    } else {
        CamNamColors.OnSurface
    }
    val borderColor = if (enabled) {
        CamNamColors.SimulationAmber
    } else {
        CamNamColors.OutlineVariant
    }

    CamNamCard(
        containerColor = containerColor,
        contentColor = contentColor,
        borderColor = borderColor,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = CamNamSpacing.MinTouchTarget),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
        ) {
            Icon(
                imageVector = Icons.Rounded.Science,
                contentDescription = null,
                tint = if (enabled) CamNamColors.SimulationAmber else CamNamColors.Primary,
                modifier = Modifier.size(28.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
            ) {
                Text(
                    text = stringResource(R.string.simulation_master_toggle_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = contentColor,
                )
                Text(
                    text = stringResource(
                        if (enabled) R.string.status_active else R.string.status_standby,
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (enabled) {
                        CamNamColors.SimulationAmber
                    } else {
                        CamNamColors.OnSurfaceVariant
                    },
                )
            }
            Switch(
                checked = enabled,
                onCheckedChange = onToggle,
                enabled = !isToggleBusy,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = CamNamColors.OnSimulationAmber,
                    checkedTrackColor = CamNamColors.SimulationAmber,
                ),
            )
        }

        Spacer(modifier = Modifier.size(CamNamSpacing.Md))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = null,
                tint = if (enabled) CamNamColors.SimulationAmber else CamNamColors.StatusReady,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(18.dp),
            )
            Text(
                text = stringResource(
                    if (isDirectFlavor) {
                        R.string.simulation_suppression_guarantee_direct
                    } else {
                        R.string.simulation_suppression_guarantee_play
                    },
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) {
                    CamNamColors.OnSimulationContainer
                } else {
                    CamNamColors.OnSurfaceVariant
                },
            )
        }
    }
}

@Composable
private fun SimulationTriggerCard(
    triggerId: SimulationTriggerId,
    simulationActive: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cardAlpha = if (simulationActive) 1f else 0.45f
    Surface(
        modifier = modifier
            .alpha(cardAlpha)
            .heightIn(min = 104.dp)
            .clip(CamNamShapes.Card)
            .clickable(role = Role.Button, onClick = onClick),
        shape = CamNamShapes.Card,
        color = CamNamColors.SurfaceContainer,
        contentColor = CamNamColors.OnSurface,
        border = BorderStroke(
            width = CamNamSpacing.CardBorderWidth,
            color = if (simulationActive) CamNamColors.Outline else CamNamColors.OutlineVariant,
        ),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(CamNamSpacing.Md),
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            Icon(
                imageVector = triggerIcon(triggerId),
                contentDescription = null,
                tint = if (simulationActive) {
                    CamNamColors.SimulationAmber
                } else {
                    CamNamColors.OnSurfaceVariant
                },
                modifier = Modifier.size(24.dp),
            )
            Text(
                text = stringResource(triggerTitleRes(triggerId)),
                style = MaterialTheme.typography.titleMedium,
                color = CamNamColors.OnSurface,
            )
            Text(
                text = stringResource(triggerSubtitleRes(triggerId)),
                style = MaterialTheme.typography.bodyMedium,
                color = CamNamColors.OnSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SimulationEmptyLogCard() {
    CamNamCard(
        containerColor = CamNamColors.SurfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = CamNamSpacing.Lg),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            Icon(
                imageVector = Icons.Rounded.History,
                contentDescription = null,
                tint = CamNamColors.OnSurfaceVariant,
                modifier = Modifier.size(36.dp),
            )
            Text(
                text = stringResource(R.string.simulation_log_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = CamNamColors.OnSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun SimulationLogEntryCard(entry: SimulationLogEntry) {
    val formattedTime = remember(entry.timestampEpochMs) {
        SafeSimulationPolicy.formatTimestampLtr(entry.timestampEpochMs)
    }

    CamNamCard(
        containerColor = CamNamColors.SurfaceContainerLow,
        contentPadding = PaddingValues(CamNamSpacing.Md),
    ) {
        LtrIsolated {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
            ) {
                Text(
                    text = formattedTime,
                    style = MaterialTheme.typography.labelSmall.tabularNumbers(),
                    color = CamNamColors.SimulationAmber,
                )
                Text(
                    text = entry.formattedLine,
                    style = CamNamTextStyles.MonoCode,
                    color = CamNamColors.OnSurface,
                )
            }
        }
    }
}

@Composable
private fun SimulatedSmsPickerSheetContent(
    onSelectCommand: (SimulatedSmsCommand) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = CamNamSpacing.Lg)
            .padding(bottom = CamNamSpacing.Xxl),
        verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
    ) {
        Text(
            text = stringResource(R.string.simulation_sms_sheet_title),
            style = MaterialTheme.typography.titleLarge,
            color = CamNamColors.OnSurface,
        )
        Text(
            text = stringResource(
                R.string.simulation_sms_sheet_subtitle,
                bidiLtrIsolate(SafeSimulationPolicy.SYNTHETIC_SIMULATION_NUMBER),
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = CamNamColors.OnSurfaceVariant,
        )
        Spacer(modifier = Modifier.size(CamNamSpacing.Xs))

        SimulatedSmsCommand.entries.forEach { command ->
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = CamNamSpacing.MinTouchTarget)
                    .clip(CamNamShapes.Card)
                    .clickable(role = Role.Button) { onSelectCommand(command) },
                shape = CamNamShapes.Card,
                color = CamNamColors.SurfaceContainer,
                border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.OutlineVariant),
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            horizontal = CamNamSpacing.Lg,
                            vertical = CamNamSpacing.Md,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
                ) {
                    LtrIsolated {
                        Text(
                            text = command.token,
                            style = CamNamTextStyles.MonoCode,
                            color = CamNamColors.SimulationAmber,
                        )
                    }
                    Text(
                        text = stringResource(smsCommandDescriptionRes(command)),
                        style = MaterialTheme.typography.bodyMedium,
                        color = CamNamColors.OnSurface,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

private fun triggerIcon(triggerId: SimulationTriggerId): ImageVector = when (triggerId) {
    SimulationTriggerId.POWER_4X -> Icons.Rounded.PowerSettingsNew
    SimulationTriggerId.SOS_COUNTDOWN_ACTIVE -> Icons.Rounded.Emergency
    SimulationTriggerId.SIMULATED_SMS_COMMAND -> Icons.Rounded.Sms
    SimulationTriggerId.SAFETY_TIMER_EXPIRY -> Icons.Rounded.Timer
    SimulationTriggerId.INTRUDER_ALERT_3X -> Icons.Rounded.Security
    SimulationTriggerId.LOW_BATTERY_ALERT -> Icons.Rounded.BatteryAlert
    SimulationTriggerId.CHARGER_UNPLUG_ALARM -> Icons.Rounded.ElectricBolt
}

private fun triggerTitleRes(triggerId: SimulationTriggerId): Int = when (triggerId) {
    SimulationTriggerId.POWER_4X -> R.string.simulation_trigger_power4x_title
    SimulationTriggerId.SOS_COUNTDOWN_ACTIVE -> R.string.simulation_trigger_sos_title
    SimulationTriggerId.SIMULATED_SMS_COMMAND -> R.string.simulation_trigger_sms_title
    SimulationTriggerId.SAFETY_TIMER_EXPIRY -> R.string.simulation_trigger_timer_title
    SimulationTriggerId.INTRUDER_ALERT_3X -> R.string.simulation_trigger_intruder_title
    SimulationTriggerId.LOW_BATTERY_ALERT -> R.string.simulation_trigger_low_battery_title
    SimulationTriggerId.CHARGER_UNPLUG_ALARM -> R.string.simulation_trigger_charger_title
}

private fun triggerSubtitleRes(triggerId: SimulationTriggerId): Int = when (triggerId) {
    SimulationTriggerId.POWER_4X -> R.string.simulation_trigger_power4x_desc
    SimulationTriggerId.SOS_COUNTDOWN_ACTIVE -> R.string.simulation_trigger_sos_desc
    SimulationTriggerId.SIMULATED_SMS_COMMAND -> R.string.simulation_trigger_sms_desc
    SimulationTriggerId.SAFETY_TIMER_EXPIRY -> R.string.simulation_trigger_timer_desc
    SimulationTriggerId.INTRUDER_ALERT_3X -> R.string.simulation_trigger_intruder_desc
    SimulationTriggerId.LOW_BATTERY_ALERT -> R.string.simulation_trigger_low_battery_desc
    SimulationTriggerId.CHARGER_UNPLUG_ALARM -> R.string.simulation_trigger_charger_desc
}

private fun smsCommandDescriptionRes(command: SimulatedSmsCommand): Int = when (command) {
    SimulatedSmsCommand.LOCATE -> R.string.simulation_sms_cmd_locate
    SimulatedSmsCommand.TRACK -> R.string.simulation_sms_cmd_track
    SimulatedSmsCommand.ALARM -> R.string.simulation_sms_cmd_alarm
    SimulatedSmsCommand.LOCK -> R.string.simulation_sms_cmd_lock
    SimulatedSmsCommand.CALL -> R.string.simulation_sms_cmd_call
    SimulatedSmsCommand.WIPE -> R.string.simulation_sms_cmd_wipe
    SimulatedSmsCommand.STATUS -> R.string.simulation_sms_cmd_status
    SimulatedSmsCommand.STOP -> R.string.simulation_sms_cmd_stop
}
