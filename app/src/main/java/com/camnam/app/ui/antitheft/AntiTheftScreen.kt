package com.camnam.app.ui.antitheft

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.Campaign
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Power
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.camnam.app.R
import com.camnam.app.compat.CompatLayer
import com.camnam.app.ui.theme.CamNamCard
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamShapes
import com.camnam.app.ui.theme.CamNamSpacing
import com.camnam.app.ui.theme.CamNamTextStyles
import com.camnam.app.ui.theme.LtrIsolated
import com.camnam.app.ui.theme.tabularNumbers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch

/**
 * `S08` — Anti-Theft Control Center (`docs/UI_UX_SPEC.md §3 S08`, Tab 4 inside `MainShell`).
 *
 * Flavor & battery invariants:
 * - Uses `contentWindowInsets = WindowInsets(0, 0, 0, 0)` (Tab 4 inside `MainShell`).
 * - Completely omits Section 1 (Remote SMS) and Section 2 (Autonomous Defenses + S09 row) in `play`.
 * - Observes `ACTION_POWER_CONNECTED` / `ACTION_POWER_DISCONNECTED` ONLY while `S08` is foregrounded
 *   (`repeatOnLifecycle(STARTED)`), reconciled via one-shot sticky battery read on `ON_RESUME`.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AntiTheftScreen(
    viewModel: AntiTheftViewModel,
    onOpenBatteryAlerts: () -> Unit,
    onOpenReadinessShield: () -> Unit,
    onOpenSafeSimulation: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val lifecycleOwner = LocalLifecycleOwner.current
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()

    val adminExplanation = stringResource(R.string.antitheft_device_admin_explanation)
    val adminLaunchFailedMsg = stringResource(R.string.antitheft_admin_launch_failed)
    val smsKeywordSavedMsg = stringResource(R.string.antitheft_sms_keyword_saved_snackbar)
    val adminDeactivatedMsg = stringResource(R.string.antitheft_admin_deactivated_snackbar)
    val adminDeactivateFailedMsg = stringResource(R.string.antitheft_admin_deactivate_failed_snackbar)
    val simsNoneDetectedMsg = stringResource(R.string.antitheft_sim_none_detected)
    val clipboardFailedMsg = stringResource(R.string.antitheft_clipboard_failed)
    val adbCopiedMsg = stringResource(R.string.antitheft_adb_copied_snackbar)

    // Reconcile one-shot sticky battery state + live Device Admin / Remote GPS status on resume.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshEnvironment()
    }

    // Observe power connect/disconnect ONLY while S08 is actively foregrounded (zero idle drain).
    LaunchedEffect(lifecycleOwner, appContext) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val powerReceiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    when (intent?.action) {
                        Intent.ACTION_POWER_CONNECTED -> viewModel.onPowerConnectionChanged(true)
                        Intent.ACTION_POWER_DISCONNECTED -> viewModel.onPowerConnectionChanged(false)
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            }
            val registered = runCatching {
                CompatLayer.registerDynamicReceiver(
                    context = appContext,
                    receiver = powerReceiver,
                    filter = filter,
                    exported = true,
                )
                true
            }.getOrDefault(false)
            try {
                awaitCancellation()
            } finally {
                if (registered) {
                    runCatching { appContext.unregisterReceiver(powerReceiver) }
                }
            }
        }
    }

    // Handle one-shot ViewModel events (snackbars & safe Device Admin intent launch).
    LaunchedEffect(viewModel, context) {
        viewModel.events.collect { event ->
            when (event) {
                AntiTheftUiEvent.SmsKeywordSaved -> {
                    snackbarHostState.showSnackbar(smsKeywordSavedMsg)
                }
                AntiTheftUiEvent.LaunchDeviceAdminActivation -> {
                    val intent = viewModel.createActivateAdminIntent(adminExplanation)
                    val launched = if (intent != null) {
                        launchExternalIntentSafely(context, intent)
                    } else {
                        false
                    }
                    if (!launched) {
                        snackbarHostState.showSnackbar(adminLaunchFailedMsg)
                    }
                }
                AntiTheftUiEvent.DeviceAdminDeactivated -> {
                    snackbarHostState.showSnackbar(adminDeactivatedMsg)
                }
                AntiTheftUiEvent.DeviceAdminDeactivateFailed -> {
                    snackbarHostState.showSnackbar(adminDeactivateFailedMsg)
                }
                is AntiTheftUiEvent.SimsTrusted -> {
                    val msg = context.resources.getQuantityString(
                        R.plurals.antitheft_sims_trusted_snackbar,
                        event.count,
                        event.count,
                    )
                    snackbarHostState.showSnackbar(msg)
                }
                AntiTheftUiEvent.SimsNoneDetected -> {
                    snackbarHostState.showSnackbar(simsNoneDetectedMsg)
                }
            }
        }
    }

    val copyToClipboard: (label: String, text: String, successMessage: String) -> Unit =
        remember(context, coroutineScope, snackbarHostState, clipboardFailedMsg) {
            { label, text, successMessage ->
                val copied = runCatching {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                        ?: return@runCatching false
                    cm.setPrimaryClip(ClipData.newPlainText(label, text))
                    true
                }.getOrDefault(false)
                coroutineScope.launch {
                    snackbarHostState.showSnackbar(
                        if (copied) successMessage else clipboardFailedMsg,
                    )
                }
            }
        }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = CamNamColors.SurfaceBase,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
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

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    horizontal = horizontalPadding,
                    vertical = CamNamSpacing.Lg,
                ),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
            ) {
                // =====================================================================
                // Section 1 — Remote SMS Control (direct ONLY; completely omitted in play)
                // =====================================================================
                if (uiState.supportsSms) {
                    item(key = "section_sms_header") {
                        SectionHeader(title = stringResource(R.string.antitheft_section_sms))
                    }
                    item(key = "sms_keyword_card") {
                        SmsKeywordCard(
                            keywordInput = uiState.smsKeywordInput,
                            keywordVisible = uiState.smsKeywordVisible,
                            keywordError = uiState.smsKeywordError,
                            isSmsCommandsActive = uiState.isSmsCommandsActive,
                            hasUnsavedChanges = uiState.hasUnsavedKeywordChanges,
                            onKeywordChange = viewModel::onSmsKeywordChanged,
                            onToggleVisibility = viewModel::toggleSmsKeywordVisibility,
                            onSave = viewModel::saveSmsKeyword,
                        )
                    }
                    item(key = "sms_commands_card") {
                        SmsCommandReferenceCard(
                            onCopyExample = { syntax ->
                                val msg = context.getString(
                                    R.string.antitheft_sms_example_copied,
                                    syntax,
                                )
                                copyToClipboard("CamNam SMS Command", syntax, msg)
                            },
                        )
                    }
                    item(key = "multisim_affinity_strip") {
                        MultiSimAffinityInfoStrip()
                    }
                }

                // =====================================================================
                // Section 2 — Autonomous Defenses (direct ONLY; completely omitted in play)
                // =====================================================================
                if (uiState.showAutonomousDefensesSection) {
                    item(key = "section_autonomous_header") {
                        SectionHeader(
                            title = stringResource(R.string.antitheft_section_autonomous),
                            topPadding = if (uiState.supportsSms) CamNamSpacing.Sm else 0.dp,
                        )
                    }
                    if (uiState.supportsDeviceAdmin) {
                        item(key = "intruder_alert_card") {
                            IntruderAlertCard(
                                enabled = uiState.intruderAlertEnabled,
                                isDeviceAdminActive = uiState.isDeviceAdminActive,
                                onToggle = viewModel::onToggleIntruderAlert,
                            )
                        }
                    }
                    if (uiState.supportsSimMonitor) {
                        item(key = "sim_change_card") {
                            SimChangeDetectionCard(
                                enabled = uiState.simChangeAlertEnabled,
                                trustedSims = uiState.trustedSims,
                                isTrustingSims = uiState.isTrustingSims,
                                onToggle = viewModel::onToggleSimChangeAlert,
                                onTrustCurrentSims = viewModel::trustCurrentSims,
                            )
                        }
                    }
                    if (uiState.supportsDeviceAdmin) {
                        item(key = "uninstall_hardening_card") {
                            UninstallHardeningCard(
                                isDeviceAdminActive = uiState.isDeviceAdminActive,
                                onToggle = viewModel::onToggleUninstallHardening,
                            )
                        }
                    }
                    if (uiState.supportsShizuku) {
                        item(key = "shizuku_remote_gps_card") {
                            RemoteGpsAdbCard(
                                isGranted = uiState.isRemoteGpsAvailable,
                                onCopyAdbCommand = {
                                    copyToClipboard(
                                        "CamNam ADB Grant",
                                        AntiTheftPolicy.ADB_GRANT_WRITE_SECURE_SETTINGS_CMD,
                                        adbCopiedMsg,
                                    )
                                },
                            )
                        }
                    }
                    if (uiState.supportsBatteryAlerts) {
                        item(key = "battery_alerts_row") {
                            BatteryAlertsEntryRow(
                                lowBatteryAlertEnabled = uiState.lowBatteryAlertEnabled,
                                thresholdPct = uiState.lowBatteryThresholdPct,
                                safeChargingEnabled = uiState.safeChargingReassuranceEnabled,
                                onClick = onOpenBatteryAlerts,
                            )
                        }
                    }
                }

                // =====================================================================
                // Section 3 — Standalone Protections (direct & play — Shared Core)
                // =====================================================================
                item(key = "section_standalone_header") {
                    SectionHeader(
                        title = stringResource(R.string.antitheft_section_standalone),
                        topPadding = if (uiState.supportsSms || uiState.showAutonomousDefensesSection) {
                            CamNamSpacing.Sm
                        } else {
                            0.dp
                        },
                    )
                }
                item(key = "charger_alarm_card") {
                    ChargerUnplugAlarmCard(
                        isPluggedIn = uiState.isPluggedIn,
                        isArmed = uiState.isChargerAlarmArmed,
                        blockReason = uiState.chargerAlarmBlockReason,
                        canInteract = uiState.canInteractWithChargerAlarm,
                        onToggle = viewModel::onToggleChargerAlarm,
                    )
                }
                item(key = "manual_siren_card") {
                    ManualSirenCard(
                        isActive = uiState.isManualSirenActive,
                        withTorch = uiState.manualSirenWithTorch,
                        canToggle = uiState.canToggleManualSiren,
                        onToggleTorch = viewModel::onToggleManualSirenTorch,
                        onToggleSiren = viewModel::onToggleManualSiren,
                    )
                }

                // =====================================================================
                // Section 4 — Diagnostics & Testing (direct & play — Shared Core)
                // =====================================================================
                item(key = "section_diagnostics_header") {
                    SectionHeader(
                        title = stringResource(R.string.antitheft_section_diagnostics),
                        topPadding = CamNamSpacing.Sm,
                    )
                }
                item(key = "diag_readiness_card") {
                    NavigationEntryCard(
                        icon = Icons.Rounded.Shield,
                        iconTint = CamNamColors.Primary,
                        title = stringResource(R.string.antitheft_diag_readiness_title),
                        subtitle = stringResource(R.string.antitheft_diag_readiness_subtitle),
                        onClick = onOpenReadinessShield,
                    )
                }
                item(key = "diag_simulation_card") {
                    NavigationEntryCard(
                        icon = Icons.Rounded.Science,
                        iconTint = CamNamColors.SimulationAmber,
                        title = stringResource(R.string.antitheft_diag_simulation_title),
                        subtitle = stringResource(R.string.antitheft_diag_simulation_subtitle),
                        onClick = onOpenSafeSimulation,
                    )
                }
                item(key = "bottom_spacer") {
                    Spacer(modifier = Modifier.height(CamNamSpacing.Md))
                }
            }
        }
    }

    if (uiState.showDisableAdminDialog) {
        AlertDialog(
            onDismissRequest = viewModel::dismissDisableDeviceAdminDialog,
            containerColor = CamNamColors.SurfaceContainerHigh,
            shape = CamNamShapes.Dialog,
            title = {
                Text(
                    text = stringResource(R.string.antitheft_disable_admin_dialog_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = CamNamColors.OnSurface,
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.antitheft_disable_admin_dialog_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = CamNamColors.OnSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = viewModel::confirmDisableDeviceAdmin,
                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                ) {
                    Text(
                        text = stringResource(R.string.antitheft_disable_admin_confirm),
                        color = CamNamColors.StatusError,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = viewModel::dismissDisableDeviceAdminDialog,
                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                ) {
                    Text(
                        text = stringResource(R.string.antitheft_disable_admin_cancel),
                        color = CamNamColors.OnSurface,
                    )
                }
            },
        )
    }
}

@Composable
private fun SectionHeader(
    title: String,
    topPadding: androidx.compose.ui.unit.Dp = 0.dp,
) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = CamNamColors.Primary,
        modifier = Modifier.padding(top = topPadding, bottom = CamNamSpacing.Xs),
    )
}

@Composable
private fun StatusPill(
    label: String,
    containerColor: Color,
    contentColor: Color,
    borderColor: Color,
) {
    Surface(
        shape = CamNamShapes.Pill,
        color = containerColor,
        contentColor = contentColor,
        border = BorderStroke(CamNamSpacing.CardBorderWidth, borderColor),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(
                horizontal = CamNamSpacing.Md,
                vertical = CamNamSpacing.Xs,
            ),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SmsKeywordCard(
    keywordInput: String,
    keywordVisible: Boolean,
    keywordError: SmsKeywordValidationError?,
    isSmsCommandsActive: Boolean,
    hasUnsavedChanges: Boolean,
    onKeywordChange: (String) -> Unit,
    onToggleVisibility: () -> Unit,
    onSave: () -> Unit,
) {
    val errorText = when (keywordError) {
        SmsKeywordValidationError.EMPTY -> stringResource(R.string.antitheft_sms_keyword_err_empty)
        SmsKeywordValidationError.CONTAINS_WHITESPACE ->
            stringResource(R.string.antitheft_sms_keyword_err_whitespace)
        SmsKeywordValidationError.TOO_SHORT -> stringResource(R.string.antitheft_sms_keyword_err_short)
        SmsKeywordValidationError.TOO_LONG -> stringResource(R.string.antitheft_sms_keyword_err_long)
        SmsKeywordValidationError.NON_ALPHANUMERIC ->
            stringResource(R.string.antitheft_sms_keyword_err_chars)
        null -> null
    }

    CamNamCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            Icon(
                imageVector = Icons.Rounded.Key,
                contentDescription = null,
                tint = CamNamColors.Primary,
                modifier = Modifier.size(22.dp),
            )
            Text(
                text = stringResource(R.string.antitheft_sms_keyword_title),
                style = MaterialTheme.typography.titleMedium,
                color = CamNamColors.OnSurface,
                modifier = Modifier.weight(1f),
            )
        }

        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
        ) {
            if (isSmsCommandsActive) {
                StatusPill(
                    label = stringResource(R.string.antitheft_sms_status_active),
                    containerColor = CamNamColors.StatusReadyContainer,
                    contentColor = CamNamColors.OnStatusReadyContainer,
                    borderColor = CamNamColors.StatusReady,
                )
            } else {
                StatusPill(
                    label = stringResource(R.string.antitheft_sms_status_inactive),
                    containerColor = CamNamColors.StatusWarningContainer,
                    contentColor = CamNamColors.OnStatusWarningContainer,
                    borderColor = CamNamColors.StatusWarning,
                )
            }
        }

        Spacer(modifier = Modifier.height(CamNamSpacing.Md))

        LtrIsolated {
            OutlinedTextField(
                value = keywordInput,
                onValueChange = onKeywordChange,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                isError = errorText != null,
                textStyle = CamNamTextStyles.MonoCode.copy(color = CamNamColors.OnSurface),
                label = {
                    Text(
                        text = stringResource(R.string.antitheft_sms_keyword_label),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                },
                supportingText = {
                    Text(
                        text = errorText ?: stringResource(R.string.antitheft_sms_keyword_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (errorText != null) {
                            CamNamColors.StatusError
                        } else {
                            CamNamColors.OnSurfaceVariant
                        },
                    )
                },
                visualTransformation = if (keywordVisible) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Ascii,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { onSave() }),
                trailingIcon = {
                    IconButton(
                        onClick = onToggleVisibility,
                        modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                    ) {
                        Icon(
                            imageVector = if (keywordVisible) {
                                Icons.Rounded.VisibilityOff
                            } else {
                                Icons.Rounded.Visibility
                            },
                            contentDescription = stringResource(
                                if (keywordVisible) {
                                    R.string.antitheft_sms_keyword_hide
                                } else {
                                    R.string.antitheft_sms_keyword_show
                                },
                            ),
                            tint = CamNamColors.OnSurfaceVariant,
                        )
                    }
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = CamNamColors.Primary,
                    unfocusedBorderColor = CamNamColors.Outline,
                    errorBorderColor = CamNamColors.StatusError,
                    focusedLabelColor = CamNamColors.Primary,
                    unfocusedLabelColor = CamNamColors.OnSurfaceVariant,
                    cursorColor = CamNamColors.Primary,
                ),
            )
        }

        Spacer(modifier = Modifier.height(CamNamSpacing.Md))

        Button(
            onClick = onSave,
            enabled = keywordInput.isNotEmpty() && (hasUnsavedChanges || !isSmsCommandsActive),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = CamNamSpacing.PrimaryCtaMinHeight),
            shape = CamNamShapes.HeroButton,
            colors = ButtonDefaults.buttonColors(
                containerColor = CamNamColors.Primary,
                contentColor = CamNamColors.OnPrimary,
                disabledContainerColor = CamNamColors.SurfaceContainerHighest,
                disabledContentColor = CamNamColors.OnSurfaceDisabled,
            ),
        ) {
            Text(
                text = stringResource(R.string.antitheft_sms_keyword_save),
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

@Composable
private fun SmsCommandReferenceCard(
    onCopyExample: (String) -> Unit,
) {
    CamNamCard {
        Text(
            text = stringResource(R.string.antitheft_sms_commands_title),
            style = MaterialTheme.typography.titleMedium,
            color = CamNamColors.OnSurface,
        )
        Spacer(modifier = Modifier.height(CamNamSpacing.Xs))
        Text(
            text = stringResource(R.string.antitheft_sms_commands_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = CamNamColors.OnSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(CamNamSpacing.Md))

        AntiTheftPolicy.SMS_COMMAND_REFERENCES.forEachIndexed { index, cmd ->
            if (index > 0) {
                HorizontalDivider(
                    color = CamNamColors.OutlineVariant,
                    modifier = Modifier.padding(vertical = CamNamSpacing.Sm),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    LtrIsolated {
                        Surface(
                            shape = CamNamShapes.MaterialShapes.small,
                            color = CamNamColors.SurfaceContainerLow,
                            border = BorderStroke(
                                CamNamSpacing.CardBorderWidth,
                                CamNamColors.OutlineVariant,
                            ),
                            tonalElevation = 0.dp,
                            shadowElevation = 0.dp,
                        ) {
                            Text(
                                text = cmd.syntax,
                                style = CamNamTextStyles.MonoCode,
                                color = CamNamColors.Primary,
                                modifier = Modifier.padding(
                                    horizontal = CamNamSpacing.Sm,
                                    vertical = CamNamSpacing.Xs,
                                ),
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(CamNamSpacing.Xs))
                    Text(
                        text = stringResource(commandDescriptionRes(cmd.id)),
                        style = MaterialTheme.typography.bodyMedium,
                        color = CamNamColors.OnSurfaceVariant,
                    )
                }
                IconButton(
                    onClick = { onCopyExample(cmd.syntax) },
                    modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = stringResource(R.string.antitheft_sms_copy_example),
                        tint = CamNamColors.OnSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun commandDescriptionRes(id: SmsCommandId): Int = when (id) {
    SmsCommandId.LOCATE -> R.string.antitheft_cmd_locate_desc
    SmsCommandId.TRACK -> R.string.antitheft_cmd_track_desc
    SmsCommandId.ALARM -> R.string.antitheft_cmd_alarm_desc
    SmsCommandId.LOCK -> R.string.antitheft_cmd_lock_desc
    SmsCommandId.CALL -> R.string.antitheft_cmd_call_desc
    SmsCommandId.WIPE -> R.string.antitheft_cmd_wipe_desc
    SmsCommandId.STATUS -> R.string.antitheft_cmd_status_desc
    SmsCommandId.STOP -> R.string.antitheft_cmd_stop_desc
}

@Composable
private fun MultiSimAffinityInfoStrip() {
    CamNamCard(
        containerColor = CamNamColors.SurfaceContainerLow,
        contentPadding = PaddingValues(CamNamSpacing.Md),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            Icon(
                imageVector = Icons.Rounded.Info,
                contentDescription = null,
                tint = CamNamColors.Primary,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = stringResource(R.string.antitheft_multisim_note),
                style = MaterialTheme.typography.bodyMedium,
                color = CamNamColors.OnSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IntruderAlertCard(
    enabled: Boolean,
    isDeviceAdminActive: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    CamNamCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
        ) {
            Icon(
                imageVector = Icons.Rounded.Security,
                contentDescription = null,
                tint = CamNamColors.Primary,
                modifier = Modifier.size(22.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.antitheft_intruder_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = CamNamColors.OnSurface,
                )
            }
            Switch(
                checked = enabled,
                onCheckedChange = onToggle,
                colors = camNamSwitchColors(),
            )
        }
        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
        ) {
            if (isDeviceAdminActive) {
                StatusPill(
                    label = stringResource(R.string.antitheft_admin_badge_active),
                    containerColor = CamNamColors.StatusReadyContainer,
                    contentColor = CamNamColors.OnStatusReadyContainer,
                    borderColor = CamNamColors.StatusReady,
                )
            } else {
                StatusPill(
                    label = stringResource(R.string.antitheft_admin_badge_inactive),
                    containerColor = CamNamColors.StatusWarningContainer,
                    contentColor = CamNamColors.OnStatusWarningContainer,
                    borderColor = CamNamColors.StatusWarning,
                )
            }
        }
        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
        Text(
            text = stringResource(R.string.antitheft_intruder_caption),
            style = MaterialTheme.typography.bodyMedium,
            color = CamNamColors.OnSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SimChangeDetectionCard(
    enabled: Boolean,
    trustedSims: List<TrustedSimDisplay>,
    isTrustingSims: Boolean,
    onToggle: (Boolean) -> Unit,
    onTrustCurrentSims: () -> Unit,
) {
    CamNamCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
        ) {
            Icon(
                imageVector = Icons.Rounded.SimCard,
                contentDescription = null,
                tint = CamNamColors.Primary,
                modifier = Modifier.size(22.dp),
            )
            Text(
                text = stringResource(R.string.antitheft_sim_title),
                style = MaterialTheme.typography.titleMedium,
                color = CamNamColors.OnSurface,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = enabled,
                onCheckedChange = onToggle,
                colors = camNamSwitchColors(),
            )
        }
        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
        ) {
            if (enabled) {
                StatusPill(
                    label = stringResource(R.string.antitheft_sim_status_active),
                    containerColor = CamNamColors.StatusReadyContainer,
                    contentColor = CamNamColors.OnStatusReadyContainer,
                    borderColor = CamNamColors.StatusReady,
                )
            } else {
                StatusPill(
                    label = stringResource(R.string.antitheft_sim_status_inactive),
                    containerColor = CamNamColors.SurfaceContainerLow,
                    contentColor = CamNamColors.OnSurfaceVariant,
                    borderColor = CamNamColors.OutlineVariant,
                )
            }
        }
        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
        Text(
            text = stringResource(R.string.antitheft_sim_caption),
            style = MaterialTheme.typography.bodyMedium,
            color = CamNamColors.OnSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(CamNamSpacing.Md))

        if (trustedSims.isEmpty()) {
            Text(
                text = stringResource(R.string.antitheft_sim_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = CamNamColors.OnSurfaceVariant,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs)) {
                trustedSims.forEach { sim ->
                    Surface(
                        shape = CamNamShapes.MaterialShapes.small,
                        color = CamNamColors.SurfaceContainerLow,
                        border = BorderStroke(
                            CamNamSpacing.CardBorderWidth,
                            CamNamColors.OutlineVariant,
                        ),
                        tonalElevation = 0.dp,
                        shadowElevation = 0.dp,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    horizontal = CamNamSpacing.Md,
                                    vertical = CamNamSpacing.Sm,
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(R.string.antitheft_sim_slot_label, sim.slotNumber),
                                style = MaterialTheme.typography.labelLarge,
                                color = CamNamColors.OnSurface,
                            )
                            LtrIsolated {
                                Text(
                                    text = sim.mccMncCode(),
                                    style = CamNamTextStyles.MonoCode,
                                    color = CamNamColors.OnSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(CamNamSpacing.Md))
        FilledTonalButton(
            onClick = onTrustCurrentSims,
            enabled = !isTrustingSims,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = CamNamSpacing.MinTouchTarget),
            shape = CamNamShapes.HeroButton,
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = CamNamColors.PrimaryContainer,
                contentColor = CamNamColors.OnPrimaryContainer,
            ),
        ) {
            if (isTrustingSims) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = CamNamColors.OnPrimaryContainer,
                )
                Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
            }
            Text(
                text = stringResource(R.string.antitheft_sim_trust_button),
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

@Composable
private fun UninstallHardeningCard(
    isDeviceAdminActive: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    CamNamCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
        ) {
            Icon(
                imageVector = Icons.Rounded.AdminPanelSettings,
                contentDescription = null,
                tint = CamNamColors.Primary,
                modifier = Modifier.size(22.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.antitheft_uninstall_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = CamNamColors.OnSurface,
                )
                Spacer(modifier = Modifier.height(CamNamSpacing.Xs))
                Text(
                    text = stringResource(R.string.antitheft_uninstall_caption),
                    style = MaterialTheme.typography.bodyMedium,
                    color = CamNamColors.OnSurfaceVariant,
                )
            }
            Switch(
                checked = isDeviceAdminActive,
                onCheckedChange = onToggle,
                colors = camNamSwitchColors(),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RemoteGpsAdbCard(
    isGranted: Boolean,
    onCopyAdbCommand: () -> Unit,
) {
    CamNamCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            Icon(
                imageVector = Icons.Rounded.Terminal,
                contentDescription = null,
                tint = CamNamColors.Primary,
                modifier = Modifier.size(22.dp),
            )
            Text(
                text = stringResource(R.string.antitheft_shizuku_title),
                style = MaterialTheme.typography.titleMedium,
                color = CamNamColors.OnSurface,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
        ) {
            if (isGranted) {
                StatusPill(
                    label = stringResource(R.string.antitheft_shizuku_status_granted),
                    containerColor = CamNamColors.StatusReadyContainer,
                    contentColor = CamNamColors.OnStatusReadyContainer,
                    borderColor = CamNamColors.StatusReady,
                )
            } else {
                StatusPill(
                    label = stringResource(R.string.antitheft_shizuku_status_not_granted),
                    containerColor = CamNamColors.SurfaceContainerLow,
                    contentColor = CamNamColors.OnSurfaceVariant,
                    borderColor = CamNamColors.OutlineVariant,
                )
            }
        }
        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
        Text(
            text = stringResource(R.string.antitheft_shizuku_note),
            style = MaterialTheme.typography.bodyMedium,
            color = CamNamColors.OnSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(CamNamSpacing.Md))

        Surface(
            shape = CamNamShapes.MaterialShapes.small,
            color = CamNamColors.SurfaceContainerLow,
            border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.OutlineVariant),
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = CamNamSpacing.Md, end = CamNamSpacing.Xs, top = CamNamSpacing.Sm, bottom = CamNamSpacing.Sm),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            ) {
                LtrIsolated {
                    Text(
                        text = AntiTheftPolicy.ADB_GRANT_WRITE_SECURE_SETTINGS_CMD,
                        style = CamNamTextStyles.MonoCode,
                        color = CamNamColors.OnSurface,
                        modifier = Modifier.weight(1f),
                    )
                }
                IconButton(
                    onClick = onCopyAdbCommand,
                    modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = stringResource(R.string.antitheft_adb_copy_button),
                        tint = CamNamColors.Primary,
                    )
                }
            }
        }
    }
}

@Composable
private fun BatteryAlertsEntryRow(
    lowBatteryAlertEnabled: Boolean,
    thresholdPct: Int,
    safeChargingEnabled: Boolean,
    onClick: () -> Unit,
) {
    val summary = when {
        !lowBatteryAlertEnabled -> stringResource(R.string.antitheft_battery_summary_off)
        safeChargingEnabled ->
            stringResource(R.string.antitheft_battery_summary_on_safe_on, thresholdPct)
        else ->
            stringResource(R.string.antitheft_battery_summary_on_safe_off, thresholdPct)
    }

    NavigationEntryCard(
        icon = Icons.Rounded.BatteryAlert,
        iconTint = CamNamColors.SimulationAmber,
        title = stringResource(R.string.antitheft_battery_row_title),
        subtitle = summary,
        onClick = onClick,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChargerUnplugAlarmCard(
    isPluggedIn: Boolean,
    isArmed: Boolean,
    blockReason: ChargerAlarmBlockReason,
    canInteract: Boolean,
    onToggle: () -> Unit,
) {
    CamNamCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            Icon(
                imageVector = Icons.Rounded.Power,
                contentDescription = null,
                tint = if (isArmed) CamNamColors.StatusReady else CamNamColors.Primary,
                modifier = Modifier.size(22.dp),
            )
            Text(
                text = stringResource(R.string.antitheft_charger_title),
                style = MaterialTheme.typography.titleMedium,
                color = CamNamColors.OnSurface,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
        ) {
            if (isPluggedIn) {
                StatusPill(
                    label = stringResource(R.string.antitheft_charger_status_plugged),
                    containerColor = CamNamColors.StatusReadyContainer,
                    contentColor = CamNamColors.OnStatusReadyContainer,
                    borderColor = CamNamColors.StatusReady,
                )
            } else {
                StatusPill(
                    label = stringResource(R.string.antitheft_charger_status_unplugged),
                    containerColor = CamNamColors.SurfaceContainerLow,
                    contentColor = CamNamColors.OnSurfaceVariant,
                    borderColor = CamNamColors.OutlineVariant,
                )
            }
            if (isArmed) {
                StatusPill(
                    label = stringResource(R.string.antitheft_charger_status_armed),
                    containerColor = CamNamColors.PrimaryContainer,
                    contentColor = CamNamColors.OnPrimaryContainer,
                    borderColor = CamNamColors.Primary,
                )
            }
        }
        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
        Text(
            text = stringResource(R.string.antitheft_charger_caption),
            style = MaterialTheme.typography.bodyMedium,
            color = CamNamColors.OnSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(CamNamSpacing.Md))

        if (isArmed) {
            FilledTonalButton(
                onClick = onToggle,
                enabled = canInteract,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = CamNamSpacing.PrimaryCtaMinHeight),
                shape = CamNamShapes.HeroButton,
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = CamNamColors.StatusReadyContainer,
                    contentColor = CamNamColors.OnStatusReadyContainer,
                    disabledContainerColor = CamNamColors.SurfaceContainerHighest,
                    disabledContentColor = CamNamColors.OnSurfaceDisabled,
                ),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
                Text(
                    text = stringResource(R.string.antitheft_charger_disarm_button),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        } else {
            Button(
                onClick = onToggle,
                enabled = canInteract,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = CamNamSpacing.PrimaryCtaMinHeight),
                shape = CamNamShapes.HeroButton,
                colors = ButtonDefaults.buttonColors(
                    containerColor = CamNamColors.Primary,
                    contentColor = CamNamColors.OnPrimary,
                    disabledContainerColor = CamNamColors.SurfaceContainerHighest,
                    disabledContentColor = CamNamColors.OnSurfaceDisabled,
                ),
            ) {
                Text(
                    text = stringResource(R.string.antitheft_charger_arm_button),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }

        val helperRes = when (blockReason) {
            ChargerAlarmBlockReason.CONNECT_CHARGER_FIRST ->
                R.string.antitheft_charger_helper_unplugged
            ChargerAlarmBlockReason.HIGHER_PRIORITY_ACTIVE ->
                R.string.antitheft_unavailable_higher_priority
            ChargerAlarmBlockReason.CHARGER_ALARM_RINGING ->
                R.string.antitheft_charger_helper_ringing
            ChargerAlarmBlockReason.NONE -> null
        }
        if (helperRes != null) {
            Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
            Text(
                text = stringResource(helperRes),
                style = MaterialTheme.typography.bodyMedium,
                color = if (blockReason == ChargerAlarmBlockReason.CHARGER_ALARM_RINGING) {
                    CamNamColors.StatusError
                } else {
                    CamNamColors.StatusWarning
                },
            )
        }
    }
}

@Composable
private fun ManualSirenCard(
    isActive: Boolean,
    withTorch: Boolean,
    canToggle: Boolean,
    onToggleTorch: (Boolean) -> Unit,
    onToggleSiren: () -> Unit,
) {
    CamNamCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            Icon(
                imageVector = Icons.Rounded.Campaign,
                contentDescription = null,
                tint = if (isActive) CamNamColors.SosCrimsonBright else CamNamColors.Primary,
                modifier = Modifier.size(22.dp),
            )
            Text(
                text = stringResource(R.string.antitheft_siren_title),
                style = MaterialTheme.typography.titleMedium,
                color = CamNamColors.OnSurface,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(modifier = Modifier.height(CamNamSpacing.Md))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = CamNamSpacing.MinTouchTarget),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
        ) {
            Icon(
                imageVector = Icons.Rounded.FlashlightOn,
                contentDescription = null,
                tint = CamNamColors.OnSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = stringResource(R.string.antitheft_siren_torch_label),
                style = MaterialTheme.typography.bodyLarge,
                color = CamNamColors.OnSurface,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = withTorch,
                onCheckedChange = onToggleTorch,
                enabled = !isActive && canToggle,
                colors = camNamSwitchColors(),
            )
        }

        Spacer(modifier = Modifier.height(CamNamSpacing.Md))

        Button(
            onClick = onToggleSiren,
            enabled = canToggle,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = CamNamSpacing.PrimaryCtaMinHeight),
            shape = CamNamShapes.HeroButton,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isActive) CamNamColors.SosCrimson else CamNamColors.Primary,
                contentColor = if (isActive) CamNamColors.OnSos else CamNamColors.OnPrimary,
                disabledContainerColor = CamNamColors.SurfaceContainerHighest,
                disabledContentColor = CamNamColors.OnSurfaceDisabled,
            ),
        ) {
            Text(
                text = stringResource(
                    if (isActive) {
                        R.string.antitheft_siren_stop_button
                    } else {
                        R.string.antitheft_siren_start_button
                    },
                ),
                style = MaterialTheme.typography.labelLarge,
            )
        }

        if (!isActive && !canToggle) {
            Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
            Text(
                text = stringResource(R.string.antitheft_unavailable_higher_priority),
                style = MaterialTheme.typography.bodyMedium,
                color = CamNamColors.StatusWarning,
            )
        }
    }
}

@Composable
private fun NavigationEntryCard(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = CamNamSpacing.MinTouchTarget)
            .clip(CamNamShapes.Card)
            .clickable(role = Role.Button, onClick = onClick),
        shape = CamNamShapes.Card,
        color = CamNamColors.SurfaceContainer,
        contentColor = CamNamColors.OnSurface,
        border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.OutlineVariant),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(CamNamSpacing.Lg),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(24.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = CamNamColors.OnSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(CamNamSpacing.Xs))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                    color = CamNamColors.OnSurfaceVariant,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = CamNamColors.OnSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

@Composable
private fun camNamSwitchColors() = SwitchDefaults.colors(
    checkedThumbColor = CamNamColors.OnPrimary,
    checkedTrackColor = CamNamColors.Primary,
    uncheckedThumbColor = CamNamColors.OnSurfaceVariant,
    uncheckedTrackColor = CamNamColors.SurfaceContainerHighest,
    uncheckedBorderColor = CamNamColors.Outline,
)

private fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

private fun launchExternalIntentSafely(context: Context, intent: Intent): Boolean {
    val activity = context.findActivity()
    return runCatching {
        if (activity != null) {
            activity.startActivity(intent)
        } else {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
        true
    }.getOrDefault(false)
}
