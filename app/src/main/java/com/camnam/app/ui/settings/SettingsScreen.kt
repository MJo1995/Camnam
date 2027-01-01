package com.camnam.app.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.NotificationsNone
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.automirrored.rounded.AddToHomeScreen
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.camnam.app.BuildConfig
import com.camnam.app.R
import com.camnam.app.compat.CompatLayer
import com.camnam.app.compat.LocaleCompat
import com.camnam.app.data.FieldDiagnosticEntry
import com.camnam.app.data.FieldDiagnosticPolicy
import com.camnam.app.ui.components.BiometricCapability
import com.camnam.app.ui.theme.CamNamCard
import com.camnam.app.ui.theme.LtrIsolated
import com.camnam.app.ui.components.findFragmentActivity
import com.camnam.app.ui.components.rememberBiometricVerificationLauncher
import com.camnam.app.ui.settings.SettingsPolicy.LicenseBadgeState
import com.camnam.app.ui.settings.SettingsPolicy.NeutralTitlePreset
import com.camnam.app.ui.settings.SettingsPolicy.Power4xActionOption
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamShapes
import com.camnam.app.ui.theme.CamNamSpacing
import com.camnam.app.ui.theme.CamNamTextStyles
import com.camnam.app.ui.theme.NeutralPresenceIcons
import com.camnam.app.ui.theme.tabularNumbers

/**
 * `S12` — Settings & Neutral Presence (`UI_UX_SPEC.md §3 S12`).
 *
 * Manages live bilingual EN/AR switching, neutral Foreground Service notification title/icon
 * preview, `direct`-only 4x Power Button action, Vault security (Change PIN & biometric
 * verification-gated unlock), and offline license + 0% Internet verification metadata.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    applyTopInset: Boolean,
    onBack: () -> Unit,
    onSelectLanguage: (String) -> Unit,
    onOpenReadinessShield: () -> Unit,
    onOpenChangeVaultPin: () -> Unit,
    onOpenLicenseActivation: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var showDiagnosticsDialog by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val view = LocalView.current
    val activity = remember(view, context) {
        view.context.findFragmentActivity() ?: context.findFragmentActivity()
    }
    val currentLanguageTag = LocaleCompat.getCurrentLanguageTag(context)

    val biometricLauncher = rememberBiometricVerificationLauncher(
        activity = activity,
        onResult = viewModel::onBiometricVerificationResult,
    )

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshOnResume()
    }

    LaunchedEffect(viewModel, context, activity, biometricLauncher) {
        viewModel.biometricPromptRequests.collect {
            if (activity == null) {
                viewModel.onBiometricPromptUnavailable()
            } else {
                runCatching {
                    biometricLauncher.launch(
                        title = context.getString(R.string.settings_biometric_prompt_title),
                        subtitle = context.getString(R.string.settings_biometric_prompt_subtitle),
                        negativeButtonText = context.getString(R.string.settings_biometric_prompt_negative),
                    )
                }.onFailure {
                    viewModel.onBiometricPromptUnavailable()
                }
            }
        }
    }

    LaunchedEffect(viewModel, context) {
        viewModel.feedback.collect { event ->
            when (event) {
                SettingsFeedback.BiometricEnabled -> {
                    snackbarHostState.showSnackbar(
                        context.getString(R.string.settings_biometric_enabled_snackbar),
                    )
                }

                SettingsFeedback.BiometricDisabled -> {
                    snackbarHostState.showSnackbar(
                        context.getString(R.string.settings_biometric_disabled_snackbar),
                    )
                }

                SettingsFeedback.BiometricNoneEnrolled -> {
                    snackbarHostState.showSnackbar(
                        context.getString(R.string.settings_biometric_none_enrolled_snackbar),
                    )
                }

                SettingsFeedback.BiometricUnavailable -> {
                    snackbarHostState.showSnackbar(
                        context.getString(R.string.settings_biometric_unavailable_snackbar),
                    )
                }

                SettingsFeedback.BiometricVerificationCanceled -> {
                    snackbarHostState.showSnackbar(
                        context.getString(R.string.settings_biometric_canceled_snackbar),
                    )
                }

                is SettingsFeedback.BiometricVerificationFailed -> {
                    snackbarHostState.showSnackbar(
                        context.getString(
                            R.string.settings_biometric_failed_snackbar,
                            event.detail.ifBlank { context.getString(R.string.settings_biometric_unavailable_snackbar) },
                        ),
                    )
                }

                SettingsFeedback.PreferenceSaveFailed -> {
                    snackbarHostState.showSnackbar(
                        context.getString(R.string.settings_save_failed_snackbar),
                    )
                }

                SettingsFeedback.ShortcutPinRequested -> {
                    snackbarHostState.showSnackbar(
                        context.getString(R.string.settings_shortcuts_pin_requested_snackbar),
                    )
                }

                SettingsFeedback.ShortcutPinUnsupported -> {
                    snackbarHostState.showSnackbar(
                        context.getString(R.string.settings_shortcuts_pin_unsupported_snackbar),
                    )
                }

                SettingsFeedback.DiagnosticsCopied -> {
                    snackbarHostState.showSnackbar(
                        context.getString(R.string.settings_diagnostics_copied_snackbar),
                    )
                }

                SettingsFeedback.DiagnosticsCleared -> {
                    snackbarHostState.showSnackbar(
                        context.getString(R.string.settings_diagnostics_cleared_snackbar),
                    )
                }
            }
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = CamNamColors.SurfaceBase,
        contentWindowInsets = WindowInsets.navigationBars.union(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.screen_title_settings),
                        style = MaterialTheme.typography.titleLarge,
                        color = CamNamColors.OnSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                            tint = CamNamColors.OnSurface,
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = CamNamColors.SurfaceBase,
                    titleContentColor = CamNamColors.OnSurface,
                ),
                windowInsets = if (applyTopInset) {
                    TopAppBarDefaults.windowInsets
                } else {
                    WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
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
            item(key = "language_card") {
                LanguageCard(
                    currentLanguageTag = currentLanguageTag,
                    onSelectLanguage = onSelectLanguage,
                )
            }

            item(key = "neutral_presence_card") {
                NeutralPresenceCard(
                    uiState = uiState,
                    onSelectPreset = viewModel::selectNeutralTitlePreset,
                    onCustomTitleChanged = viewModel::onCustomNeutralTitleChanged,
                    onSelectIcon = viewModel::selectNeutralIcon,
                )
            }

            item(key = "quick_shortcuts_card") {
                QuickShortcutsCard(
                    pinSosLabelResId = if (uiState.isDirectFlavor) {
                        uiState.pinSosShortcutLabelResId
                    } else {
                        null
                    },
                    onPinQuickRecord = { viewModel.requestPinQuickRecordShortcut(context) },
                    onPinSos = { viewModel.requestPinSosShortcut(context) },
                )
            }

            if (uiState.showPower4xCard) {
                item(key = "power_4x_card") {
                    Power4xActionCard(
                        selectedAction = uiState.power4xAction,
                        onSelectAction = viewModel::selectPower4xAction,
                        onOpenConflictGuide = onOpenReadinessShield,
                    )
                }
            }

            item(key = "vault_security_card") {
                VaultSecurityCard(
                    biometricEnabled = uiState.biometricEnabled,
                    biometricCapability = uiState.biometricCapability,
                    awaitingVerification = uiState.awaitingBiometricVerification,
                    onOpenChangeVaultPin = onOpenChangeVaultPin,
                    onToggleBiometric = viewModel::onBiometricToggleRequested,
                )
            }

            item(key = "about_offline_card") {
                AboutOfflineVerificationCard(
                    isDirectFlavor = uiState.isDirectFlavor,
                    licenseBadgeState = uiState.licenseBadgeState,
                    licenseTierCode = uiState.licenseTierCode,
                    diagnosticCount = uiState.diagnosticEntries.size,
                    onOpenLicenseActivation = onOpenLicenseActivation,
                    onOpenDiagnostics = {
                        viewModel.onDiagnosticsOpened()
                        showDiagnosticsDialog = true
                    },
                )
            }
        }
    }

    if (showDiagnosticsDialog) {
        val flavorLabel = remember(uiState.isDirectFlavor) {
            SettingsPolicy.resolveFlavorLabel(uiState.isDirectFlavor)
        }
        val apiLevel = remember { CompatLayer.currentSdkInt() }
        val deviceSummary = "${BuildConfig.VERSION_NAME} | $flavorLabel | API $apiLevel"
        OfflineDiagnosticsDialog(
            entries = uiState.diagnosticEntries,
            onCopy = {
                val report = viewModel.buildDiagnosticsReport(deviceSummary)
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                runCatching {
                    clipboard?.setPrimaryClip(
                        ClipData.newPlainText(
                            context.getString(R.string.settings_diagnostics_dialog_title),
                            report,
                        ),
                    )
                }
                viewModel.onDiagnosticsCopied()
                showDiagnosticsDialog = false
            },
            onClear = {
                viewModel.clearDiagnostics()
                showDiagnosticsDialog = false
            },
            onDismiss = { showDiagnosticsDialog = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LanguageCard(
    currentLanguageTag: String,
    onSelectLanguage: (String) -> Unit,
) {
    CamNamCard {
        CardSectionHeader(
            icon = Icons.Rounded.Translate,
            title = stringResource(R.string.settings_language_title),
            subtitle = stringResource(R.string.settings_language_subtitle),
        )
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier.fillMaxWidth(),
        ) {
            SegmentedButton(
                selected = currentLanguageTag == LocaleCompat.LANG_EN,
                onClick = { onSelectLanguage(LocaleCompat.LANG_EN) },
                shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                colors = camNamSegmentedButtonColors(),
                modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
            ) {
                Text(
                    text = stringResource(R.string.settings_language_en),
                    style = MaterialTheme.typography.labelLarge,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            SegmentedButton(
                selected = currentLanguageTag == LocaleCompat.LANG_AR,
                onClick = { onSelectLanguage(LocaleCompat.LANG_AR) },
                shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                colors = camNamSegmentedButtonColors(),
                modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
            ) {
                Text(
                    text = stringResource(R.string.settings_language_ar),
                    style = MaterialTheme.typography.labelLarge,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NeutralPresenceCard(
    uiState: SettingsUiState,
    onSelectPreset: (NeutralTitlePreset) -> Unit,
    onCustomTitleChanged: (String) -> Unit,
    onSelectIcon: (Int) -> Unit,
) {
    CamNamCard {
        CardSectionHeader(
            icon = Icons.Rounded.NotificationsNone,
            title = stringResource(R.string.settings_neutral_title),
            subtitle = stringResource(R.string.settings_neutral_subtitle),
        )

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            NeutralTitlePreset.entries.forEach { preset ->
                val label = when (preset) {
                    NeutralTitlePreset.SYSTEM_SYNC -> SettingsPolicy.DEFAULT_NEUTRAL_TITLE
                    NeutralTitlePreset.DEVICE_CARE -> SettingsPolicy.PRESET_DEVICE_CARE
                    NeutralTitlePreset.AUDIO_SERVICE -> SettingsPolicy.PRESET_AUDIO_SERVICE
                    NeutralTitlePreset.CUSTOM -> stringResource(R.string.settings_neutral_preset_custom)
                }
                val isSelected = uiState.selectedPreset == preset
                FilterChip(
                    selected = isSelected,
                    onClick = { onSelectPreset(preset) },
                    label = {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = CamNamColors.SurfaceContainerHigh,
                        labelColor = CamNamColors.OnSurfaceVariant,
                        selectedContainerColor = CamNamColors.PrimaryContainer,
                        selectedLabelColor = CamNamColors.OnSurface,
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = isSelected,
                        borderColor = CamNamColors.OutlineVariant,
                        selectedBorderColor = CamNamColors.Primary,
                    ),
                )
            }
        }

        if (uiState.selectedPreset == NeutralTitlePreset.CUSTOM) {
            OutlinedTextField(
                value = uiState.customTitleInput,
                onValueChange = onCustomTitleChanged,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(text = stringResource(R.string.settings_neutral_custom_label)) },
                placeholder = { Text(text = stringResource(R.string.settings_neutral_custom_placeholder)) },
                supportingText = {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (uiState.showEmptyCustomFallbackNote) {
                                stringResource(R.string.settings_neutral_custom_fallback_note)
                            } else {
                                ""
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = CamNamColors.OnSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        LtrIsolated {
                            Text(
                                text = "${SettingsPolicy.codePointLength(uiState.customTitleInput)}/${SettingsPolicy.MAX_NEUTRAL_TITLE_LENGTH}",
                                style = MaterialTheme.typography.labelSmall.tabularNumbers(),
                                color = CamNamColors.OnSurfaceDisabled,
                            )
                        }
                    }
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = CamNamColors.OnSurface,
                    unfocusedTextColor = CamNamColors.OnSurface,
                    focusedBorderColor = if (uiState.showObviousWordWarning) {
                        CamNamColors.StatusWarning
                    } else {
                        CamNamColors.Primary
                    },
                    unfocusedBorderColor = if (uiState.showObviousWordWarning) {
                        CamNamColors.StatusWarning
                    } else {
                        CamNamColors.Outline
                    },
                    focusedLabelColor = CamNamColors.Primary,
                    unfocusedLabelColor = CamNamColors.OnSurfaceVariant,
                    cursorColor = CamNamColors.Primary,
                ),
            )
        }

        if (uiState.showObviousWordWarning) {
            Surface(
                color = CamNamColors.StatusWarningContainer,
                shape = MaterialTheme.shapes.small,
                border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.StatusWarning),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(CamNamSpacing.Md),
                    horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = CamNamColors.StatusWarning,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = stringResource(R.string.settings_neutral_obvious_word_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = CamNamColors.OnSurface,
                    )
                }
            }
        }

        Text(
            text = stringResource(R.string.settings_neutral_icon_label),
            style = MaterialTheme.typography.labelLarge,
            color = CamNamColors.OnSurfaceVariant,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NeutralPresenceIcons.options.forEach { option ->
                val isSelected = uiState.selectedIconId == option.id
                val optionLabel = stringResource(option.labelResId)
                Box(
                    modifier = Modifier
                        .size(CamNamSpacing.MinTouchTarget)
                        .clip(MaterialTheme.shapes.medium)
                        .background(
                            if (isSelected) {
                                CamNamColors.PrimaryContainer
                            } else {
                                CamNamColors.SurfaceContainerHigh
                            },
                        )
                        .border(
                            width = if (isSelected) 2.dp else CamNamSpacing.CardBorderWidth,
                            color = if (isSelected) {
                                CamNamColors.Primary
                            } else {
                                CamNamColors.OutlineVariant
                            },
                            shape = MaterialTheme.shapes.medium,
                        )
                        .semantics {
                            contentDescription = optionLabel
                            selected = isSelected
                        }
                        .clickable(role = Role.RadioButton) {
                            onSelectIcon(option.id)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(id = option.iconResId),
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        }

        NeutralNotificationPreviewCard(
            title = uiState.effectiveNeutralTitle,
            iconId = uiState.selectedIconId,
        )
    }
}

@Composable
private fun NeutralNotificationPreviewCard(
    title: String,
    iconId: Int,
) {
    val iconOption = remember(iconId) { NeutralPresenceIcons.resolve(iconId) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
    ) {
        Text(
            text = stringResource(R.string.settings_neutral_preview_label),
            style = MaterialTheme.typography.labelMedium,
            color = CamNamColors.OnSurfaceDisabled,
        )
        Surface(
            color = CamNamColors.SurfaceContainerHigh,
            shape = MaterialTheme.shapes.medium,
            border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.OutlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(CamNamSpacing.Md),
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(CamNamColors.SurfaceContainerHighest),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(id = iconOption.iconResId),
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleSmall,
                            color = CamNamColors.OnSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(modifier = Modifier.size(CamNamSpacing.Sm))
                        Text(
                            text = stringResource(R.string.settings_neutral_preview_now),
                            style = MaterialTheme.typography.labelSmall,
                            color = CamNamColors.OnSurfaceDisabled,
                        )
                    }
                    Text(
                        text = stringResource(R.string.status_active),
                        style = MaterialTheme.typography.bodySmall,
                        color = CamNamColors.OnSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
internal fun QuickShortcutsCard(
    pinSosLabelResId: Int?,
    onPinQuickRecord: () -> Unit,
    onPinSos: () -> Unit,
) {
    CamNamCard {
        CardSectionHeader(
            icon = Icons.AutoMirrored.Rounded.AddToHomeScreen,
            title = stringResource(R.string.settings_shortcuts_title),
            subtitle = stringResource(R.string.settings_shortcuts_subtitle),
        )
        OutlinedButton(
            onClick = onPinQuickRecord,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = CamNamSpacing.MinTouchTarget),
            border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.OutlineVariant),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = CamNamColors.SurfaceContainerHigh,
                contentColor = CamNamColors.OnSurface,
            ),
        ) {
            Text(
                text = stringResource(R.string.settings_shortcuts_pin_record),
                style = MaterialTheme.typography.labelLarge,
                textAlign = TextAlign.Center,
            )
        }
        if (pinSosLabelResId != null) {
            OutlinedButton(
                onClick = onPinSos,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = CamNamSpacing.MinTouchTarget),
                border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.SosCrimson),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = CamNamColors.SurfaceContainerHigh,
                    contentColor = CamNamColors.OnSurface,
                ),
            ) {
                Text(
                    text = stringResource(pinSosLabelResId),
                    style = MaterialTheme.typography.labelLarge,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Power4xActionCard(
    selectedAction: Power4xActionOption,
    onSelectAction: (Power4xActionOption) -> Unit,
    onOpenConflictGuide: () -> Unit,
) {
    val options = Power4xActionOption.entries
    CamNamCard {
        CardSectionHeader(
            icon = Icons.Rounded.PowerSettingsNew,
            title = stringResource(R.string.settings_power4x_title),
            subtitle = stringResource(R.string.settings_power4x_subtitle),
        )
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier.fillMaxWidth(),
        ) {
            options.forEachIndexed { index, option ->
                val labelRes = when (option) {
                    Power4xActionOption.STEALTH_RECORD -> R.string.settings_power4x_stealth
                    Power4xActionOption.SOS -> R.string.settings_power4x_sos
                    Power4xActionOption.OFF -> R.string.settings_power4x_off
                }
                SegmentedButton(
                    selected = selectedAction == option,
                    onClick = { onSelectAction(option) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                    colors = camNamSegmentedButtonColors(),
                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                ) {
                    Text(
                        text = stringResource(labelRes),
                        style = MaterialTheme.typography.labelMedium,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        TextButton(
            onClick = onOpenConflictGuide,
            modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
            contentPadding = PaddingValues(horizontal = CamNamSpacing.Xs, vertical = CamNamSpacing.Sm),
        ) {
            Text(
                text = stringResource(R.string.settings_power4x_conflict_guide),
                style = MaterialTheme.typography.labelLarge,
                color = CamNamColors.Primary,
            )
            Spacer(modifier = Modifier.size(CamNamSpacing.Xs))
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                contentDescription = null,
                tint = CamNamColors.Primary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun VaultSecurityCard(
    biometricEnabled: Boolean,
    biometricCapability: BiometricCapability,
    awaitingVerification: Boolean,
    onOpenChangeVaultPin: () -> Unit,
    onToggleBiometric: (Boolean) -> Unit,
) {
    CamNamCard {
        CardSectionHeader(
            icon = Icons.Rounded.Lock,
            title = stringResource(R.string.settings_vault_title),
            subtitle = null,
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                .clickable(onClick = onOpenChangeVaultPin)
                .heightIn(min = CamNamSpacing.MinTouchTarget)
                .padding(vertical = CamNamSpacing.Sm),
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_vault_change_pin),
                    style = MaterialTheme.typography.bodyLarge,
                    color = CamNamColors.OnSurface,
                )
                Text(
                    text = stringResource(R.string.settings_vault_change_pin_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = CamNamColors.OnSurfaceVariant,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = CamNamColors.OnSurfaceVariant,
            )
        }

        HorizontalDivider(color = CamNamColors.OutlineVariant)

        val biometricSubtitle = when (biometricCapability) {
            BiometricCapability.AVAILABLE -> stringResource(R.string.settings_vault_biometric_desc_available)
            BiometricCapability.NONE_ENROLLED -> stringResource(R.string.settings_vault_biometric_desc_none_enrolled)
            BiometricCapability.UNAVAILABLE -> stringResource(R.string.settings_vault_biometric_desc_unavailable)
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = CamNamSpacing.MinTouchTarget)
                .padding(vertical = CamNamSpacing.Sm),
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_vault_biometric_title),
                    style = MaterialTheme.typography.bodyLarge,
                    color = CamNamColors.OnSurface,
                )
                Text(
                    text = biometricSubtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = CamNamColors.OnSurfaceVariant,
                )
            }
            Switch(
                checked = biometricEnabled,
                enabled = !awaitingVerification,
                onCheckedChange = onToggleBiometric,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = CamNamColors.SurfaceBase,
                    checkedTrackColor = CamNamColors.Primary,
                    uncheckedThumbColor = CamNamColors.OnSurfaceVariant,
                    uncheckedTrackColor = CamNamColors.SurfaceContainerHighest,
                ),
            )
        }

        HorizontalDivider(color = CamNamColors.OutlineVariant)

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = CamNamSpacing.Xs),
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = Icons.Rounded.Timer,
                contentDescription = null,
                tint = CamNamColors.OnSurfaceDisabled,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(18.dp),
            )
            Text(
                text = stringResource(R.string.settings_vault_autolock_info),
                style = MaterialTheme.typography.bodySmall,
                color = CamNamColors.OnSurfaceVariant,
            )
        }
    }
}

@Composable
private fun AboutOfflineVerificationCard(
    isDirectFlavor: Boolean,
    licenseBadgeState: LicenseBadgeState,
    licenseTierCode: String,
    diagnosticCount: Int,
    onOpenLicenseActivation: () -> Unit,
    onOpenDiagnostics: () -> Unit,
) {
    val apiLevel = remember { CompatLayer.currentSdkInt() }
    val flavorLabel = remember(isDirectFlavor) {
        SettingsPolicy.resolveFlavorLabel(isDirectFlavor)
    }

    CamNamCard {
        CardSectionHeader(
            icon = Icons.Rounded.VerifiedUser,
            title = stringResource(R.string.settings_about_title),
            subtitle = null,
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                .clickable(onClick = onOpenLicenseActivation)
                .heightIn(min = CamNamSpacing.MinTouchTarget)
                .padding(vertical = CamNamSpacing.Sm),
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.settings_about_license_label),
                style = MaterialTheme.typography.bodyLarge,
                color = CamNamColors.OnSurface,
                modifier = Modifier.weight(1f),
            )
            val isVerified = licenseBadgeState == LicenseBadgeState.VERIFIED
            Surface(
                color = if (isVerified) {
                    CamNamColors.StatusReadyContainer
                } else {
                    CamNamColors.SurfaceContainerHighest
                },
                shape = MaterialTheme.shapes.small,
                border = BorderStroke(
                    width = CamNamSpacing.CardBorderWidth,
                    color = if (isVerified) CamNamColors.StatusReady else CamNamColors.OutlineVariant,
                ),
            ) {
                Row(
                    modifier = Modifier.padding(
                        horizontal = CamNamSpacing.Sm,
                        vertical = CamNamSpacing.Xs,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (isVerified) {
                            stringResource(R.string.status_verified)
                        } else {
                            stringResource(R.string.settings_about_license_basic)
                        },
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = if (isVerified) CamNamColors.StatusReady else CamNamColors.OnSurfaceVariant,
                    )
                    if (isVerified && licenseTierCode.isNotBlank()) {
                        LtrIsolated {
                            Text(
                                text = licenseTierCode,
                                style = CamNamTextStyles.MonoCode,
                                color = CamNamColors.StatusReady,
                            )
                        }
                    }
                }
            }
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = CamNamColors.OnSurfaceVariant,
            )
        }

        // 0% Internet Verification Box (StatusReadyContainer)
        Surface(
            color = CamNamColors.StatusReadyContainer,
            shape = MaterialTheme.shapes.medium,
            border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.StatusReady),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(CamNamSpacing.Md),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            ) {
                Text(
                    text = stringResource(R.string.settings_about_zero_internet_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = CamNamColors.StatusReady,
                )
                Text(
                    text = stringResource(R.string.settings_about_zero_internet_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = CamNamColors.OnSurface,
                )
                SettingsPolicy.STRIPPED_INTERNET_PERMISSIONS.forEach { permission ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = CamNamColors.StatusReady,
                            modifier = Modifier
                                .padding(top = 2.dp)
                                .size(18.dp),
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            LtrIsolated {
                                Text(
                                    text = permission,
                                    style = CamNamTextStyles.MonoCode,
                                    color = CamNamColors.OnSurface,
                                )
                            }
                            Text(
                                text = stringResource(R.string.settings_about_stripped_from_manifest),
                                style = MaterialTheme.typography.labelSmall,
                                color = CamNamColors.StatusReady,
                            )
                        }
                    }
                }
            }
        }

        // LTR Build Metadata
        Surface(
            color = CamNamColors.SurfaceContainerLow,
            shape = MaterialTheme.shapes.small,
            border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.OutlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(CamNamSpacing.Md),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
            ) {
                BuildMetadataRow(
                    label = stringResource(R.string.settings_about_build_version),
                    value = BuildConfig.VERSION_NAME,
                )
                BuildMetadataRow(
                    label = stringResource(R.string.settings_about_build_flavor),
                    value = flavorLabel,
                )
                BuildMetadataRow(
                    label = stringResource(R.string.settings_about_build_api),
                    value = "API $apiLevel",
                )
            }
        }

        HorizontalDivider(color = CamNamColors.OutlineVariant)

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                .clickable(onClick = onOpenDiagnostics)
                .heightIn(min = CamNamSpacing.MinTouchTarget)
                .padding(vertical = CamNamSpacing.Sm),
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.settings_diagnostics_title),
                style = MaterialTheme.typography.bodyLarge,
                color = CamNamColors.OnSurface,
                modifier = Modifier.weight(1f),
            )
            Surface(
                color = if (diagnosticCount > 0) {
                    CamNamColors.StatusWarningContainer
                } else {
                    CamNamColors.SurfaceContainerHighest
                },
                shape = MaterialTheme.shapes.small,
                border = BorderStroke(
                    width = CamNamSpacing.CardBorderWidth,
                    color = if (diagnosticCount > 0) {
                        CamNamColors.StatusWarning
                    } else {
                        CamNamColors.OutlineVariant
                    },
                ),
            ) {
                Text(
                    text = pluralStringResource(
                        R.plurals.settings_diagnostics_count,
                        diagnosticCount,
                        diagnosticCount,
                    ),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = if (diagnosticCount > 0) {
                        CamNamColors.OnStatusWarningContainer
                    } else {
                        CamNamColors.OnSurfaceVariant
                    },
                    modifier = Modifier.padding(
                        horizontal = CamNamSpacing.Sm,
                        vertical = CamNamSpacing.Xs,
                    ),
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = CamNamColors.OnSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OfflineDiagnosticsDialog(
    entries: List<FieldDiagnosticEntry>,
    onCopy: () -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = CamNamShapes.Dialog,
        containerColor = CamNamColors.SurfaceContainerHigh,
        titleContentColor = CamNamColors.OnSurface,
        textContentColor = CamNamColors.OnSurfaceVariant,
        title = {
            Text(
                text = stringResource(R.string.settings_diagnostics_dialog_title),
                style = MaterialTheme.typography.titleLarge,
                color = CamNamColors.OnSurface,
            )
        },
        text = {
            if (entries.isEmpty()) {
                Text(
                    text = stringResource(R.string.settings_diagnostics_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = CamNamColors.OnSurfaceVariant,
                )
            } else {
                LtrIsolated {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
                    ) {
                        entries.forEach { entry ->
                            Surface(
                                color = CamNamColors.SurfaceContainerLow,
                                shape = MaterialTheme.shapes.small,
                                border = BorderStroke(
                                    CamNamSpacing.CardBorderWidth,
                                    CamNamColors.OutlineVariant,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(CamNamSpacing.Sm),
                                    verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                                ) {
                                    Text(
                                        text = "${FieldDiagnosticPolicy.formatTimestampUtc(entry.timestampEpochMs)} • ${entry.severity.name} • ${entry.tag}",
                                        style = CamNamTextStyles.MonoCode.tabularNumbers(),
                                        color = CamNamColors.StatusWarning,
                                    )
                                    val headline = if (entry.message.isNotBlank()) {
                                        "${entry.exceptionClass}: ${entry.message}"
                                    } else {
                                        entry.exceptionClass
                                    }
                                    Text(
                                        text = headline,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = CamNamColors.OnSurface,
                                    )
                                    if (entry.stackSummary.isNotBlank()) {
                                        Text(
                                            text = entry.stackSummary,
                                            style = CamNamTextStyles.MonoCode,
                                            color = CamNamColors.OnSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
            ) {
                if (entries.isNotEmpty()) {
                    TextButton(
                        onClick = onCopy,
                        modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    ) {
                        Text(
                            text = stringResource(R.string.action_copy),
                            style = MaterialTheme.typography.labelLarge,
                            color = CamNamColors.Primary,
                        )
                    }
                    TextButton(
                        onClick = onClear,
                        modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    ) {
                        Text(
                            text = stringResource(R.string.settings_diagnostics_clear),
                            style = MaterialTheme.typography.labelLarge,
                            color = CamNamColors.SosCrimson,
                        )
                    }
                }
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                ) {
                    Text(
                        text = stringResource(R.string.action_close),
                        style = MaterialTheme.typography.labelLarge,
                        color = CamNamColors.OnSurface,
                    )
                }
            }
        },
    )
}

@Composable
private fun BuildMetadataRow(
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = CamNamColors.OnSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        LtrIsolated {
            Text(
                text = value,
                style = CamNamTextStyles.MonoCode.tabularNumbers(),
                color = CamNamColors.OnSurface,
            )
        }
    }
}

@Composable
private fun CardSectionHeader(
    icon: ImageVector,
    title: String,
    subtitle: String?,
) {
    Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = CamNamColors.Primary,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = CamNamColors.OnSurface,
            )
        }
        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = CamNamColors.OnSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun camNamSegmentedButtonColors() = SegmentedButtonDefaults.colors(
    activeContainerColor = CamNamColors.PrimaryContainer,
    activeContentColor = CamNamColors.OnSurface,
    activeBorderColor = CamNamColors.Primary,
    inactiveContainerColor = CamNamColors.SurfaceContainerHigh,
    inactiveContentColor = CamNamColors.OnSurfaceVariant,
    inactiveBorderColor = CamNamColors.OutlineVariant,
)
