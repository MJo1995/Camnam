package com.camnam.app.ui.timer

import android.app.Activity
import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.animation.animateColor
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.camnam.app.R
import com.camnam.app.compat.CompatLayer
import com.camnam.app.ui.navigation.MainShellPolicy
import com.camnam.app.ui.theme.CamNamCard
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamShapes
import com.camnam.app.ui.theme.CamNamSpacing
import com.camnam.app.ui.theme.LtrIsolated
import com.camnam.app.ui.theme.tabularNumbers
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * `S07` — Automatic Safety Timer (`docs/UI_UX_SPEC.md §3 S07`, shared across `direct` & `play`).
 *
 * - Tab 3 when `asPlayTab == true` (`play` flavor): zero nested `TopAppBar`, zero double insets.
 * - Modal route when `asPlayTab == false` (`direct` flavor): `TopAppBar` with auto-mirrored back
 *   button calling guarded `onBack`, consuming `statusBars` top inset iff `applyTopInset == true`.
 * - Strictly flavor-clean: `play` never displays the 0-contacts warning dialog or SOS SMS/Call copy.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SafetyTimerScreen(
    viewModel: SafetyTimerViewModel,
    asPlayTab: Boolean,
    applyTopInset: Boolean = !asPlayTab,
    onBack: () -> Unit = {},
    onOpenSosContacts: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val snackbarHostState = remember { SnackbarHostState() }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshExactAlarmCapability()
    }

    var pendingSnackbar by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(pendingSnackbar) {
        val message = pendingSnackbar ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        pendingSnackbar = null
    }

    val exactAlarmErrorMsg = stringResource(R.string.timer_exact_alarm_settings_error)
    val shareUnavailableMsg = stringResource(R.string.timer_alarm_share_unavailable)
    val shareChooserTitle = stringResource(R.string.timer_alarm_share_chooser_title)
    val shareBody = stringResource(R.string.timer_alarm_share_message)

    val scaffoldInsets = if (asPlayTab) {
        WindowInsets(0, 0, 0, 0)
    } else {
        WindowInsets.navigationBars
            .union(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = CamNamColors.SurfaceBase,
        contentWindowInsets = scaffoldInsets,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            if (!asPlayTab) {
                val topBarInsets = if (applyTopInset) {
                    WindowInsets.statusBars
                        .union(WindowInsets.displayCutout)
                        .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                } else {
                    WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
                }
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
                            text = stringResource(R.string.screen_title_timer),
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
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
                    .padding(horizontal = horizontalPadding, vertical = CamNamSpacing.Lg),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xl),
            ) {
                // Exact Alarm Warning Banner (Android 12–16)
                if (uiState.showExactAlarmWarning) {
                    CamNamCard(
                        containerColor = CamNamColors.StatusWarningContainer,
                        contentColor = CamNamColors.OnStatusWarningContainer,
                        borderColor = CamNamColors.StatusWarning,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Warning,
                                    contentDescription = null,
                                    tint = CamNamColors.StatusWarning,
                                )
                                Text(
                                    text = stringResource(R.string.timer_exact_alarm_warning_title),
                                    style = MaterialTheme.typography.titleMedium,
                                )
                            }
                            Text(
                                text = stringResource(R.string.timer_exact_alarm_warning_body),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            TextButton(
                                onClick = {
                                    val launched = launchExactAlarmSettings(context)
                                    if (!launched) {
                                        pendingSnackbar = exactAlarmErrorMsg
                                    }
                                },
                                modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                            ) {
                                Text(
                                    text = stringResource(R.string.timer_exact_alarm_allow_cta),
                                    color = CamNamColors.OnStatusWarningContainer,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                    }
                }

                // Stale timer expired-while-off (>= 30m) notice (global banner suppressed on S07)
                if (uiState.showStaleTimerNotice) {
                    CamNamCard(
                        containerColor = CamNamColors.SurfaceContainerHigh,
                        borderColor = CamNamColors.Outline,
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Timer,
                                contentDescription = null,
                                tint = CamNamColors.Primary,
                            )
                            Text(
                                text = stringResource(
                                    if (uiState.isDirectFlavor) {
                                        R.string.timer_stale_notice_direct
                                    } else {
                                        R.string.timer_stale_notice_play
                                    },
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = CamNamColors.OnSurface,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = viewModel::dismissStaleTimerNotice,
                                modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = stringResource(R.string.action_dismiss),
                                )
                            }
                        }
                    }
                }

                when (val mode = uiState.mode) {
                    SafetyTimerUiMode.Inactive -> TimerInactiveContent(
                        uiState = uiState,
                        onSelectPreset = viewModel::selectDurationPreset,
                        onAdjustHours = viewModel::adjustHours,
                        onAdjustMinutes = viewModel::adjustMinutes,
                        onSelectGrace = viewModel::selectGraceMinutes,
                        onArmClick = viewModel::requestArmTimer,
                    )

                    is SafetyTimerUiMode.Armed -> TimerArmedContent(
                        mode = mode,
                        lifecycleOwner = lifecycleOwner,
                        currentWallClockMs = viewModel::currentWallClockMs,
                        onExtend15Min = viewModel::extendTimer,
                        onDisarm = viewModel::cancelTimer,
                    )

                    is SafetyTimerUiMode.GracePeriod -> TimerGraceContent(
                        mode = mode,
                        lifecycleOwner = lifecycleOwner,
                        currentWallClockMs = viewModel::currentWallClockMs,
                        onConfirmSafe = viewModel::cancelTimer,
                    )

                    is SafetyTimerUiMode.AlarmActive -> TimerAlarmActiveContent(
                        mode = mode,
                        lifecycleOwner = lifecycleOwner,
                        currentElapsedMs = viewModel::currentElapsedMs,
                        onStopAlarm = viewModel::stopSafetyTimerAlarm,
                        onShareManually = {
                            val launched = launchManualShareIntent(
                                context = context,
                                message = shareBody,
                                chooserTitle = shareChooserTitle,
                            )
                            if (!launched) {
                                pendingSnackbar = shareUnavailableMsg
                            }
                        },
                    )
                }
            }
        }
    }

    // Direct-only 0 emergency contacts warning dialog (never rendered in play)
    if (uiState.showMissingContactsDialog && uiState.isDirectFlavor) {
        AlertDialog(
            onDismissRequest = viewModel::dismissMissingContactsDialog,
            containerColor = CamNamColors.SurfaceContainerHigh,
            shape = CamNamShapes.Dialog,
            title = {
                Text(
                    text = stringResource(R.string.timer_missing_contacts_title),
                    style = MaterialTheme.typography.titleLarge,
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.timer_missing_contacts_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = CamNamColors.OnSurfaceVariant,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.dismissMissingContactsDialog()
                        onOpenSosContacts()
                    },
                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                ) {
                    Text(text = stringResource(R.string.timer_missing_contacts_add_cta))
                }
            },
            dismissButton = {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                    verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                ) {
                    TextButton(
                        onClick = viewModel::dismissMissingContactsDialog,
                        modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    ) {
                        Text(text = stringResource(R.string.action_cancel))
                    }
                    TextButton(
                        onClick = viewModel::confirmArmWithoutContacts,
                        modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    ) {
                        Text(text = stringResource(R.string.timer_missing_contacts_arm_anyway))
                    }
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimerInactiveContent(
    uiState: SafetyTimerUiState,
    onSelectPreset: (Int) -> Unit,
    onAdjustHours: (Int) -> Unit,
    onAdjustMinutes: (Int) -> Unit,
    onSelectGrace: (Int) -> Unit,
    onArmClick: () -> Unit,
) {
    val totalMin = uiState.selectedDurationMinutes
    val hours = SafetyTimerPolicy.hoursPart(totalMin)
    val minutes = SafetyTimerPolicy.minutesPart(totalMin)

    // Duration Picker Card
    CamNamCard {
        Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md)) {
            Text(
                text = stringResource(R.string.timer_duration_title),
                style = MaterialTheme.typography.titleMedium,
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
            ) {
                SafetyTimerPolicy.QUICK_DURATION_PRESETS_MIN.forEach { presetMin ->
                    val label = if (presetMin >= 60) {
                        stringResource(R.string.timer_preset_hours, presetMin / 60)
                    } else {
                        stringResource(R.string.timer_preset_minutes, presetMin)
                    }
                    FilterChip(
                        selected = totalMin == presetMin,
                        onClick = { onSelectPreset(presetMin) },
                        label = {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelLarge.tabularNumbers(),
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = CamNamColors.PrimaryContainer,
                            selectedLabelColor = CamNamColors.OnPrimaryContainer,
                        ),
                        modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    )
                }
            }

            HorizontalDivider(color = CamNamColors.OutlineVariant)

            // Hours / Minutes Steppers (clamped 5 min – 12 hours)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
            ) {
                DurationStepperColumn(
                    label = stringResource(R.string.timer_hours_label),
                    value = hours,
                    decrementEnabled = hours > 0,
                    incrementEnabled = totalMin + 60 <= SafetyTimerPolicy.MAX_DURATION_MINUTES,
                    onDecrement = { onAdjustHours(-1) },
                    onIncrement = { onAdjustHours(1) },
                    modifier = Modifier.weight(1f),
                )
                DurationStepperColumn(
                    label = stringResource(R.string.timer_minutes_label),
                    value = minutes,
                    decrementEnabled = totalMin > SafetyTimerPolicy.MIN_DURATION_MINUTES,
                    incrementEnabled = totalMin < SafetyTimerPolicy.MAX_DURATION_MINUTES,
                    onDecrement = { onAdjustMinutes(-5) },
                    onIncrement = { onAdjustMinutes(5) },
                    modifier = Modifier.weight(1f),
                )
            }

            Text(
                text = stringResource(R.string.timer_duration_range_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = CamNamColors.OnSurfaceVariant,
            )
        }
    }

    // Check-In Grace Period Card
    CamNamCard {
        Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md)) {
            Text(
                text = stringResource(R.string.timer_grace_title),
                style = MaterialTheme.typography.titleMedium,
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                SafetyTimerPolicy.GRACE_OPTIONS_MIN.forEachIndexed { index, graceMin ->
                    SegmentedButton(
                        selected = uiState.selectedGraceMinutes == graceMin,
                        onClick = { onSelectGrace(graceMin) },
                        icon = {},
                        shape = SegmentedButtonDefaults.itemShape(
                            index = index,
                            count = SafetyTimerPolicy.GRACE_OPTIONS_MIN.size,
                        ),
                        modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                        label = {
                            Text(
                                text = pluralStringResource(
                                    R.plurals.plural_minutes_count,
                                    graceMin,
                                    graceMin,
                                ),
                                style = MaterialTheme.typography.labelLarge.tabularNumbers(),
                                textAlign = TextAlign.Center,
                                softWrap = true,
                            )
                        },
                    )
                }
            }
            Text(
                text = stringResource(R.string.timer_grace_helper),
                style = MaterialTheme.typography.bodyMedium,
                color = CamNamColors.OnSurfaceVariant,
            )
        }
    }

    // Flavor-Specific Escalation Preview Card
    CamNamCard(containerColor = CamNamColors.SurfaceContainerLow) {
        Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs)) {
            Text(
                text = stringResource(R.string.timer_escalation_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(
                    if (uiState.isDirectFlavor) {
                        R.string.timer_escalation_preview_direct
                    } else {
                        R.string.timer_escalation_preview_play
                    },
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = CamNamColors.OnSurfaceVariant,
            )
        }
    }

    Button(
        onClick = onArmClick,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = CamNamSpacing.StickyCtaMinHeight),
        shape = CamNamShapes.HeroButton,
        colors = ButtonDefaults.buttonColors(
            containerColor = CamNamColors.Primary,
            contentColor = CamNamColors.OnPrimary,
        ),
    ) {
        Icon(
            imageVector = Icons.Rounded.Timer,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
        )
        Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
        Text(
            text = stringResource(R.string.timer_arm_cta),
            style = MaterialTheme.typography.titleMedium,
        )
    }
}

@Composable
private fun DurationStepperColumn(
    label: String,
    value: Int,
    decrementEnabled: Boolean,
    incrementEnabled: Boolean,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = CamNamShapes.Card,
        color = CamNamColors.SurfaceContainerLow,
        border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.OutlineVariant),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier.padding(CamNamSpacing.Sm),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = CamNamColors.OnSurfaceVariant,
            )
            LtrIsolated {
                Text(
                    text = String.format(Locale.US, "%02d", value),
                    style = MaterialTheme.typography.headlineMedium.tabularNumbers(),
                    color = CamNamColors.OnSurface,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = onDecrement,
                    enabled = decrementEnabled,
                    modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Remove,
                        contentDescription = stringResource(R.string.timer_stepper_decrease_desc, label),
                    )
                }
                IconButton(
                    onClick = onIncrement,
                    enabled = incrementEnabled,
                    modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = stringResource(R.string.timer_stepper_increase_desc, label),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimerArmedContent(
    mode: SafetyTimerUiMode.Armed,
    lifecycleOwner: androidx.lifecycle.LifecycleOwner,
    currentWallClockMs: () -> Long,
    onExtend15Min: () -> Unit,
    onDisarm: () -> Unit,
) {
    var nowEpochMs by remember(mode.mainDeadlineEpochMs) {
        mutableLongStateOf(currentWallClockMs())
    }
    LaunchedEffect(mode.mainDeadlineEpochMs, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val now = currentWallClockMs()
                nowEpochMs = now
                if (now >= mode.mainDeadlineEpochMs) break
                delay(1_000L)
            }
        }
    }

    val remainingText = SafetyTimerPolicy.formatRemainingDuration(mode.mainDeadlineEpochMs - nowEpochMs)
    val checkInClockText = remember(mode.mainDeadlineEpochMs) {
        SimpleDateFormat("HH:mm", Locale.US).format(Date(mode.mainDeadlineEpochMs))
    }

    CamNamCard(
        containerColor = CamNamColors.PrimaryContainer,
        contentColor = CamNamColors.OnPrimaryContainer,
        borderColor = CamNamColors.Primary,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Timer,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = stringResource(R.string.timer_armed_status),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            LtrIsolated {
                Text(
                    text = remainingText,
                    style = MaterialTheme.typography.displayLarge.tabularNumbers(),
                    color = CamNamColors.OnPrimaryContainer,
                    textAlign = TextAlign.Center,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(R.string.timer_armed_checkin_label),
                    style = MaterialTheme.typography.bodyMedium,
                )
                LtrIsolated {
                    Text(
                        text = checkInClockText,
                        style = MaterialTheme.typography.titleMedium.tabularNumbers(),
                    )
                }
            }
        }
    }

    FilledTonalButton(
        onClick = onExtend15Min,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = CamNamSpacing.PrimaryCtaMinHeight),
        shape = CamNamShapes.HeroButton,
    ) {
        Icon(
            imageVector = Icons.Rounded.Add,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
        )
        Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
        Text(
            text = stringResource(R.string.timer_extend_15m_cta),
            style = MaterialTheme.typography.titleMedium.tabularNumbers(),
        )
    }

    Button(
        onClick = onDisarm,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = CamNamSpacing.HeroTriggerMinHeight),
        shape = CamNamShapes.HeroButton,
        colors = ButtonDefaults.buttonColors(
            containerColor = CamNamColors.StatusReady,
            contentColor = CamNamColors.OnPrimary,
        ),
    ) {
        Icon(
            imageVector = Icons.Rounded.CheckCircle,
            contentDescription = null,
            modifier = Modifier.size(22.dp),
        )
        Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
        Text(
            text = stringResource(R.string.timer_disarm_safe_cta),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun TimerGraceContent(
    mode: SafetyTimerUiMode.GracePeriod,
    lifecycleOwner: androidx.lifecycle.LifecycleOwner,
    currentWallClockMs: () -> Long,
    onConfirmSafe: () -> Unit,
) {
    var nowEpochMs by remember(mode.graceDeadlineEpochMs) {
        mutableLongStateOf(currentWallClockMs())
    }
    LaunchedEffect(mode.graceDeadlineEpochMs, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val now = currentWallClockMs()
                nowEpochMs = now
                if (now >= mode.graceDeadlineEpochMs) break
                delay(1_000L)
            }
        }
    }

    val pulseTransition = rememberInfiniteTransition(label = "grace_pulse")
    val headerBg by pulseTransition.animateColor(
        initialValue = CamNamColors.SimulationContainer,
        targetValue = CamNamColors.SosContainer,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 800),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "grace_header_bg",
    )
    val headerAccent by pulseTransition.animateColor(
        initialValue = CamNamColors.SimulationAmber,
        targetValue = CamNamColors.SosCrimsonBright,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 800),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "grace_header_accent",
    )
    val headerText by pulseTransition.animateColor(
        initialValue = CamNamColors.OnSimulationContainer,
        targetValue = CamNamColors.OnSosContainer,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 800),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "grace_header_text",
    )

    val countdownText = SafetyTimerPolicy.formatRemainingDuration(mode.graceDeadlineEpochMs - nowEpochMs)

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = CamNamShapes.Card,
        color = headerBg,
        contentColor = headerText,
        border = BorderStroke(2.dp, headerAccent),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(CamNamSpacing.Lg),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            Icon(
                imageVector = Icons.Rounded.NotificationsActive,
                contentDescription = null,
                tint = headerAccent,
                modifier = Modifier.size(24.dp),
            )
            Text(
                text = stringResource(R.string.timer_grace_header),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
        }
    }

    CamNamCard(
        containerColor = CamNamColors.SimulationContainer,
        contentColor = CamNamColors.OnSimulationContainer,
        borderColor = CamNamColors.SimulationAmber,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            LtrIsolated {
                Text(
                    text = countdownText,
                    style = MaterialTheme.typography.displayLarge.tabularNumbers(),
                    color = CamNamColors.OnSimulationContainer,
                    textAlign = TextAlign.Center,
                )
            }
            Text(
                text = stringResource(R.string.timer_grace_active_hint),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
        }
    }

    Button(
        onClick = onConfirmSafe,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = CamNamSpacing.HeroTriggerLargeMinHeight),
        shape = CamNamShapes.HeroButton,
        colors = ButtonDefaults.buttonColors(
            containerColor = CamNamColors.StatusReady,
            contentColor = CamNamColors.OnPrimary,
        ),
    ) {
        Icon(
            imageVector = Icons.Rounded.CheckCircle,
            contentDescription = null,
            modifier = Modifier.size(22.dp),
        )
        Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
        Text(
            text = stringResource(R.string.timer_grace_confirm_cta),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun TimerAlarmActiveContent(
    mode: SafetyTimerUiMode.AlarmActive,
    lifecycleOwner: androidx.lifecycle.LifecycleOwner,
    currentElapsedMs: () -> Long,
    onStopAlarm: () -> Unit,
    onShareManually: () -> Unit,
) {
    var nowElapsedMs by remember(mode.startedAtElapsedMs) {
        mutableLongStateOf(currentElapsedMs())
    }
    LaunchedEffect(mode.startedAtElapsedMs, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                nowElapsedMs = currentElapsedMs()
                delay(1_000L)
            }
        }
    }
    val elapsedText = MainShellPolicy.formatElapsedDuration(nowElapsedMs - mode.startedAtElapsedMs)

    CamNamCard(
        containerColor = CamNamColors.SosContainer,
        contentColor = CamNamColors.OnSosContainer,
        borderColor = CamNamColors.SosCrimsonBright,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Alarm,
                    contentDescription = null,
                    tint = CamNamColors.SosCrimsonBright,
                    modifier = Modifier.size(24.dp),
                )
                Text(
                    text = stringResource(R.string.timer_alarm_active_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
            }
            LtrIsolated {
                Text(
                    text = elapsedText,
                    style = MaterialTheme.typography.displayLarge.tabularNumbers(),
                    color = CamNamColors.OnSosContainer,
                )
            }
            Text(
                text = stringResource(R.string.timer_alarm_active_body),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
        }
    }

    Button(
        onClick = onStopAlarm,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = CamNamSpacing.HeroTriggerLargeMinHeight),
        shape = CamNamShapes.HeroButton,
        colors = ButtonDefaults.buttonColors(
            containerColor = CamNamColors.StatusReady,
            contentColor = CamNamColors.OnPrimary,
        ),
    ) {
        Icon(
            imageVector = Icons.Rounded.CheckCircle,
            contentDescription = null,
            modifier = Modifier.size(22.dp),
        )
        Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
        Text(
            text = stringResource(R.string.timer_alarm_stop_cta),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
    }

    CamNamCard(containerColor = CamNamColors.SurfaceContainerLow) {
        Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md)) {
            Text(
                text = stringResource(R.string.timer_alarm_share_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.timer_alarm_share_body),
                style = MaterialTheme.typography.bodyMedium,
                color = CamNamColors.OnSurfaceVariant,
            )
            FilledTonalButton(
                onClick = onShareManually,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = CamNamSpacing.PrimaryCtaMinHeight),
                shape = CamNamShapes.HeroButton,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Share,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
                Text(
                    text = stringResource(R.string.timer_alarm_share_cta),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

private fun launchExactAlarmSettings(context: android.content.Context): Boolean {
    val exactIntent = CompatLayer.createExactAlarmSettingsIntent(context.packageName)
    if (runCatching { context.startActivity(exactIntent) }.isSuccess) {
        return true
    }
    val fallbackIntent = CompatLayer.createAppDetailsIntent(context.packageName)
    return runCatching {
        context.startActivity(fallbackIntent)
        true
    }.getOrDefault(false)
}

private fun android.content.Context.findActivity(): Activity? {
    var current: android.content.Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

private fun launchManualShareIntent(
    context: android.content.Context,
    message: String,
    chooserTitle: String,
): Boolean {
    val needsNewTask = context.findActivity() == null
    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, message)
        if (needsNewTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val chooser = Intent.createChooser(sendIntent, chooserTitle).apply {
        if (needsNewTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return runCatching {
        context.startActivity(chooser)
        true
    }.getOrDefault(false)
}
