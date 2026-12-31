package com.camnam.app.ui.readiness

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.camnam.app.R
import com.camnam.app.compat.CompatLayer
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.compat.OemCheckId
import com.camnam.app.compat.OemChecklistItem
import com.camnam.app.compat.OemFamily
import com.camnam.app.compat.OemReadinessRegistry
import com.camnam.app.ui.navigation.ReadinessBadgeLevel
import com.camnam.app.ui.theme.CamNamCard
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamShapes
import com.camnam.app.ui.theme.CamNamSpacing
import com.camnam.app.ui.theme.LtrIsolated
import com.camnam.app.ui.theme.tabularNumbers
import kotlinx.coroutines.launch

/**
 * `S10` — Readiness Shield Dashboard (`docs/UI_UX_SPEC.md §3 S10`).
 *
 * - Evaluates permissions and special OS access strictly on demand (`init`, `ON_RESUME`, `"Re-check"`).
 * - Strictly flavor-clean: omits Location, SMS, Call, Device Admin, SAW, FSI, Restricted Settings,
 *   4x Power Conflict Guide, and `direct`-only OEM steps in `play`.
 * - Enforces 2-step Location (`FINE+COARSE` first, then explanation dialog -> `ACCESS_BACKGROUND_LOCATION`),
 *   App Info escape hatch on permanent denial / API 35–36 Restricted Settings locks, and
 *   crash-proof Settings/OEM intent launching.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ReadinessShieldScreen(
    viewModel: ReadinessViewModel,
    applyTopInset: Boolean,
    onBack: () -> Unit,
    onOpenSafeSimulation: () -> Unit,
    onReadinessChanged: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()

    val recheckedMsg = stringResource(R.string.readiness_rechecked_snackbar)
    val settingsFailedMsg = stringResource(R.string.readiness_settings_open_failed)
    val adminExplanation = stringResource(R.string.antitheft_device_admin_explanation)

    var showBgLocationDialog by rememberSaveable { mutableStateOf(false) }
    var restrictedGuideExpanded by rememberSaveable { mutableStateOf(false) }
    var blockedDialogKind by rememberSaveable { mutableStateOf<String?>(null) }

    var pendingCheckIdName by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingRationaleBefore by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var permissionLaunchedAtElapsedMs by remember { mutableStateOf(0L) }

    LaunchedEffect(uiState.locationPermissionStep) {
        if (uiState.locationPermissionStep != LocationPermissionStep.NEEDS_BACKGROUND) {
            showBgLocationDialog = false
        }
    }

    val showSnackbar: (String) -> Unit = remember(coroutineScope, snackbarHostState) {
        { message ->
            coroutineScope.launch {
                snackbarHostState.showSnackbar(message)
            }
        }
    }

    val openIntentSafely: (Intent) -> Unit = remember(context, settingsFailedMsg) {
        { intent ->
            launchIntentSafely(
                context = context,
                intent = intent,
                onAllFailed = { showSnackbar(settingsFailedMsg) },
            )
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        viewModel.refresh()
        onReadinessChanged()

        val checkId = pendingCheckIdName?.let { name ->
            ReadinessCheckId.entries.firstOrNull { it.name == name }
        }
        val rationaleBefore = pendingRationaleBefore
        val launchedAt = permissionLaunchedAtElapsedMs
        val elapsedSinceLaunchMs = if (launchedAt > 0L) {
            (SystemClock.elapsedRealtime() - launchedAt).coerceAtLeast(0L)
        } else {
            Long.MAX_VALUE
        }

        pendingCheckIdName = null
        pendingRationaleBefore = emptyMap()
        permissionLaunchedAtElapsedMs = 0L

        val activity = context.findActivity()
        val rationaleAfter = results.filterValues { !it }.keys.associateWith { perm ->
            activity != null && ActivityCompat.shouldShowRequestPermissionRationale(activity, perm)
        }
        when (
            ReadinessPolicy.evaluatePermissionCallback(
                results = results,
                checkId = checkId,
                locksSmsBehindRestrictedSettings = uiState.locksSmsBehindRestrictedSettings,
                rationaleBeforeRequest = rationaleBefore,
                rationaleAfterRequest = rationaleAfter,
                elapsedSinceLaunchMs = elapsedSinceLaunchMs,
            )
        ) {
            ReadinessPolicy.PermissionBlockedDialog.NONE -> Unit
            ReadinessPolicy.PermissionBlockedDialog.LOCATION_PRECISE ->
                blockedDialogKind = BLOCKED_DIALOG_LOCATION_PRECISE
            ReadinessPolicy.PermissionBlockedDialog.SMS_RESTRICTED ->
                blockedDialogKind = BLOCKED_DIALOG_SMS_RESTRICTED
            ReadinessPolicy.PermissionBlockedDialog.GENERIC ->
                blockedDialogKind = BLOCKED_DIALOG_GENERIC
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refresh()
        onReadinessChanged()
    }

    val requestPermissionsForCheck: (ReadinessCheckId, List<String>) -> Unit = { checkId, perms ->
        if (pendingCheckIdName == null) {
            val activity = context.findActivity()
            pendingCheckIdName = checkId.name
            pendingRationaleBefore = perms.associateWith { perm ->
                activity != null && ActivityCompat.shouldShowRequestPermissionRationale(activity, perm)
            }
            permissionLaunchedAtElapsedMs = SystemClock.elapsedRealtime()
            permissionLauncher.launch(perms.toTypedArray())
        }
    }

    val onFixCheck: (ReadinessCheckItem) -> Unit = { check ->
        when (check.id) {
            ReadinessCheckId.CAMERA ->
                requestPermissionsForCheck(check.id, listOf(Manifest.permission.CAMERA))

            ReadinessCheckId.MICROPHONE ->
                requestPermissionsForCheck(check.id, listOf(Manifest.permission.RECORD_AUDIO))

            ReadinessCheckId.NOTIFICATIONS -> {
                if (uiState.requiresPostNotificationsRuntimePermission) {
                    requestPermissionsForCheck(
                        check.id,
                        listOf(Manifest.permission.POST_NOTIFICATIONS),
                    )
                } else {
                    openIntentSafely(
                        NotificationCompatExt.createNotificationSettingsIntent(context.packageName),
                    )
                }
            }

            ReadinessCheckId.LOCATION -> {
                when (check.locationStep ?: uiState.locationPermissionStep) {
                    LocationPermissionStep.NEEDS_FOREGROUND -> {
                        // Step 1 ONLY: FINE + COARSE (never request BACKGROUND together).
                        requestPermissionsForCheck(
                            check.id,
                            listOf(
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION,
                            ),
                        )
                    }
                    LocationPermissionStep.NEEDS_BACKGROUND -> {
                        // Step 2 ONLY: after Fine is granted, explain before requesting BACKGROUND.
                        showBgLocationDialog = true
                    }
                    LocationPermissionStep.GRANTED -> Unit
                }
            }

            ReadinessCheckId.SMS -> {
                // Strictly SEND_SMS + RECEIVE_SMS (NEVER READ_SMS).
                requestPermissionsForCheck(
                    check.id,
                    listOf(
                        Manifest.permission.SEND_SMS,
                        Manifest.permission.RECEIVE_SMS,
                    ),
                )
            }

            ReadinessCheckId.PHONE_CALL -> {
                requestPermissionsForCheck(
                    check.id,
                    listOf(
                        Manifest.permission.CALL_PHONE,
                        Manifest.permission.READ_PHONE_STATE,
                    ),
                )
            }

            ReadinessCheckId.SECURE_LOCK_SCREEN ->
                openIntentSafely(CompatLayer.createSecuritySettingsIntent())

            ReadinessCheckId.EXACT_ALARMS ->
                openIntentSafely(CompatLayer.createExactAlarmSettingsIntent(context.packageName))

            ReadinessCheckId.DND_OVERRIDE ->
                openIntentSafely(CompatLayer.createNotificationPolicySettingsIntent())

            ReadinessCheckId.DEVICE_ADMIN -> {
                val adminIntent = viewModel.createActivateAdminIntent(adminExplanation)
                if (adminIntent != null) {
                    openIntentSafely(adminIntent)
                } else {
                    openIntentSafely(CompatLayer.createAppDetailsIntent(context.packageName))
                }
            }

            ReadinessCheckId.DISPLAY_OVER_OTHER_APPS ->
                openIntentSafely(CompatLayer.createOverlaySettingsIntent(context.packageName))

            ReadinessCheckId.FULL_SCREEN_INTENT ->
                openIntentSafely(
                    NotificationCompatExt.createFullScreenIntentSettingsIntent(context.packageName),
                )
        }
    }

    val barInsets = if (applyTopInset) {
        WindowInsets.systemBars.union(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
    } else {
        WindowInsets.navigationBars.union(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Horizontal)
    }

    val scaffoldInsets = WindowInsets.navigationBars.union(WindowInsets.displayCutout)
        .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = CamNamColors.SurfaceBase,
        contentWindowInsets = scaffoldInsets,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                windowInsets = barInsets,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = CamNamColors.SurfaceContainerHigh,
                    titleContentColor = CamNamColors.OnSurface,
                    navigationIconContentColor = CamNamColors.OnSurface,
                    actionIconContentColor = CamNamColors.OnSurface,
                ),
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.sizeIn(
                            minWidth = CamNamSpacing.MinTouchTarget,
                            minHeight = CamNamSpacing.MinTouchTarget,
                        ),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                },
                title = {
                    Text(
                        text = stringResource(R.string.screen_title_readiness),
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                actions = {
                    IconButton(
                        onClick = {
                            viewModel.refresh()
                            onReadinessChanged()
                            showSnackbar(recheckedMsg)
                        },
                        modifier = Modifier.sizeIn(
                            minWidth = CamNamSpacing.MinTouchTarget,
                            minHeight = CamNamSpacing.MinTouchTarget,
                        ),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = stringResource(R.string.readiness_action_recheck),
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(CamNamSpacing.Lg),
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
        ) {
            // 1. Summary Header Card
            item(key = "summary_header") {
                ReadinessSummaryHeaderCard(uiState = uiState)
            }

            // 2. Group 1 — Runtime Permissions
            item(key = "group_runtime") {
                ReadinessCheckGroupCard(
                    title = stringResource(R.string.readiness_group_runtime_title),
                    checks = uiState.runtimeChecks,
                    recAudioEnabled = uiState.recAudioEnabled,
                    onFix = onFixCheck,
                )
            }

            // 3. Group 2 — Security & Special OS Access
            item(key = "group_special") {
                ReadinessCheckGroupCard(
                    title = stringResource(R.string.readiness_group_special_title),
                    checks = uiState.specialAccessChecks,
                    recAudioEnabled = uiState.recAudioEnabled,
                    onFix = onFixCheck,
                )
            }

            // 3b. Direct-only API 33–36 Restricted Settings Unlock Guide (expandable)
            if (uiState.showRestrictedSettingsGuide) {
                item(key = "restricted_settings_guide") {
                    RestrictedSettingsGuideCard(
                        expanded = restrictedGuideExpanded,
                        locksSms = uiState.locksSmsBehindRestrictedSettings,
                        onToggleExpanded = { restrictedGuideExpanded = !restrictedGuideExpanded },
                        onOpenAppInfo = {
                            openIntentSafely(CompatLayer.createAppDetailsIntent(context.packageName))
                        },
                    )
                }
            }

            // 4. Group 3 — 4x Power Button OS Gesture Conflict Guide (direct-only)
            if (uiState.showPowerConflictGuide) {
                item(key = "power_conflict_guide") {
                    PowerConflictGuideCard(
                        confirmed = uiState.powerConflictGuideConfirmed,
                        onConfirmedChange = viewModel::setPowerConflictGuideConfirmed,
                        onOpenGesturesSettings = {
                            openIntentSafely(CompatLayer.createGesturesSettingsIntent())
                        },
                        onTestInSafeSimulation = onOpenSafeSimulation,
                    )
                }
            }

            // 5. Group 4 — OEM Background Persistence Guide
            item(key = "oem_persistence_guide") {
                OemPersistenceGuideCard(
                    selectedFamily = uiState.selectedOemFamily,
                    items = uiState.oemItems,
                    onSelectFamily = viewModel::selectOemFamily,
                    onToggleConfirmed = viewModel::setOemStepConfirmed,
                    onOpenItemSettings = { oemItem ->
                        launchIntentChainSafely(
                            context = context,
                            intents = OemReadinessRegistry.candidateIntents(context, oemItem),
                            onAllFailed = { showSnackbar(settingsFailedMsg) },
                        )
                    },
                )
            }

            // 6. OS "Force Stop" Disclaimer Card
            item(key = "force_stop_disclaimer") {
                ForceStopDisclaimerCard()
            }
        }
    }

    // Two-step Background Location explanation dialog (only shown while Fine is granted and BG is missing).
    if (showBgLocationDialog && uiState.locationPermissionStep == LocationPermissionStep.NEEDS_BACKGROUND) {
        AlertDialog(
            onDismissRequest = { showBgLocationDialog = false },
            containerColor = CamNamColors.SurfaceContainerHigh,
            titleContentColor = CamNamColors.OnSurface,
            textContentColor = CamNamColors.OnSurfaceVariant,
            title = {
                Text(
                    text = stringResource(R.string.readiness_bg_location_dialog_title),
                    style = MaterialTheme.typography.titleMedium,
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.readiness_bg_location_dialog_body),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            dismissButton = {
                TextButton(
                    onClick = { showBgLocationDialog = false },
                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                ) {
                    Text(text = stringResource(R.string.readiness_dialog_cancel))
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showBgLocationDialog = false
                        requestPermissionsForCheck(
                            ReadinessCheckId.LOCATION,
                            listOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                        )
                    },
                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CamNamColors.Primary,
                        contentColor = CamNamColors.OnPrimary,
                    ),
                ) {
                    Text(text = stringResource(R.string.readiness_dialog_continue))
                }
            },
        )
    }

    // Escape hatch for permanently denied permissions, approximate-only Location, or API 35–36 Restricted Settings.
    val activeBlockedKind = blockedDialogKind
    if (activeBlockedKind != null) {
        AlertDialog(
            onDismissRequest = { blockedDialogKind = null },
            containerColor = CamNamColors.SurfaceContainerHigh,
            titleContentColor = CamNamColors.OnSurface,
            textContentColor = CamNamColors.OnSurfaceVariant,
            title = {
                Text(
                    text = stringResource(R.string.readiness_perm_blocked_dialog_title),
                    style = MaterialTheme.typography.titleMedium,
                )
            },
            text = {
                Text(
                    text = stringResource(
                        when (activeBlockedKind) {
                            BLOCKED_DIALOG_SMS_RESTRICTED ->
                                R.string.readiness_perm_blocked_sms_restricted_body
                            BLOCKED_DIALOG_LOCATION_PRECISE ->
                                R.string.readiness_perm_blocked_location_precise_body
                            else -> R.string.readiness_perm_blocked_dialog_body
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            dismissButton = {
                TextButton(
                    onClick = { blockedDialogKind = null },
                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                ) {
                    Text(text = stringResource(R.string.readiness_dialog_cancel))
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        blockedDialogKind = null
                        openIntentSafely(CompatLayer.createAppDetailsIntent(context.packageName))
                    },
                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CamNamColors.Primary,
                        contentColor = CamNamColors.OnPrimary,
                    ),
                ) {
                    Text(text = stringResource(R.string.readiness_dialog_open_app_info))
                }
            },
        )
    }
}

@Composable
private fun ReadinessSummaryHeaderCard(uiState: ReadinessUiState) {
    val accentColor: Color
    val badgeContainerColor: Color
    val badgeContentColor: Color
    val badgeText: String

    when (uiState.badgeLevel) {
        ReadinessBadgeLevel.READY -> {
            accentColor = CamNamColors.StatusReady
            badgeContainerColor = CamNamColors.StatusReadyContainer
            badgeContentColor = CamNamColors.OnStatusReadyContainer
            badgeText = stringResource(R.string.readiness_pill_ready)
        }
        ReadinessBadgeLevel.WARNING -> {
            accentColor = CamNamColors.StatusWarning
            badgeContainerColor = CamNamColors.StatusWarningContainer
            badgeContentColor = CamNamColors.OnStatusWarningContainer
            badgeText = pluralStringResource(
                R.plurals.plural_readiness_warnings,
                uiState.warningCount,
                uiState.warningCount,
            )
        }
        ReadinessBadgeLevel.ERROR -> {
            accentColor = CamNamColors.StatusError
            badgeContainerColor = CamNamColors.StatusErrorContainer
            badgeContentColor = CamNamColors.OnStatusErrorContainer
            badgeText = pluralStringResource(
                R.plurals.plural_readiness_blockers,
                uiState.blockerCount,
                uiState.blockerCount,
            )
        }
    }

    val deviceSummary = remember(uiState.manufacturer, uiState.androidVersionRelease, uiState.sdkInt) {
        ReadinessPolicy.formatDeviceSummary(
            manufacturer = uiState.manufacturer,
            androidVersionRelease = uiState.androidVersionRelease,
            sdkInt = uiState.sdkInt,
        )
    }

    CamNamCard(
        containerColor = CamNamColors.SurfaceContainerHigh,
        borderColor = accentColor.copy(alpha = 0.65f),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
        ) {
            Surface(
                shape = CircleShape,
                color = badgeContainerColor,
                contentColor = accentColor,
                border = BorderStroke(CamNamSpacing.CardBorderWidth, accentColor),
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
                modifier = Modifier.size(48.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Shield,
                        contentDescription = null,
                        modifier = Modifier.size(26.dp),
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
            ) {
                Surface(
                    shape = CamNamShapes.Pill,
                    color = badgeContainerColor,
                    contentColor = badgeContentColor,
                    border = BorderStroke(CamNamSpacing.CardBorderWidth, accentColor),
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Text(
                        text = badgeText,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(
                            horizontal = CamNamSpacing.Md,
                            vertical = CamNamSpacing.Xs,
                        ),
                    )
                }

                LtrIsolated {
                    Text(
                        text = deviceSummary,
                        style = MaterialTheme.typography.bodySmall.tabularNumbers(),
                        color = CamNamColors.OnSurfaceVariant,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(CamNamSpacing.Md))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(
                    R.string.readiness_progress_fraction,
                    uiState.readyCount,
                    uiState.totalCount,
                ),
                style = MaterialTheme.typography.labelLarge.tabularNumbers(),
                color = CamNamColors.OnSurface,
            )
        }

        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))

        LinearProgressIndicator(
            progress = { uiState.progressFraction.coerceIn(0f, 1f) },
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(CamNamShapes.Pill),
            color = accentColor,
            trackColor = CamNamColors.SurfaceContainerHighest,
        )
    }
}

@Composable
private fun ReadinessCheckGroupCard(
    title: String,
    checks: List<ReadinessCheckItem>,
    recAudioEnabled: Boolean,
    onFix: (ReadinessCheckItem) -> Unit,
) {
    CamNamCard {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = CamNamColors.OnSurface,
        )
        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))

        checks.forEachIndexed { index, check ->
            if (index > 0) {
                HorizontalDivider(
                    color = CamNamColors.OutlineVariant,
                    modifier = Modifier.padding(vertical = CamNamSpacing.Xs),
                )
            }
            ReadinessCheckRow(
                check = check,
                recAudioEnabled = recAudioEnabled,
                onFix = { onFix(check) },
            )
        }
    }
}

@Composable
private fun ReadinessCheckRow(
    check: ReadinessCheckItem,
    recAudioEnabled: Boolean,
    onFix: () -> Unit,
) {
    val dotColor = when (check.status) {
        ReadinessCheckStatus.READY -> CamNamColors.StatusReady
        ReadinessCheckStatus.WARNING -> CamNamColors.StatusWarning
        ReadinessCheckStatus.BLOCKER -> CamNamColors.StatusError
    }
    val statusCd = when (check.status) {
        ReadinessCheckStatus.READY -> stringResource(R.string.readiness_status_ready_cd)
        ReadinessCheckStatus.WARNING -> stringResource(R.string.readiness_status_warning_cd)
        ReadinessCheckStatus.BLOCKER -> stringResource(R.string.readiness_status_blocker_cd)
    }

    val titleRes = when (check.id) {
        ReadinessCheckId.CAMERA -> R.string.readiness_check_camera_title
        ReadinessCheckId.MICROPHONE -> R.string.readiness_check_mic_title
        ReadinessCheckId.NOTIFICATIONS -> R.string.readiness_check_notifications_title
        ReadinessCheckId.LOCATION -> R.string.readiness_check_location_title
        ReadinessCheckId.SMS -> R.string.readiness_check_sms_title
        ReadinessCheckId.PHONE_CALL -> R.string.readiness_check_phone_title
        ReadinessCheckId.SECURE_LOCK_SCREEN -> R.string.readiness_check_lock_screen_title
        ReadinessCheckId.EXACT_ALARMS -> R.string.readiness_check_exact_alarms_title
        ReadinessCheckId.DND_OVERRIDE -> R.string.readiness_check_dnd_title
        ReadinessCheckId.DEVICE_ADMIN -> R.string.readiness_check_device_admin_title
        ReadinessCheckId.DISPLAY_OVER_OTHER_APPS -> R.string.readiness_check_overlay_title
        ReadinessCheckId.FULL_SCREEN_INTENT -> R.string.readiness_check_fsi_title
    }

    val subtitleRes = when (check.id) {
        ReadinessCheckId.CAMERA -> R.string.readiness_check_camera_subtitle
        ReadinessCheckId.MICROPHONE -> if (recAudioEnabled) {
            R.string.readiness_check_mic_subtitle_required
        } else {
            R.string.readiness_check_mic_subtitle_optional
        }
        ReadinessCheckId.NOTIFICATIONS -> R.string.readiness_check_notifications_subtitle
        ReadinessCheckId.LOCATION -> when (check.locationStep) {
            LocationPermissionStep.GRANTED -> R.string.readiness_check_location_subtitle_ready
            LocationPermissionStep.NEEDS_BACKGROUND -> R.string.readiness_check_location_subtitle_bg
            else -> R.string.readiness_check_location_subtitle_fg
        }
        ReadinessCheckId.SMS -> R.string.readiness_check_sms_subtitle
        ReadinessCheckId.PHONE_CALL -> R.string.readiness_check_phone_subtitle
        ReadinessCheckId.SECURE_LOCK_SCREEN -> R.string.readiness_check_lock_screen_subtitle
        ReadinessCheckId.EXACT_ALARMS -> R.string.readiness_check_exact_alarms_subtitle
        ReadinessCheckId.DND_OVERRIDE -> R.string.readiness_check_dnd_subtitle
        ReadinessCheckId.DEVICE_ADMIN -> R.string.readiness_check_device_admin_subtitle
        ReadinessCheckId.DISPLAY_OVER_OTHER_APPS -> R.string.readiness_check_overlay_subtitle
        ReadinessCheckId.FULL_SCREEN_INTENT -> R.string.readiness_check_fsi_subtitle
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = CamNamSpacing.MinTouchTarget)
            .padding(vertical = CamNamSpacing.Xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
    ) {
        val dotModifier = if (check.status != ReadinessCheckStatus.READY) {
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(dotColor)
                .semantics { contentDescription = statusCd }
        } else {
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(dotColor)
        }
        Box(modifier = dotModifier)

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = stringResource(titleRes),
                style = MaterialTheme.typography.bodyLarge,
                color = CamNamColors.OnSurface,
            )
            Text(
                text = stringResource(subtitleRes),
                style = MaterialTheme.typography.bodySmall,
                color = CamNamColors.OnSurfaceVariant,
            )
        }

        if (check.status == ReadinessCheckStatus.READY) {
            Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = statusCd,
                tint = CamNamColors.StatusReady,
                modifier = Modifier.size(22.dp),
            )
        } else {
            TextButton(
                onClick = onFix,
                modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
            ) {
                Text(
                    text = stringResource(R.string.readiness_action_fix),
                    color = CamNamColors.Primary,
                )
            }
        }
    }
}

@Composable
private fun RestrictedSettingsGuideCard(
    expanded: Boolean,
    locksSms: Boolean,
    onToggleExpanded: () -> Unit,
    onOpenAppInfo: () -> Unit,
) {
    CamNamCard(
        containerColor = CamNamColors.SurfaceContainer,
        borderColor = CamNamColors.StatusWarning.copy(alpha = 0.5f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = CamNamSpacing.MinTouchTarget)
                .clickable(role = Role.Button, onClick = onToggleExpanded),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
        ) {
            Icon(
                imageVector = Icons.Rounded.Warning,
                contentDescription = null,
                tint = CamNamColors.StatusWarning,
                modifier = Modifier.size(22.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(R.string.readiness_restricted_guide_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = CamNamColors.OnSurface,
                )
                Text(
                    text = stringResource(
                        if (locksSms) {
                            R.string.readiness_restricted_guide_subtitle_api35
                        } else {
                            R.string.readiness_restricted_guide_subtitle_api33
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = CamNamColors.OnSurfaceVariant,
                )
            }
            Icon(
                imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = stringResource(
                    if (expanded) {
                        R.string.readiness_restricted_guide_collapse_cd
                    } else {
                        R.string.readiness_restricted_guide_expand_cd
                    },
                ),
                tint = CamNamColors.OnSurfaceVariant,
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = CamNamSpacing.Md),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            ) {
                HorizontalDivider(color = CamNamColors.OutlineVariant)
                Text(
                    text = stringResource(R.string.readiness_restricted_guide_step1),
                    style = MaterialTheme.typography.bodySmall,
                    color = CamNamColors.OnSurface,
                )
                Text(
                    text = stringResource(R.string.readiness_restricted_guide_step2),
                    style = MaterialTheme.typography.bodySmall,
                    color = CamNamColors.OnSurface,
                )
                Text(
                    text = stringResource(R.string.readiness_restricted_guide_step3),
                    style = MaterialTheme.typography.bodySmall,
                    color = CamNamColors.OnSurface,
                )
                Spacer(modifier = Modifier.height(CamNamSpacing.Xs))
                FilledTonalButton(
                    onClick = onOpenAppInfo,
                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                ) {
                    Text(text = stringResource(R.string.readiness_dialog_open_app_info))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PowerConflictGuideCard(
    confirmed: Boolean,
    onConfirmedChange: (Boolean) -> Unit,
    onOpenGesturesSettings: () -> Unit,
    onTestInSafeSimulation: () -> Unit,
) {
    val accentColor = if (confirmed) CamNamColors.StatusReady else CamNamColors.StatusWarning

    CamNamCard(
        borderColor = accentColor.copy(alpha = 0.6f),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(accentColor),
            )
            Text(
                text = stringResource(R.string.readiness_group_power_title),
                style = MaterialTheme.typography.titleMedium,
                color = CamNamColors.OnSurface,
                modifier = Modifier.weight(1f),
            )
        }

        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))

        Text(
            text = stringResource(R.string.readiness_power_bullet_disable_gestures),
            style = MaterialTheme.typography.bodySmall,
            color = CamNamColors.OnSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(CamNamSpacing.Xs))
        Text(
            text = stringResource(R.string.readiness_power_bullet_timing),
            style = MaterialTheme.typography.bodySmall,
            color = CamNamColors.OnSurfaceVariant,
        )

        Spacer(modifier = Modifier.height(CamNamSpacing.Md))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = CamNamSpacing.MinTouchTarget)
                .clip(MaterialTheme.shapes.small)
                .clickable(role = Role.Checkbox) { onConfirmedChange(!confirmed) }
                .padding(vertical = CamNamSpacing.Xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            Checkbox(
                checked = confirmed,
                onCheckedChange = null,
                colors = CheckboxDefaults.colors(
                    checkedColor = CamNamColors.StatusReady,
                    checkmarkColor = CamNamColors.SurfaceBase,
                    uncheckedColor = CamNamColors.StatusWarning,
                ),
            )
            Text(
                text = stringResource(R.string.readiness_power_confirm_checkbox),
                style = MaterialTheme.typography.bodyMedium,
                color = CamNamColors.OnSurface,
            )
        }

        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            FilledTonalButton(
                onClick = onOpenGesturesSettings,
                modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
            ) {
                Text(text = stringResource(R.string.readiness_power_open_gestures))
            }
            Button(
                onClick = onTestInSafeSimulation,
                modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                colors = ButtonDefaults.buttonColors(
                    containerColor = CamNamColors.Primary,
                    contentColor = CamNamColors.OnPrimary,
                ),
            ) {
                Text(text = stringResource(R.string.readiness_power_test_simulation))
            }
        }
    }
}

@Composable
private fun OemPersistenceGuideCard(
    selectedFamily: OemFamily,
    items: List<ReadinessOemStepItem>,
    onSelectFamily: (OemFamily) -> Unit,
    onToggleConfirmed: (OemCheckId, Boolean) -> Unit,
    onOpenItemSettings: (OemChecklistItem) -> Unit,
) {
    CamNamCard {
        Text(
            text = stringResource(R.string.readiness_group_oem_title),
            style = MaterialTheme.typography.titleMedium,
            color = CamNamColors.OnSurface,
        )
        Spacer(modifier = Modifier.height(CamNamSpacing.Xs))
        Text(
            text = stringResource(R.string.readiness_group_oem_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = CamNamColors.OnSurfaceVariant,
        )

        Spacer(modifier = Modifier.height(CamNamSpacing.Md))

        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            items(OemFamily.entries, key = { it.name }) { family ->
                val selected = family == selectedFamily
                FilterChip(
                    selected = selected,
                    onClick = { onSelectFamily(family) },
                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    label = {
                        Text(
                            text = stringResource(oemFamilyLabelRes(family)),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = CamNamColors.SurfaceContainerLow,
                        labelColor = CamNamColors.OnSurfaceVariant,
                        selectedContainerColor = CamNamColors.PrimaryContainer,
                        selectedLabelColor = CamNamColors.OnPrimaryContainer,
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = selected,
                        borderColor = CamNamColors.OutlineVariant,
                        selectedBorderColor = CamNamColors.Primary,
                    ),
                )
            }
        }

        Spacer(modifier = Modifier.height(CamNamSpacing.Md))

        items.forEachIndexed { index, step ->
            if (index > 0) {
                HorizontalDivider(
                    color = CamNamColors.OutlineVariant,
                    modifier = Modifier.padding(vertical = CamNamSpacing.Xs),
                )
            }
            OemStepRow(
                step = step,
                onToggle = { onToggleConfirmed(step.item.id, !step.confirmed) },
                onOpenSettings = { onOpenItemSettings(step.item) },
            )
        }
    }
}

@Composable
private fun OemStepRow(
    step: ReadinessOemStepItem,
    onToggle: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val (titleRes, descRes) = oemCheckCopyRes(step.item.id)
    val showOpenButton = hasSettingsShortcut(step.item)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = CamNamSpacing.MinTouchTarget)
            .padding(vertical = CamNamSpacing.Xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = CamNamSpacing.MinTouchTarget)
                .clip(MaterialTheme.shapes.small)
                .clickable(role = Role.Checkbox, onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            Checkbox(
                checked = step.confirmed,
                onCheckedChange = null,
                colors = CheckboxDefaults.colors(
                    checkedColor = CamNamColors.StatusReady,
                    checkmarkColor = CamNamColors.SurfaceBase,
                    uncheckedColor = CamNamColors.Outline,
                ),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(titleRes),
                    style = MaterialTheme.typography.bodyLarge,
                    color = CamNamColors.OnSurface,
                )
                Text(
                    text = stringResource(descRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = CamNamColors.OnSurfaceVariant,
                )
            }
        }

        if (showOpenButton) {
            Spacer(modifier = Modifier.width(CamNamSpacing.Xs))
            TextButton(
                onClick = onOpenSettings,
                modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
            ) {
                Text(
                    text = stringResource(R.string.readiness_action_open),
                    color = CamNamColors.Primary,
                )
            }
        }
    }
}

@Composable
private fun ForceStopDisclaimerCard() {
    CamNamCard(
        containerColor = CamNamColors.SurfaceContainerLow,
        borderColor = CamNamColors.OutlineVariant,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
        ) {
            Icon(
                imageVector = Icons.Rounded.Info,
                contentDescription = null,
                tint = CamNamColors.OnSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
            ) {
                Text(
                    text = stringResource(R.string.readiness_force_stop_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = CamNamColors.OnSurface,
                )
                Text(
                    text = stringResource(R.string.readiness_force_stop_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = CamNamColors.OnSurfaceVariant,
                )
            }
        }
    }
}

private fun oemFamilyLabelRes(family: OemFamily): Int = when (family) {
    OemFamily.SAMSUNG -> R.string.readiness_oem_chip_samsung
    OemFamily.XIAOMI -> R.string.readiness_oem_chip_xiaomi
    OemFamily.ONEPLUS_OPPO -> R.string.readiness_oem_chip_oneplus_oppo
    OemFamily.REALME -> R.string.readiness_oem_chip_realme
    OemFamily.MOTOROLA -> R.string.readiness_oem_chip_motorola
    OemFamily.GOOGLE_AOSP -> R.string.readiness_oem_chip_pixel
}

private fun hasSettingsShortcut(item: OemChecklistItem): Boolean {
    if (item.deepLinkCandidates.isNotEmpty()) return true
    return when (item.id) {
        OemCheckId.OPLUS_DISABLE_PAUSE_UNUSED,
        OemCheckId.REALME_DISABLE_PAUSE_UNUSED,
        OemCheckId.MOTOROLA_DISABLE_MANAGE_UNUSED,
        OemCheckId.GOOGLE_DISABLE_PAUSE_UNUSED,
        -> true
        else -> false
    }
}

private fun oemCheckCopyRes(id: OemCheckId): Pair<Int, Int> = when (id) {
    OemCheckId.SAMSUNG_BATTERY_UNRESTRICTED ->
        R.string.readiness_oem_samsung_battery_title to R.string.readiness_oem_samsung_battery_desc
    OemCheckId.SAMSUNG_NEVER_AUTO_SLEEP ->
        R.string.readiness_oem_samsung_never_sleep_title to R.string.readiness_oem_samsung_never_sleep_desc
    OemCheckId.SAMSUNG_DISABLE_SIDE_BUTTON_DOUBLE_PRESS ->
        R.string.readiness_oem_samsung_side_button_title to R.string.readiness_oem_samsung_side_button_desc
    OemCheckId.SAMSUNG_LOCK_IN_RECENTS ->
        R.string.readiness_oem_samsung_recents_title to R.string.readiness_oem_samsung_recents_desc

    OemCheckId.XIAOMI_AUTOSTART ->
        R.string.readiness_oem_xiaomi_autostart_title to R.string.readiness_oem_xiaomi_autostart_desc
    OemCheckId.XIAOMI_BATTERY_NO_RESTRICTIONS ->
        R.string.readiness_oem_xiaomi_battery_title to R.string.readiness_oem_xiaomi_battery_desc
    OemCheckId.XIAOMI_BACKGROUND_POPUPS ->
        R.string.readiness_oem_xiaomi_popups_title to R.string.readiness_oem_xiaomi_popups_desc
    OemCheckId.XIAOMI_DISABLE_POWER_DOUBLE_PRESS ->
        R.string.readiness_oem_xiaomi_power_title to R.string.readiness_oem_xiaomi_power_desc
    OemCheckId.XIAOMI_LOCK_IN_RECENTS ->
        R.string.readiness_oem_xiaomi_recents_title to R.string.readiness_oem_xiaomi_recents_desc

    OemCheckId.OPLUS_ALLOW_BACKGROUND_ACTIVITY ->
        R.string.readiness_oem_oplus_bg_title to R.string.readiness_oem_oplus_bg_desc
    OemCheckId.OPLUS_ALLOW_AUTO_LAUNCH ->
        R.string.readiness_oem_oplus_autolaunch_title to R.string.readiness_oem_oplus_autolaunch_desc
    OemCheckId.OPLUS_DISABLE_PAUSE_UNUSED ->
        R.string.readiness_oem_oplus_pause_unused_title to R.string.readiness_oem_oplus_pause_unused_desc
    OemCheckId.OPLUS_DISABLE_POWER_DOUBLE_CLICK ->
        R.string.readiness_oem_oplus_power_title to R.string.readiness_oem_oplus_power_desc
    OemCheckId.OPLUS_LOCK_IN_RECENTS ->
        R.string.readiness_oem_oplus_recents_title to R.string.readiness_oem_oplus_recents_desc

    OemCheckId.REALME_BACKGROUND_AND_AUTOLAUNCH ->
        R.string.readiness_oem_realme_bg_autolaunch_title to R.string.readiness_oem_realme_bg_autolaunch_desc
    OemCheckId.REALME_DISABLE_PAUSE_UNUSED ->
        R.string.readiness_oem_realme_pause_unused_title to R.string.readiness_oem_realme_pause_unused_desc
    OemCheckId.REALME_DISABLE_POWER_DOUBLE_PRESS ->
        R.string.readiness_oem_realme_power_title to R.string.readiness_oem_realme_power_desc
    OemCheckId.REALME_LOCK_IN_RECENTS ->
        R.string.readiness_oem_realme_recents_title to R.string.readiness_oem_realme_recents_desc

    OemCheckId.MOTOROLA_BATTERY_UNRESTRICTED ->
        R.string.readiness_oem_motorola_battery_title to R.string.readiness_oem_motorola_battery_desc
    OemCheckId.MOTOROLA_DISABLE_POWER_DOUBLE_PRESS ->
        R.string.readiness_oem_motorola_power_title to R.string.readiness_oem_motorola_power_desc
    OemCheckId.MOTOROLA_DISABLE_MANAGE_UNUSED ->
        R.string.readiness_oem_motorola_unused_title to R.string.readiness_oem_motorola_unused_desc

    OemCheckId.GOOGLE_BATTERY_UNRESTRICTED ->
        R.string.readiness_oem_google_battery_title to R.string.readiness_oem_google_battery_desc
    OemCheckId.GOOGLE_DISABLE_PAUSE_UNUSED ->
        R.string.readiness_oem_google_pause_unused_title to R.string.readiness_oem_google_pause_unused_desc
    OemCheckId.GOOGLE_DISABLE_QUICKLY_OPEN_CAMERA ->
        R.string.readiness_oem_google_camera_title to R.string.readiness_oem_google_camera_desc
    OemCheckId.GOOGLE_EMERGENCY_SOS_TIMING_NOTE ->
        R.string.readiness_oem_google_sos_timing_title to R.string.readiness_oem_google_sos_timing_desc
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private fun launchIntentSafely(
    context: Context,
    intent: Intent,
    onAllFailed: () -> Unit,
) {
    launchIntentChainSafely(
        context = context,
        intents = listOf(intent, CompatLayer.createAppDetailsIntent(context.packageName)),
        onAllFailed = onAllFailed,
    )
}

private fun launchIntentChainSafely(
    context: Context,
    intents: List<Intent>,
    onAllFailed: () -> Unit,
) {
    val launcherContext: Context = context.findActivity() ?: context
    for (candidate in intents) {
        try {
            launcherContext.startActivity(candidate)
            return
        } catch (_: ActivityNotFoundException) {
            // Try next candidate in fallback chain.
        } catch (_: SecurityException) {
            // Try next candidate in fallback chain.
        }
    }
    onAllFailed()
}

private const val BLOCKED_DIALOG_GENERIC = "GENERIC"
private const val BLOCKED_DIALOG_SMS_RESTRICTED = "SMS_RESTRICTED"
private const val BLOCKED_DIALOG_LOCATION_PRECISE = "LOCATION_PRECISE"
