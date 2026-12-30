package com.camnam.app.ui.record

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.BatteryStd
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.camnam.app.R
import com.camnam.app.coordinator.CameraLens
import com.camnam.app.engine.recording.RecordingResolution
import com.camnam.app.ui.navigation.MainShellPolicy
import com.camnam.app.ui.theme.CamNamCard
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamShapes
import com.camnam.app.ui.theme.CamNamSpacing
import com.camnam.app.ui.theme.LtrIsolated
import com.camnam.app.ui.theme.tabularNumbers
import kotlinx.coroutines.delay

/**
 * `S04` — Home / Stealth Record Dashboard (`docs/UI_UX_SPEC.md §3 S04`).
 *
 * Strictly dispatches actions via [RecordDashboardViewModel] -> `SafetyCoordinator.dispatch(...)`.
 * Uses lifecycle-scoped Compose chronometer derived from `startedAtElapsedMs` (zero 1s
 * notification polling). Completely omits the 4x-Power lock-screen hint and SAW/overlay text
 * in the `play` flavor.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecordDashboardScreen(
    viewModel: RecordDashboardViewModel,
    onOpenReadinessShield: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshEnvironment()
    }

    val recordingStartMs = (uiState.heroMode as? RecordHeroMode.Recording)?.startedAtElapsedMs
    var nowElapsedMs by remember(recordingStartMs) {
        mutableLongStateOf(viewModel.currentElapsedMs())
    }
    LaunchedEffect(recordingStartMs, lifecycleOwner) {
        if (recordingStartMs != null) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    nowElapsedMs = viewModel.currentElapsedMs()
                    delay(1_000L)
                }
            }
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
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
            // 1. Conditional Dismissible Health Notice Card
            uiState.healthNotice?.let { notice ->
                RecordHealthNoticeCard(
                    notice = notice,
                    onFixClick = onOpenReadinessShield,
                    onDismiss = viewModel::dismissHealthNotice,
                )
            }

            // 2. Hero Stealth Record Card
            HeroStealthRecordCard(
                environmentLoaded = uiState.environmentLoaded,
                heroMode = uiState.heroMode,
                elapsedDisplay = recordingStartMs?.let {
                    MainShellPolicy.formatElapsedDuration(nowElapsedMs - it)
                } ?: "00:00:00",
                onStart = viewModel::startStealthRecord,
                onStop = viewModel::stopStealthRecord,
                onOpenReadinessShield = onOpenReadinessShield,
            )

            // 3. In-Session Camera2 Torch Control (elevated while Recording)
            val activeRecording = uiState.heroMode as? RecordHeroMode.Recording
            if (activeRecording != null) {
                InSessionTorchCard(
                    recording = activeRecording,
                    onToggleTorch = viewModel::toggleRecordingTorch,
                )
            }

            // 4. Quick Capture Configuration Card (locked during StealthRecord / FlushingMedia)
            QuickCaptureConfigCard(
                uiState = uiState,
                onSelectLens = viewModel::selectLens,
                onSelectResolution = viewModel::selectResolution,
                onAudioChanged = viewModel::setAudioEnabled,
                onSelectChunkMinutes = viewModel::selectChunkMinutes,
            )

            // 5. Pre-Flight Telemetry Strip (Free Storage + Battery Level)
            PreFlightTelemetryStrip(
                environmentLoaded = uiState.environmentLoaded,
                availableStorageBytes = uiState.availableStorageBytes,
                isLowStorage = uiState.isLowStorage,
                batteryPct = uiState.batteryPct,
                isLowBattery = uiState.isLowBattery,
            )

            // 6. 4x Power Lock-Screen Hint Card (direct ONLY — completely omitted in play)
            if (uiState.showPower4xHint) {
                Power4xHintCard(
                    actionKey = uiState.power4xAction,
                    onOpenConflictGuide = onOpenReadinessShield,
                    onOpenSettings = onOpenSettings,
                )
            }
        }
    }
}

@Composable
private fun RecordHealthNoticeCard(
    notice: RecordHealthNoticeUi,
    onFixClick: () -> Unit,
    onDismiss: () -> Unit,
) {
    val container = if (notice.isErrorSeverity) {
        CamNamColors.StatusErrorContainer
    } else {
        CamNamColors.StatusWarningContainer
    }
    val content = if (notice.isErrorSeverity) {
        CamNamColors.OnStatusErrorContainer
    } else {
        CamNamColors.OnStatusWarningContainer
    }
    val border = if (notice.isErrorSeverity) {
        CamNamColors.StatusError
    } else {
        CamNamColors.StatusWarning
    }
    val text = when (notice) {
        RecordHealthNoticeUi.BatteryEmergency3Pct ->
            stringResource(R.string.health_notice_battery_3pct)
        RecordHealthNoticeUi.LowStorageCutoff ->
            stringResource(R.string.health_notice_low_storage)
        RecordHealthNoticeUi.StaleSafetyTimerMissed ->
            stringResource(R.string.health_notice_stale_timer)
        RecordHealthNoticeUi.RecordingPreconditionsFailed ->
            stringResource(R.string.health_notice_recording_preconditions)
        is RecordHealthNoticeUi.FgsBlocked -> stringResource(
            if (notice.isDirectFlavor) {
                R.string.record_notice_fgs_blocked_direct
            } else {
                R.string.record_notice_fgs_blocked_play
            },
        )
        is RecordHealthNoticeUi.Generic ->
            stringResource(R.string.health_notice_generic, notice.rawDetail)
    }

    CamNamCard(
        containerColor = container,
        contentColor = content,
        borderColor = border,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            Icon(
                imageVector = Icons.Rounded.Warning,
                contentDescription = null,
                tint = border,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(20.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
            ) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = content,
                )
                if (notice.showsFixCta) {
                    TextButton(
                        onClick = onFixClick,
                        modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    ) {
                        Text(
                            text = stringResource(R.string.action_fix),
                            style = MaterialTheme.typography.labelLarge,
                            color = content,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.action_dismiss),
                    tint = content,
                )
            }
        }
    }
}

@Composable
private fun HeroStealthRecordCard(
    environmentLoaded: Boolean,
    heroMode: RecordHeroMode,
    elapsedDisplay: String,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenReadinessShield: () -> Unit,
) {
    val isActiveOrFlushing = heroMode is RecordHeroMode.Recording ||
        heroMode is RecordHeroMode.FlushingMedia
    val cardContainer = if (isActiveOrFlushing) {
        CamNamColors.StealthSurface
    } else {
        CamNamColors.SurfaceContainer
    }
    val cardBorder = if (isActiveOrFlushing) {
        CamNamColors.StealthBorder
    } else {
        CamNamColors.OutlineVariant
    }

    CamNamCard(
        containerColor = cardContainer,
        borderColor = cardBorder,
    ) {
        // Status header row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            when (heroMode) {
                is RecordHeroMode.Recording -> {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(CamNamColors.StealthAccent),
                    )
                    Text(
                        text = stringResource(R.string.record_status_recording),
                        style = MaterialTheme.typography.titleMedium,
                        color = CamNamColors.OnSurface,
                        modifier = Modifier.weight(1f),
                    )
                    LtrIsolated {
                        Text(
                            text = elapsedDisplay,
                            style = MaterialTheme.typography.titleLarge.tabularNumbers(),
                            color = CamNamColors.StealthAccent,
                        )
                    }
                }
                RecordHeroMode.FlushingMedia -> {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = CamNamColors.Primary,
                    )
                    Text(
                        text = stringResource(R.string.banner_state_flushing),
                        style = MaterialTheme.typography.titleMedium,
                        color = CamNamColors.OnSurface,
                    )
                }
                RecordHeroMode.Ready -> {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(CamNamColors.StatusReady),
                    )
                    Text(
                        text = stringResource(R.string.status_ready),
                        style = MaterialTheme.typography.titleMedium,
                        color = CamNamColors.OnSurface,
                    )
                }
                is RecordHeroMode.MissingPermission,
                is RecordHeroMode.GuardrailBlocked,
                RecordHeroMode.HigherPriorityBlocked,
                -> {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(
                                if (environmentLoaded) CamNamColors.StatusWarning else CamNamColors.StealthAccent,
                            ),
                    )
                    Text(
                        text = stringResource(
                            if (environmentLoaded) R.string.status_standby else R.string.record_status_checking,
                        ),
                        style = MaterialTheme.typography.titleMedium,
                        color = CamNamColors.OnSurfaceVariant,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(CamNamSpacing.Lg))

        // Full-width 72dp Hero Trigger
        when (heroMode) {
            RecordHeroMode.Ready -> Button(
                onClick = onStart,
                shape = CamNamShapes.HeroButton,
                colors = ButtonDefaults.buttonColors(
                    containerColor = CamNamColors.Primary,
                    contentColor = CamNamColors.OnPrimary,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = CamNamSpacing.HeroTriggerLargeMinHeight),
            ) {
                Icon(
                    imageVector = Icons.Rounded.FiberManualRecord,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
                Text(
                    text = stringResource(R.string.record_cta_start),
                    style = MaterialTheme.typography.labelLarge,
                )
            }

            is RecordHeroMode.Recording -> Button(
                onClick = onStop,
                shape = CamNamShapes.HeroButton,
                colors = ButtonDefaults.buttonColors(
                    containerColor = CamNamColors.SurfaceContainerHighest,
                    contentColor = CamNamColors.OnSurface,
                ),
                border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.StealthBorder),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = CamNamSpacing.HeroTriggerLargeMinHeight),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Stop,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
                Text(
                    text = stringResource(R.string.record_cta_stop_encrypt),
                    style = MaterialTheme.typography.labelLarge,
                )
            }

            RecordHeroMode.FlushingMedia -> Button(
                onClick = {},
                enabled = false,
                shape = CamNamShapes.HeroButton,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = CamNamSpacing.HeroTriggerLargeMinHeight),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = CamNamColors.OnSurfaceDisabled,
                )
                Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
                Text(
                    text = stringResource(R.string.banner_state_flushing),
                    style = MaterialTheme.typography.labelLarge,
                )
            }

            is RecordHeroMode.MissingPermission -> if (!environmentLoaded) {
                Button(
                    onClick = {},
                    enabled = false,
                    shape = CamNamShapes.HeroButton,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = CamNamSpacing.HeroTriggerLargeMinHeight),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = CamNamColors.OnSurfaceDisabled,
                    )
                }
            } else {
                Button(
                    onClick = onOpenReadinessShield,
                    shape = CamNamShapes.HeroButton,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CamNamColors.PrimaryContainer,
                        contentColor = CamNamColors.OnPrimaryContainer,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = CamNamSpacing.HeroTriggerLargeMinHeight),
                ) {
                    Text(
                        text = stringResource(
                            if (heroMode.missingCamera) {
                                R.string.record_cta_grant_camera
                            } else {
                                R.string.record_cta_grant_mic
                            },
                        ),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }

            is RecordHeroMode.GuardrailBlocked -> {
                Button(
                    onClick = {},
                    enabled = false,
                    shape = CamNamShapes.HeroButton,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = CamNamSpacing.HeroTriggerLargeMinHeight),
                ) {
                    Text(
                        text = stringResource(R.string.record_cta_start),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                Spacer(modifier = Modifier.height(CamNamSpacing.Md))
                InlineBlockReason(
                    text = stringResource(
                        when {
                            heroMode.lowStorage && heroMode.lowBattery ->
                                R.string.record_blocked_storage_and_battery
                            heroMode.lowStorage -> R.string.record_blocked_low_storage
                            else -> R.string.record_blocked_low_battery
                        },
                    ),
                    isError = true,
                )
            }

            RecordHeroMode.HigherPriorityBlocked -> {
                Button(
                    onClick = {},
                    enabled = false,
                    shape = CamNamShapes.HeroButton,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = CamNamSpacing.HeroTriggerLargeMinHeight),
                ) {
                    Text(
                        text = stringResource(R.string.record_cta_start),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                Spacer(modifier = Modifier.height(CamNamSpacing.Md))
                InlineBlockReason(
                    text = stringResource(R.string.record_blocked_higher_priority),
                    isError = false,
                )
            }
        }

        if (heroMode is RecordHeroMode.Recording) {
            Spacer(modifier = Modifier.height(CamNamSpacing.Md))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            ) {
                Icon(
                    imageVector = Icons.Rounded.VisibilityOff,
                    contentDescription = null,
                    tint = CamNamColors.StealthAccent,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = stringResource(R.string.record_hidden_from_recents_note),
                    style = MaterialTheme.typography.bodyMedium,
                    color = CamNamColors.OnSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun InlineBlockReason(
    text: String,
    isError: Boolean,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = CamNamShapes.MaterialShapes.small,
        color = if (isError) CamNamColors.StatusErrorContainer else CamNamColors.StatusWarningContainer,
        contentColor = if (isError) CamNamColors.OnStatusErrorContainer else CamNamColors.OnStatusWarningContainer,
        border = BorderStroke(
            CamNamSpacing.CardBorderWidth,
            if (isError) CamNamColors.StatusError else CamNamColors.StatusWarning,
        ),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(CamNamSpacing.Md),
        )
    }
}

@Composable
private fun InSessionTorchCard(
    recording: RecordHeroMode.Recording,
    onToggleTorch: (Boolean) -> Unit,
) {
    CamNamCard(
        containerColor = CamNamColors.StealthSurface,
        borderColor = CamNamColors.StealthBorder,
    ) {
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
                tint = if (recording.torchToggleSupported && recording.torchEnabled) {
                    CamNamColors.Primary
                } else {
                    CamNamColors.OnSurfaceVariant
                },
                modifier = Modifier.size(24.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
            ) {
                Text(
                    text = stringResource(R.string.record_torch_label),
                    style = MaterialTheme.typography.titleMedium,
                    color = if (recording.torchToggleSupported) {
                        CamNamColors.OnSurface
                    } else {
                        CamNamColors.OnSurfaceDisabled
                    },
                )
                if (!recording.torchToggleSupported) {
                    Text(
                        text = stringResource(R.string.record_torch_unavailable_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = CamNamColors.OnSurfaceVariant,
                    )
                }
            }
            Switch(
                checked = recording.torchEnabled && recording.torchToggleSupported,
                onCheckedChange = onToggleTorch,
                enabled = recording.torchToggleSupported,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuickCaptureConfigCard(
    uiState: RecordDashboardUiState,
    onSelectLens: (CameraLens) -> Unit,
    onSelectResolution: (RecordingResolution) -> Unit,
    onAudioChanged: (Boolean) -> Unit,
    onSelectChunkMinutes: (Int) -> Unit,
) {
    val enabled = !uiState.settingsLocked

    CamNamCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            Text(
                text = stringResource(R.string.record_config_title),
                style = MaterialTheme.typography.titleMedium,
                color = CamNamColors.OnSurface,
                modifier = Modifier.weight(1f),
            )
            if (uiState.settingsLocked) {
                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    tint = CamNamColors.OnSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        if (uiState.settingsLocked) {
            Spacer(modifier = Modifier.height(CamNamSpacing.Xs))
            Text(
                text = stringResource(R.string.record_config_locked_caption),
                style = MaterialTheme.typography.bodyMedium,
                color = CamNamColors.OnSurfaceVariant,
            )
        }

        Spacer(modifier = Modifier.height(CamNamSpacing.Lg))

        // Camera Lens picker
        Text(
            text = stringResource(R.string.record_lens_label),
            style = MaterialTheme.typography.labelLarge,
            color = CamNamColors.OnSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            val lenses = listOf(CameraLens.BACK, CameraLens.FRONT)
            lenses.forEachIndexed { index, lens ->
                SegmentedButton(
                    selected = uiState.selectedLens == lens,
                    onClick = { onSelectLens(lens) },
                    enabled = enabled,
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = lenses.size),
                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                ) {
                    Text(
                        text = stringResource(
                            if (lens == CameraLens.BACK) R.string.record_lens_rear else R.string.record_lens_front,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(CamNamSpacing.Lg))

        // Resolution chips
        Text(
            text = stringResource(R.string.record_resolution_label),
            style = MaterialTheme.typography.labelLarge,
            color = CamNamColors.OnSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            RecordingResolution.entries.forEach { preset ->
                val supported = preset in uiState.supportedResolutions
                val label = when (preset) {
                    RecordingResolution.P720 -> "720p"
                    RecordingResolution.P1080 -> "1080p"
                    RecordingResolution.P2160 -> "4K"
                }
                val chipText = if (supported) {
                    label
                } else {
                    stringResource(R.string.record_resolution_unsupported, label)
                }
                FilterChip(
                    selected = uiState.selectedResolution == preset,
                    onClick = { onSelectResolution(preset) },
                    enabled = enabled && supported,
                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = CamNamColors.PrimaryContainer,
                        selectedLabelColor = CamNamColors.OnPrimaryContainer,
                    ),
                    label = {
                        if (supported) {
                            LtrIsolated {
                                Text(text = label)
                            }
                        } else {
                            Text(text = chipText)
                        }
                    },
                )
            }
        }

        Spacer(modifier = Modifier.height(CamNamSpacing.Lg))

        // Audio Capture toggle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = CamNamSpacing.MinTouchTarget),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
            ) {
                Text(
                    text = stringResource(R.string.record_audio_label),
                    style = MaterialTheme.typography.titleMedium,
                    color = if (enabled) CamNamColors.OnSurface else CamNamColors.OnSurfaceDisabled,
                )
                Text(
                    text = stringResource(
                        if (uiState.audioEnabled) {
                            R.string.record_audio_mode_with_mic
                        } else {
                            R.string.record_audio_mode_camera_only
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = CamNamColors.OnSurfaceVariant,
                )
            }
            Switch(
                checked = uiState.audioEnabled,
                onCheckedChange = onAudioChanged,
                enabled = enabled,
            )
        }

        Spacer(modifier = Modifier.height(CamNamSpacing.Lg))

        // Segment Duration picker (2 / 3 / 5 min)
        Text(
            text = stringResource(R.string.record_segment_label),
            style = MaterialTheme.typography.labelLarge,
            color = CamNamColors.OnSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(CamNamSpacing.Xs))
        Text(
            text = stringResource(R.string.record_segment_helper),
            style = MaterialTheme.typography.bodyMedium,
            color = CamNamColors.OnSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            val options = RecordDashboardPolicy.ALLOWED_CHUNK_MINUTES
            options.forEachIndexed { index, minutes ->
                SegmentedButton(
                    selected = uiState.chunkMinutes == minutes,
                    onClick = { onSelectChunkMinutes(minutes) },
                    enabled = enabled,
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                ) {
                    Text(
                        text = stringResource(
                            R.string.record_segment_option_minutes,
                            String.format(java.util.Locale.US, "%d", minutes),
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun PreFlightTelemetryStrip(
    environmentLoaded: Boolean,
    availableStorageBytes: Long,
    isLowStorage: Boolean,
    batteryPct: Int?,
    isLowBattery: Boolean,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
    ) {
        CamNamCard(
            modifier = Modifier.weight(1f),
            containerColor = CamNamColors.SurfaceContainerLow,
            borderColor = if (isLowStorage) CamNamColors.StatusError else CamNamColors.OutlineVariant,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Storage,
                    contentDescription = null,
                    tint = when {
                        !environmentLoaded -> CamNamColors.OnSurfaceVariant
                        isLowStorage -> CamNamColors.StatusError
                        else -> CamNamColors.StatusReady
                    },
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = stringResource(R.string.record_telemetry_storage_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = CamNamColors.OnSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.height(CamNamSpacing.Xs))
            LtrIsolated {
                Text(
                    text = if (environmentLoaded) {
                        RecordDashboardPolicy.formatStorageSize(availableStorageBytes)
                    } else {
                        "--"
                    },
                    style = MaterialTheme.typography.titleMedium.tabularNumbers(),
                    color = when {
                        !environmentLoaded -> CamNamColors.OnSurfaceVariant
                        isLowStorage -> CamNamColors.StatusError
                        else -> CamNamColors.StatusReady
                    },
                )
            }
            Text(
                text = stringResource(R.string.record_telemetry_storage_min_hint),
                style = MaterialTheme.typography.labelSmall,
                color = CamNamColors.OnSurfaceVariant,
            )
        }

        CamNamCard(
            modifier = Modifier.weight(1f),
            containerColor = CamNamColors.SurfaceContainerLow,
            borderColor = if (isLowBattery) CamNamColors.StatusError else CamNamColors.OutlineVariant,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            ) {
                Icon(
                    imageVector = if (isLowBattery) Icons.Rounded.BatteryAlert else Icons.Rounded.BatteryStd,
                    contentDescription = null,
                    tint = if (isLowBattery) CamNamColors.StatusError else CamNamColors.OnSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = stringResource(R.string.record_telemetry_battery_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = CamNamColors.OnSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.height(CamNamSpacing.Xs))
            LtrIsolated {
                Text(
                    text = RecordDashboardPolicy.formatBatteryPercent(batteryPct),
                    style = MaterialTheme.typography.titleMedium.tabularNumbers(),
                    color = if (isLowBattery) CamNamColors.StatusError else CamNamColors.OnSurface,
                )
            }
            Text(
                text = stringResource(R.string.record_telemetry_battery_cutoff_hint),
                style = MaterialTheme.typography.labelSmall,
                color = CamNamColors.OnSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Power4xHintCard(
    actionKey: String,
    onOpenConflictGuide: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val actionLabelRes = when (actionKey.trim().uppercase(java.util.Locale.ROOT)) {
        "SOS" -> R.string.record_power4x_mode_sos
        "DISABLED" -> R.string.record_power4x_mode_off
        else -> R.string.record_power4x_mode_record
    }

    CamNamCard(containerColor = CamNamColors.SurfaceContainerLow) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            Icon(
                imageVector = Icons.Rounded.PowerSettingsNew,
                contentDescription = null,
                tint = CamNamColors.Primary,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = stringResource(R.string.record_power4x_title),
                style = MaterialTheme.typography.titleMedium,
                color = CamNamColors.OnSurface,
            )
        }
        Spacer(modifier = Modifier.height(CamNamSpacing.Xs))
        Text(
            text = stringResource(R.string.record_power4x_body, stringResource(actionLabelRes)),
            style = MaterialTheme.typography.bodyMedium,
            color = CamNamColors.OnSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
        ) {
            TextButton(
                onClick = onOpenConflictGuide,
                modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
            ) {
                Text(text = stringResource(R.string.record_power4x_conflict_guide))
            }
            TextButton(
                onClick = onOpenSettings,
                modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
            ) {
                Text(text = stringResource(R.string.nav_settings))
            }
        }
    }
}
