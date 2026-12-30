package com.camnam.app.ui.sos

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Contacts
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Emergency
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.Phone
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.camnam.app.R
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.coordinator.SafetyTimerStatus
import com.camnam.app.data.EmergencyContact
import com.camnam.app.ui.theme.CamNamCard
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamShapes
import com.camnam.app.ui.theme.CamNamSpacing
import com.camnam.app.ui.theme.LtrIsolated
import com.camnam.app.ui.theme.tabularNumbers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * `S06` — Emergency SOS & Live Tracking Dashboard (`docs/UI_UX_SPEC.md §3 S06`, `src/direct` ONLY).
 *
 * Strictly dispatches actions via [SosViewModel] -> `SafetyCoordinator.dispatch(...)`.
 * Contact selection uses `PhoneContactPickerContract` (`ACTION_PICK` + `Phone.CONTENT_TYPE`,
 * zero `READ_CONTACTS`). Manual WhatsApp share reads last-known cached location only.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SosDashboardScreen(
    viewModel: SosViewModel,
    onOpenReadinessShield: () -> Unit,
    onOpenSafetyTimer: () -> Unit,
    onOpenSosCountdown: () -> Unit,
    onOpenSosActive: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshPermissions()
    }

    var showAddMethodDialog by rememberSaveable { mutableStateOf(false) }
    var showManualDialog by rememberSaveable { mutableStateOf(false) }
    var manualName by rememberSaveable { mutableStateOf("") }
    var manualPhone by rememberSaveable { mutableStateOf("") }
    var lastHandledCloseCounter by rememberSaveable { mutableStateOf(uiState.closeManualDialogCounter) }

    val contactPickerLauncher = rememberLauncherForActivityResult(
        contract = PhoneContactPickerContract(),
    ) { uri ->
        if (uri != null) {
            viewModel.importPickedContact(uri.toString())
        }
    }

    // Close manual contact dialog atomically once DataStore persistence succeeds.
    LaunchedEffect(uiState.closeManualDialogCounter) {
        if (uiState.closeManualDialogCounter > lastHandledCloseCounter) {
            lastHandledCloseCounter = uiState.closeManualDialogCounter
            showManualDialog = false
            manualName = ""
            manualPhone = ""
        }
    }

    val lastSosElapsedMs = uiState.lastSosTriggeredAtElapsedMs
    var nowElapsedMs by remember(lastSosElapsedMs) {
        mutableLongStateOf(viewModel.currentElapsedMs())
    }
    LaunchedEffect(lastSosElapsedMs, lifecycleOwner) {
        if (lastSosElapsedMs != null) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val now = viewModel.currentElapsedMs()
                    nowElapsedMs = now
                    if (SosPolicy.remainingCooldownSeconds(lastSosElapsedMs, now) <= 0) break
                    delay(1_000L)
                }
            }
        }
    }
    val cooldownRemainingSec = SosPolicy.remainingCooldownSeconds(lastSosElapsedMs, nowElapsedMs)

    val feedbackMessage = when (val fb = uiState.feedback) {
        null -> null
        SosFeedback.ContactAdded -> stringResource(R.string.sos_feedback_contact_added)
        SosFeedback.ContactRemoved -> stringResource(R.string.sos_feedback_contact_removed)
        SosFeedback.ContactPickFailed -> stringResource(R.string.sos_feedback_pick_failed)
        SosFeedback.ControlsLocked -> stringResource(R.string.sos_feedback_controls_locked)
        SosFeedback.StorageError -> stringResource(R.string.sos_feedback_storage_error)
        is SosFeedback.ContactAddFailed -> phoneValidationMessage(fb.error)
    }
    LaunchedEffect(uiState.feedback, feedbackMessage) {
        if (feedbackMessage != null) {
            snackbarHostState.showSnackbar(feedbackMessage)
            viewModel.consumeFeedback()
        }
    }

    val pickerUnavailableMsg = stringResource(R.string.sos_feedback_picker_unavailable)
    val whatsAppUnavailableMsg = stringResource(R.string.sos_whatsapp_unavailable_snackbar)
    val whatsAppHeader = stringResource(R.string.sos_whatsapp_msg_header)
    val whatsAppUnavailableLoc = stringResource(R.string.sos_whatsapp_msg_unavailable)
    val whatsAppChooserTitle = stringResource(R.string.sos_whatsapp_chooser_title)

    var pendingSnackbar by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(pendingSnackbar) {
        val msg = pendingSnackbar ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        pendingSnackbar = null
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

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = horizontalPadding, vertical = CamNamSpacing.Lg),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xl),
            ) {
                // Missing SMS / Call Permission Warning Card
                if (!uiState.hasSendSmsPermission || !uiState.hasCallPhonePermission) {
                    MissingSosPermissionCard(
                        hasSendSms = uiState.hasSendSmsPermission,
                        hasCallPhone = uiState.hasCallPhonePermission,
                        onOpenReadinessShield = onOpenReadinessShield,
                    )
                }

                // Hero SOS Trigger Section
                Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm)) {
                    val activeCountdown = uiState.safetyState is SafetyState.SosCountdown
                    val activeSos = uiState.safetyState is SafetyState.SosActive
                    when {
                        activeCountdown -> Button(
                            onClick = onOpenSosCountdown,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 68.dp),
                            shape = CamNamShapes.HeroButton,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = CamNamColors.SosCrimson,
                                contentColor = CamNamColors.OnSos,
                            ),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Emergency,
                                contentDescription = null,
                                modifier = Modifier.size(22.dp),
                            )
                            Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
                            Text(
                                text = stringResource(R.string.sos_view_active_countdown_cta),
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }

                        activeSos -> Button(
                            onClick = onOpenSosActive,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 68.dp),
                            shape = CamNamShapes.HeroButton,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = CamNamColors.SosCrimson,
                                contentColor = CamNamColors.OnSos,
                            ),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Emergency,
                                contentDescription = null,
                                modifier = Modifier.size(22.dp),
                            )
                            Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
                            Text(
                                text = stringResource(R.string.sos_view_active_tracking_cta),
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }

                        else -> {
                            val triggerEnabled = uiState.contacts.isNotEmpty() &&
                                cooldownRemainingSec == 0 &&
                                !uiState.controlsLocked &&
                                !uiState.isHigherPriorityBlockingSos
                            Button(
                                onClick = viewModel::triggerSos,
                                enabled = triggerEnabled,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 68.dp),
                                shape = CamNamShapes.HeroButton,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = CamNamColors.SosCrimson,
                                    contentColor = CamNamColors.OnSos,
                                    disabledContainerColor = CamNamColors.SurfaceContainerHighest,
                                    disabledContentColor = CamNamColors.OnSurfaceDisabled,
                                ),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Emergency,
                                    contentDescription = null,
                                    modifier = Modifier.size(22.dp),
                                )
                                Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
                                if (cooldownRemainingSec > 0) {
                                    Text(
                                        text = stringResource(R.string.sos_cooldown_label, cooldownRemainingSec),
                                        style = MaterialTheme.typography.titleMedium.tabularNumbers(),
                                    )
                                } else {
                                    Text(
                                        text = stringResource(R.string.sos_trigger_cta),
                                        style = MaterialTheme.typography.titleMedium,
                                    )
                                }
                            }
                        }
                    }

                    if (uiState.contacts.isEmpty()) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = CamNamShapes.Card,
                            color = CamNamColors.StatusWarningContainer,
                            contentColor = CamNamColors.OnStatusWarningContainer,
                            border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.StatusWarning),
                            tonalElevation = 0.dp,
                            shadowElevation = 0.dp,
                        ) {
                            Row(
                                modifier = Modifier.padding(CamNamSpacing.Md),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Warning,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = stringResource(R.string.sos_no_contacts_warning),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    } else if (uiState.isHigherPriorityBlockingSos && !uiState.controlsLocked) {
                        Text(
                            text = stringResource(R.string.sos_blocked_higher_priority),
                            style = MaterialTheme.typography.bodyMedium,
                            color = CamNamColors.OnSurfaceVariant,
                        )
                    } else if (uiState.controlsLocked) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Lock,
                                contentDescription = null,
                                tint = CamNamColors.OnSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = stringResource(R.string.sos_controls_locked_caption),
                                style = MaterialTheme.typography.bodyMedium,
                                color = CamNamColors.OnSurfaceVariant,
                            )
                        }
                    }
                }

                // Emergency Contacts Card (Max 3)
                SosContactsCard(
                    contacts = uiState.contacts,
                    locked = uiState.controlsLocked,
                    onAddClick = { showAddMethodDialog = true },
                    onMoveUp = viewModel::moveContactUp,
                    onMoveDown = viewModel::moveContactDown,
                    onRemove = viewModel::removeContact,
                )

                // SOS Behavior Card
                SosBehaviorCard(
                    countdownSec = uiState.countdownSec,
                    bypassCountdown = uiState.bypassCountdown,
                    autoCallEnabled = uiState.autoCallEnabled,
                    speakerphoneEnabled = uiState.speakerphoneEnabled,
                    trackingIntervalMin = uiState.trackingIntervalMin,
                    locked = uiState.controlsLocked,
                    onSelectCountdown = viewModel::setCountdownSeconds,
                    onToggleBypass = viewModel::setBypassCountdown,
                    onToggleAutoCall = viewModel::setAutoCallEnabled,
                    onToggleSpeakerphone = viewModel::setSpeakerphoneEnabled,
                    onSelectTrackingInterval = viewModel::setTrackingIntervalMinutes,
                )

                // Manual WhatsApp Share Card
                CamNamCard(
                    containerColor = CamNamColors.SurfaceContainerLow,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md)) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
                            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                        ) {
                            Text(
                                text = stringResource(R.string.sos_whatsapp_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = CamNamColors.OnSurface,
                            )
                            Surface(
                                shape = CamNamShapes.Pill,
                                color = CamNamColors.SimulationContainer,
                                contentColor = CamNamColors.OnSimulationContainer,
                                border = BorderStroke(
                                    CamNamSpacing.CardBorderWidth,
                                    CamNamColors.SimulationAmber,
                                ),
                                tonalElevation = 0.dp,
                                shadowElevation = 0.dp,
                            ) {
                                Text(
                                    text = stringResource(R.string.sos_whatsapp_badge),
                                    style = MaterialTheme.typography.labelMedium,
                                    modifier = Modifier.padding(
                                        horizontal = CamNamSpacing.Md,
                                        vertical = CamNamSpacing.Xs,
                                    ),
                                )
                            }
                        }

                        Text(
                            text = stringResource(R.string.sos_whatsapp_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = CamNamColors.OnSurfaceVariant,
                        )

                        OutlinedButton(
                            onClick = {
                                coroutineScope.launch {
                                    val cachedOutcome = viewModel.readCachedLocationForWhatsApp()
                                    val message = SosPolicy.formatWhatsAppMessage(
                                        header = whatsAppHeader,
                                        location = cachedOutcome,
                                        coordinatesLineBuilder = { coordsTuple, accuracy ->
                                            context.getString(
                                                R.string.sos_whatsapp_msg_coords,
                                                coordsTuple,
                                                accuracy,
                                            )
                                        },
                                        cellLineBuilder = { cellTuple ->
                                            context.getString(R.string.sos_whatsapp_msg_cell, cellTuple)
                                        },
                                        unavailableLine = whatsAppUnavailableLoc,
                                    )
                                    val launched = launchManualWhatsAppShare(
                                        context = context,
                                        message = message,
                                        chooserTitle = whatsAppChooserTitle,
                                    )
                                    if (!launched) {
                                        pendingSnackbar = whatsAppUnavailableMsg
                                    }
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = CamNamSpacing.PrimaryCtaMinHeight),
                            shape = CamNamShapes.HeroButton,
                            border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.Outline),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Share,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
                            Text(
                                text = stringResource(R.string.sos_whatsapp_cta),
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                }

                // Automatic Safety Timer Entry Card (navigates to S07)
                CamNamCard(
                    modifier = Modifier.clickable(role = Role.Button, onClick = onOpenSafetyTimer),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = CamNamSpacing.MinTouchTarget),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Timer,
                            contentDescription = null,
                            tint = CamNamColors.Primary,
                            modifier = Modifier.size(24.dp),
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                        ) {
                            Text(
                                text = stringResource(R.string.sos_timer_card_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = CamNamColors.OnSurface,
                            )
                            val subtitleRes = when (uiState.safetyTimerStatus) {
                                SafetyTimerStatus.Inactive -> R.string.sos_timer_card_inactive
                                is SafetyTimerStatus.Armed -> R.string.sos_timer_card_armed
                                is SafetyTimerStatus.GracePeriod -> R.string.sos_timer_card_grace
                            }
                            Text(
                                text = stringResource(subtitleRes),
                                style = MaterialTheme.typography.bodyMedium,
                                color = CamNamColors.OnSurfaceVariant,
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = null,
                            tint = CamNamColors.OnSurfaceVariant,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
            }
        }
    }

    if (showAddMethodDialog) {
        AlertDialog(
            onDismissRequest = { showAddMethodDialog = false },
            containerColor = CamNamColors.SurfaceContainerHigh,
            shape = CamNamShapes.Dialog,
            title = {
                Text(
                    text = stringResource(R.string.sos_add_method_title),
                    style = MaterialTheme.typography.titleLarge,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md)) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) {
                                showAddMethodDialog = false
                                val launchOk = runCatching {
                                    contactPickerLauncher.launch(Unit)
                                }.isSuccess
                                if (!launchOk) {
                                    pendingSnackbar = pickerUnavailableMsg
                                }
                            },
                        shape = CamNamShapes.Card,
                        color = CamNamColors.SurfaceContainer,
                        border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.OutlineVariant),
                        tonalElevation = 0.dp,
                        shadowElevation = 0.dp,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = CamNamSpacing.MinTouchTarget)
                                .padding(CamNamSpacing.Lg),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Contacts,
                                contentDescription = null,
                                tint = CamNamColors.Primary,
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs)) {
                                Text(
                                    text = stringResource(R.string.sos_add_method_pick),
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Text(
                                    text = stringResource(R.string.sos_add_method_pick_hint),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = CamNamColors.OnSurfaceVariant,
                                )
                            }
                        }
                    }

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) {
                                showAddMethodDialog = false
                                viewModel.clearManualDialogError()
                                showManualDialog = true
                            },
                        shape = CamNamShapes.Card,
                        color = CamNamColors.SurfaceContainer,
                        border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.OutlineVariant),
                        tonalElevation = 0.dp,
                        shadowElevation = 0.dp,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = CamNamSpacing.MinTouchTarget)
                                .padding(CamNamSpacing.Lg),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Edit,
                                contentDescription = null,
                                tint = CamNamColors.Primary,
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs)) {
                                Text(
                                    text = stringResource(R.string.sos_add_method_manual),
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Text(
                                    text = stringResource(R.string.sos_add_method_manual_hint),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = CamNamColors.OnSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(
                    onClick = { showAddMethodDialog = false },
                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                ) {
                    Text(text = stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (showManualDialog) {
        val errorText = uiState.manualDialogError?.let { phoneValidationMessage(it) }
        val closeAndClearManualDialog = {
            showManualDialog = false
            manualName = ""
            manualPhone = ""
            viewModel.clearManualDialogError()
        }
        AlertDialog(
            onDismissRequest = closeAndClearManualDialog,
            containerColor = CamNamColors.SurfaceContainerHigh,
            shape = CamNamShapes.Dialog,
            title = {
                Text(
                    text = stringResource(R.string.sos_manual_dialog_title),
                    style = MaterialTheme.typography.titleLarge,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md)) {
                    OutlinedTextField(
                        value = manualName,
                        onValueChange = { manualName = it.take(SosPolicy.MAX_CONTACT_NAME_LENGTH) },
                        label = { Text(stringResource(R.string.sos_manual_name_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = manualPhone,
                        onValueChange = {
                            manualPhone = it
                            if (uiState.manualDialogError != null) {
                                viewModel.clearManualDialogError()
                            }
                        },
                        label = { Text(stringResource(R.string.sos_manual_phone_label)) },
                        placeholder = {
                            LtrIsolated {
                                Text(stringResource(R.string.sos_manual_phone_placeholder))
                            }
                        },
                        textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
                        isError = errorText != null,
                        supportingText = errorText?.let { msg -> { Text(msg) } },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.addManualContact(manualName, manualPhone) },
                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                ) {
                    Text(text = stringResource(R.string.action_save))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = closeAndClearManualDialog,
                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                ) {
                    Text(text = stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun MissingSosPermissionCard(
    hasSendSms: Boolean,
    hasCallPhone: Boolean,
    onOpenReadinessShield: () -> Unit,
) {
    val bodyRes = when {
        !hasSendSms && !hasCallPhone -> R.string.sos_permission_missing_both
        !hasSendSms -> R.string.sos_permission_missing_sms
        else -> R.string.sos_permission_missing_call
    }
    CamNamCard(
        containerColor = CamNamColors.StatusErrorContainer,
        contentColor = CamNamColors.OnStatusErrorContainer,
        borderColor = CamNamColors.StatusError,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Warning,
                    contentDescription = null,
                    tint = CamNamColors.StatusError,
                )
                Text(
                    text = stringResource(R.string.sos_permission_missing_title),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            Text(
                text = stringResource(bodyRes),
                style = MaterialTheme.typography.bodyMedium,
            )
            TextButton(
                onClick = onOpenReadinessShield,
                modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
            ) {
                Text(
                    text = stringResource(R.string.sos_open_readiness_cta),
                    color = CamNamColors.OnStatusErrorContainer,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SosContactsCard(
    contacts: List<EmergencyContact>,
    locked: Boolean,
    onAddClick: () -> Unit,
    onMoveUp: (Int) -> Unit,
    onMoveDown: (Int) -> Unit,
    onRemove: (Int) -> Unit,
) {
    CamNamCard {
        Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.sos_contacts_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    shape = CamNamShapes.Pill,
                    color = CamNamColors.SurfaceContainerHighest,
                    contentColor = CamNamColors.OnSurface,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    LtrIsolated {
                        Text(
                            text = stringResource(
                                R.string.sos_contacts_count_badge,
                                contacts.size,
                                SosPolicy.MAX_CONTACTS,
                            ),
                            style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                            modifier = Modifier.padding(
                                horizontal = CamNamSpacing.Md,
                                vertical = CamNamSpacing.Xs,
                            ),
                        )
                    }
                }
            }

            if (contacts.isEmpty()) {
                Text(
                    text = stringResource(R.string.sos_contacts_empty_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = CamNamColors.OnSurfaceVariant,
                )
            } else {
                contacts.forEachIndexed { index, contact ->
                    if (index > 0) {
                        HorizontalDivider(color = CamNamColors.OutlineVariant)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = CamNamSpacing.Xs),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
                                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                            ) {
                                Text(
                                    text = contact.name.ifBlank {
                                        stringResource(R.string.sos_contact_unnamed)
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    color = CamNamColors.OnSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (index == 0) {
                                    Surface(
                                        shape = CamNamShapes.Pill,
                                        color = CamNamColors.PrimaryContainer,
                                        contentColor = CamNamColors.OnPrimaryContainer,
                                        tonalElevation = 0.dp,
                                        shadowElevation = 0.dp,
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(
                                                horizontal = CamNamSpacing.Sm,
                                                vertical = 2.dp,
                                            ),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Phone,
                                                contentDescription = null,
                                                modifier = Modifier.size(12.dp),
                                            )
                                            Text(
                                                text = stringResource(R.string.sos_contact_primary_badge),
                                                style = MaterialTheme.typography.labelSmall,
                                            )
                                        }
                                    }
                                }
                            }
                            LtrIsolated {
                                Text(
                                    text = contact.phone,
                                    style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                                    color = CamNamColors.OnSurfaceVariant,
                                )
                            }
                        }
                        if (contacts.size > 1) {
                            IconButton(
                                onClick = { onMoveUp(index) },
                                enabled = !locked && index > 0,
                                modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ArrowUpward,
                                    contentDescription = stringResource(R.string.sos_contact_move_up_desc),
                                )
                            }
                            IconButton(
                                onClick = { onMoveDown(index) },
                                enabled = !locked && index < contacts.lastIndex,
                                modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ArrowDownward,
                                    contentDescription = stringResource(R.string.sos_contact_move_down_desc),
                                )
                            }
                        }
                        IconButton(
                            onClick = { onRemove(index) },
                            enabled = !locked,
                            modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Delete,
                                contentDescription = stringResource(R.string.sos_contact_remove_desc),
                                tint = if (!locked) CamNamColors.StatusError else CamNamColors.OnSurfaceDisabled,
                            )
                        }
                    }
                }
            }

            if (contacts.size < SosPolicy.MAX_CONTACTS) {
                FilledTonalButton(
                    onClick = onAddClick,
                    enabled = !locked,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = CamNamSpacing.PrimaryCtaMinHeight),
                    shape = CamNamShapes.HeroButton,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PersonAdd,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
                    Text(
                        text = stringResource(
                            R.string.sos_add_contact_cta,
                            contacts.size,
                            SosPolicy.MAX_CONTACTS,
                        ),
                        style = MaterialTheme.typography.labelLarge.tabularNumbers(),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SosBehaviorCard(
    countdownSec: Int,
    bypassCountdown: Boolean,
    autoCallEnabled: Boolean,
    speakerphoneEnabled: Boolean,
    trackingIntervalMin: Int,
    locked: Boolean,
    onSelectCountdown: (Int) -> Unit,
    onToggleBypass: (Boolean) -> Unit,
    onToggleAutoCall: (Boolean) -> Unit,
    onToggleSpeakerphone: (Boolean) -> Unit,
    onSelectTrackingInterval: (Int) -> Unit,
) {
    CamNamCard {
        Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            ) {
                Text(
                    text = stringResource(R.string.sos_behavior_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                if (locked) {
                    Icon(
                        imageVector = Icons.Rounded.Lock,
                        contentDescription = null,
                        tint = CamNamColors.OnSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs)) {
                Text(
                    text = stringResource(R.string.sos_countdown_duration_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = CamNamColors.OnSurface,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
                    verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                ) {
                    SosPolicy.COUNTDOWN_OPTIONS_SEC.forEach { optionSec ->
                        FilterChip(
                            selected = countdownSec == optionSec,
                            onClick = { onSelectCountdown(optionSec) },
                            enabled = !locked && !bypassCountdown,
                            label = {
                                Text(
                                    text = stringResource(R.string.sos_countdown_option_seconds, optionSec),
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
            }

            HorizontalDivider(color = CamNamColors.OutlineVariant)

            SwitchSettingRow(
                title = stringResource(R.string.sos_bypass_countdown_label),
                subtitle = stringResource(R.string.sos_bypass_countdown_hint),
                checked = bypassCountdown,
                enabled = !locked,
                onCheckedChange = onToggleBypass,
            )

            HorizontalDivider(color = CamNamColors.OutlineVariant)

            SwitchSettingRow(
                title = stringResource(R.string.sos_autocall_label),
                subtitle = stringResource(R.string.sos_autocall_hint),
                checked = autoCallEnabled,
                enabled = !locked,
                onCheckedChange = onToggleAutoCall,
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min)
                    .padding(start = CamNamSpacing.Lg),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            ) {
                Box(
                    modifier = Modifier
                        .width(2.dp)
                        .fillMaxHeight()
                        .padding(vertical = CamNamSpacing.Xs)
                        .background(CamNamColors.OutlineVariant),
                )
                SwitchSettingRow(
                    title = stringResource(R.string.sos_speakerphone_label),
                    subtitle = stringResource(R.string.sos_speakerphone_hint),
                    checked = speakerphoneEnabled,
                    enabled = !locked && autoCallEnabled,
                    onCheckedChange = onToggleSpeakerphone,
                    modifier = Modifier.weight(1f),
                )
            }

            HorizontalDivider(color = CamNamColors.OutlineVariant)

            Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs)) {
                Text(
                    text = stringResource(R.string.sos_tracking_interval_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = CamNamColors.OnSurface,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
                    verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                ) {
                    SosPolicy.TRACKING_INTERVAL_OPTIONS_MIN.forEach { min ->
                        FilterChip(
                            selected = trackingIntervalMin == min,
                            onClick = { onSelectTrackingInterval(min) },
                            enabled = !locked,
                            label = {
                                Text(
                                    text = stringResource(R.string.sos_tracking_interval_option_min, min),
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
                Text(
                    text = stringResource(R.string.sos_tracking_cap_caption),
                    style = MaterialTheme.typography.bodyMedium,
                    color = CamNamColors.OnSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SwitchSettingRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = CamNamSpacing.MinTouchTarget)
            .clickable(enabled = enabled, role = Role.Switch) { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) CamNamColors.OnSurface else CamNamColors.OnSurfaceDisabled,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) CamNamColors.OnSurfaceVariant else CamNamColors.OnSurfaceDisabled,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
    }
}

@Composable
private fun phoneValidationMessage(error: PhoneValidationError): String = when (error) {
    PhoneValidationError.EMPTY -> stringResource(R.string.sos_error_phone_empty)
    PhoneValidationError.INVALID_FORMAT -> stringResource(R.string.sos_error_phone_invalid)
    PhoneValidationError.DUPLICATE -> stringResource(R.string.sos_error_phone_duplicate)
    PhoneValidationError.MAX_CONTACTS_REACHED -> stringResource(R.string.sos_error_max_contacts)
}

private fun launchManualWhatsAppShare(
    context: android.content.Context,
    message: String,
    chooserTitle: String,
): Boolean {
    val needsNewTask = context !is Activity
    val candidates = listOf("com.whatsapp", "com.whatsapp.w4b")
    for (pkg in candidates) {
        val targeted = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            setPackage(pkg)
            putExtra(Intent.EXTRA_TEXT, message)
            if (needsNewTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val started = runCatching {
            context.startActivity(targeted)
            true
        }.getOrDefault(false)
        if (started) return true
    }
    val generic = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, message)
        if (needsNewTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val chooser = Intent.createChooser(generic, chooserTitle).apply {
        if (needsNewTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return runCatching {
        context.startActivity(chooser)
        true
    }.getOrDefault(false)
}
