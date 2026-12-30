package com.camnam.app.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.camnam.app.R
import com.camnam.app.ui.components.BiometricCapability
import com.camnam.app.ui.components.CamNamNumericKeypad
import com.camnam.app.ui.components.PinDotIndicatorRow
import com.camnam.app.ui.components.SecureFlagEffect
import com.camnam.app.ui.components.findFragmentActivity
import com.camnam.app.ui.components.rememberBiometricVerificationLauncher
import com.camnam.app.ui.theme.CamNamCard
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamShapes
import com.camnam.app.ui.theme.CamNamSpacing
import com.camnam.app.ui.theme.tabularNumbers

/**
 * `S03` — Vault PIN & Biometric Setup (`docs/UI_UX_SPEC.md §3 S03`).
 *
 * Protected by reference-counted [SecureFlagEffect], custom LTR 6-digit numeric keypad
 * (zero IME logging), 2-step confirmation with shake/error feedback, and lifecycle-safe
 * `BiometricPrompt` verification before saving `biometricEnabled = true`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultPinSetupScreen(
    viewModel: VaultPinSetupViewModel,
    showBackButton: Boolean,
    applyTopInset: Boolean = true,
    onBack: () -> Unit,
    onCompleted: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SecureFlagEffect(enabled = true)

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val view = LocalView.current
    val context = LocalContext.current
    val activity = view.context.findFragmentActivity() ?: context.findFragmentActivity()

    val verifyBiometricLauncher = rememberBiometricVerificationLauncher(
        activity = activity,
        onResult = viewModel::onCurrentBiometricVerified,
    )
    val enrollBiometricLauncher = rememberBiometricVerificationLauncher(
        activity = activity,
        onResult = viewModel::onBiometricEnrollmentResult,
    )

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshBiometricCapability()
    }

    LaunchedEffect(uiState.isCompleted) {
        if (uiState.isCompleted) {
            onCompleted()
        }
    }

    val canStepBackInternally = uiState.step == VaultPinSetupStep.CONFIRM_PIN ||
        uiState.step == VaultPinSetupStep.BIOMETRIC_ENROLLMENT
    BackHandler(enabled = uiState.isBusy) {
        // Prevent cancelling PBKDF2 hashing / DataStore write mid-save.
    }
    BackHandler(enabled = !uiState.isBusy && canStepBackInternally) {
        viewModel.stepBackFromConfirmOrBiometric()
    }

    val biometricPromptTitle = stringResource(R.string.pin_biometric_prompt_title)
    val biometricPromptSubtitle = stringResource(R.string.pin_biometric_prompt_subtitle)
    val biometricPromptNegative = stringResource(R.string.action_cancel)

    val verifyBiometricTitle = stringResource(R.string.pin_verify_biometric_title)
    val verifyBiometricSubtitle = stringResource(R.string.pin_verify_biometric_subtitle)
    val verifyBiometricNegative = stringResource(R.string.pin_use_pin_instead)

    val scaffoldInsets = if (applyTopInset) {
        WindowInsets.safeDrawing
    } else {
        WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
    }
    val topBarInsets = if (applyTopInset) {
        WindowInsets.statusBars.union(WindowInsets.displayCutout)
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
                title = {
                    Text(
                        text = stringResource(
                            if (uiState.isChangeFlow) {
                                R.string.pin_setup_title_change
                            } else {
                                R.string.screen_title_pin_setup
                            },
                        ),
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    if (showBackButton || canStepBackInternally) {
                        IconButton(
                            enabled = !uiState.isBusy,
                            onClick = {
                                if (!uiState.isBusy && !viewModel.stepBackFromConfirmOrBiometric()) {
                                    onBack()
                                }
                            },
                            modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = stringResource(R.string.action_back),
                            )
                        }
                    }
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

            if (uiState.isInitializing) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator(color = CamNamColors.Primary)
                }
                return@BoxWithConstraints
            }

            if (uiState.initFailed) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = horizontalPadding, vertical = CamNamSpacing.Xl),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    PinErrorBanner(
                        error = VaultPinError.STORAGE_ERROR,
                        lockoutRemainingSec = 0,
                    )
                    Spacer(modifier = Modifier.height(CamNamSpacing.Lg))
                    Button(
                        onClick = viewModel::retryInitialization,
                        shape = CamNamShapes.HeroButton,
                        modifier = Modifier.heightIn(min = CamNamSpacing.PrimaryCtaMinHeight),
                    ) {
                        Text(
                            text = stringResource(R.string.action_retry),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
                return@BoxWithConstraints
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = horizontalPadding, vertical = CamNamSpacing.Xl),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xl),
            ) {
                val stepTitle = when (uiState.step) {
                    VaultPinSetupStep.VERIFY_CURRENT -> R.string.pin_step_verify_current
                    VaultPinSetupStep.CREATE_PIN -> R.string.pin_step_create
                    VaultPinSetupStep.CONFIRM_PIN -> R.string.pin_step_confirm
                    VaultPinSetupStep.BIOMETRIC_ENROLLMENT -> R.string.pin_step_biometric
                }

                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    tint = CamNamColors.Primary,
                    modifier = Modifier.size(40.dp),
                )

                Text(
                    text = stringResource(stepTitle),
                    style = MaterialTheme.typography.headlineMedium,
                    color = CamNamColors.OnSurface,
                    textAlign = TextAlign.Center,
                )

                when (uiState.step) {
                    VaultPinSetupStep.VERIFY_CURRENT,
                    VaultPinSetupStep.CREATE_PIN,
                    VaultPinSetupStep.CONFIRM_PIN,
                    -> {
                        PinDotIndicatorRow(
                            enteredLength = uiState.enteredLength,
                            pinLength = VaultPinSetupViewModel.PIN_LENGTH,
                            isError = uiState.error != null,
                            shakeTrigger = uiState.shakeTrigger,
                        )

                        PinErrorBanner(
                            error = uiState.error,
                            lockoutRemainingSec = uiState.verifyLockoutRemainingSec,
                        )

                        // Mandatory offline no-recovery warning card
                        CamNamCard(
                            containerColor = CamNamColors.SimulationContainer,
                            contentColor = CamNamColors.OnSimulationContainer,
                            borderColor = CamNamColors.SimulationAmber,
                        ) {
                            Row(
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Warning,
                                    contentDescription = null,
                                    tint = CamNamColors.SimulationAmber,
                                    modifier = Modifier.size(20.dp),
                                )
                                Text(
                                    text = stringResource(R.string.pin_offline_warning),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = CamNamColors.OnSimulationContainer,
                                )
                            }
                        }

                        if (uiState.isBusy) {
                            CircularProgressIndicator(
                                color = CamNamColors.Primary,
                                modifier = Modifier.size(28.dp),
                            )
                        }

                        CamNamNumericKeypad(
                            onDigitClick = viewModel::onDigitEntered,
                            onBackspaceClick = viewModel::onBackspace,
                            enabled = !uiState.isBusy && uiState.verifyLockoutRemainingSec == 0,
                            canBackspace = uiState.enteredLength > 0,
                        )

                        if (uiState.step == VaultPinSetupStep.VERIFY_CURRENT &&
                            uiState.canVerifyCurrentWithBiometric &&
                            activity != null
                        ) {
                            TextButton(
                                enabled = !uiState.isBusy && uiState.verifyLockoutRemainingSec == 0,
                                onClick = {
                                    verifyBiometricLauncher.launch(
                                        title = verifyBiometricTitle,
                                        subtitle = verifyBiometricSubtitle,
                                        negativeButtonText = verifyBiometricNegative,
                                    )
                                },
                                modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Fingerprint,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
                                Text(
                                    text = stringResource(R.string.pin_verify_with_biometric),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }
                    }

                    VaultPinSetupStep.BIOMETRIC_ENROLLMENT -> {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = CamNamShapes.Card,
                            color = CamNamColors.StatusReadyContainer,
                            contentColor = CamNamColors.OnStatusReadyContainer,
                            border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.StatusReady),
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
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = null,
                                    tint = CamNamColors.StatusReady,
                                    modifier = Modifier.size(24.dp),
                                )
                                Text(
                                    text = stringResource(R.string.pin_confirmed_badge),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = CamNamColors.OnStatusReadyContainer,
                                )
                            }
                        }

                        BiometricEnrollmentCard(
                            capability = uiState.biometricCapability,
                            enabled = uiState.biometricEnabled,
                            isBusy = uiState.isBusy,
                            onToggleRequested = { wantEnabled ->
                                if (!wantEnabled) {
                                    viewModel.onBiometricToggleChanged(false)
                                } else if (activity != null &&
                                    uiState.biometricCapability == BiometricCapability.AVAILABLE
                                ) {
                                    enrollBiometricLauncher.launch(
                                        title = biometricPromptTitle,
                                        subtitle = biometricPromptSubtitle,
                                        negativeButtonText = biometricPromptNegative,
                                    )
                                }
                            },
                        )

                        PinErrorBanner(
                            error = uiState.error,
                            lockoutRemainingSec = 0,
                        )

                        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))

                        Button(
                            onClick = viewModel::saveAndFinish,
                            enabled = !uiState.isBusy,
                            shape = CamNamShapes.HeroButton,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = CamNamColors.Primary,
                                contentColor = CamNamColors.OnPrimary,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = CamNamSpacing.StickyCtaMinHeight),
                        ) {
                            if (uiState.isBusy) {
                                CircularProgressIndicator(
                                    color = CamNamColors.OnPrimary,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
                            }
                            Text(
                                text = stringResource(
                                    if (uiState.isChangeFlow) {
                                        R.string.pin_save_cta
                                    } else {
                                        R.string.pin_finish_setup_cta
                                    },
                                ),
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BiometricEnrollmentCard(
    capability: BiometricCapability,
    enabled: Boolean,
    isBusy: Boolean,
    onToggleRequested: (Boolean) -> Unit,
) {
    val isAvailable = capability == BiometricCapability.AVAILABLE
    val helperRes = when (capability) {
        BiometricCapability.AVAILABLE -> R.string.pin_biometric_helper_available
        BiometricCapability.NONE_ENROLLED -> R.string.pin_biometric_helper_none_enrolled
        BiometricCapability.UNAVAILABLE -> R.string.pin_biometric_helper_unavailable
    }

    CamNamCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = CamNamSpacing.MinTouchTarget),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
        ) {
            Icon(
                imageVector = Icons.Rounded.Fingerprint,
                contentDescription = null,
                tint = if (isAvailable) CamNamColors.Primary else CamNamColors.OnSurfaceDisabled,
                modifier = Modifier.size(28.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
            ) {
                Text(
                    text = stringResource(R.string.pin_biometric_switch_label),
                    style = MaterialTheme.typography.titleMedium,
                    color = if (isAvailable) CamNamColors.OnSurface else CamNamColors.OnSurfaceDisabled,
                )
                Text(
                    text = stringResource(helperRes),
                    style = MaterialTheme.typography.bodyMedium,
                    color = CamNamColors.OnSurfaceVariant,
                )
            }
            if (isAvailable) {
                Switch(
                    checked = enabled,
                    onCheckedChange = onToggleRequested,
                    enabled = !isBusy,
                )
            }
        }
    }
}

@Composable
private fun PinErrorBanner(
    error: VaultPinError?,
    lockoutRemainingSec: Int,
) {
    if (error == null) return
    val text = when (error) {
        VaultPinError.CURRENT_PIN_INCORRECT -> stringResource(R.string.pin_error_current_incorrect)
        VaultPinError.CURRENT_PIN_LOCKED_OUT -> stringResource(
            R.string.pin_error_locked_out,
            String.format(java.util.Locale.US, "%d", lockoutRemainingSec),
        )
        VaultPinError.PIN_TOO_PREDICTABLE -> stringResource(R.string.pin_error_too_predictable)
        VaultPinError.CONFIRMATION_MISMATCH -> stringResource(R.string.pin_error_mismatch)
        VaultPinError.BIOMETRIC_FAILED -> stringResource(R.string.pin_error_biometric_failed)
        VaultPinError.STORAGE_ERROR -> stringResource(R.string.pin_error_storage)
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = CamNamShapes.Card,
        color = CamNamColors.StatusErrorContainer,
        contentColor = CamNamColors.OnStatusErrorContainer,
        border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.StatusError),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(CamNamSpacing.Md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            Icon(
                imageVector = Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = CamNamColors.StatusError,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = text,
                style = if (error == VaultPinError.CURRENT_PIN_LOCKED_OUT) {
                    MaterialTheme.typography.bodyMedium.tabularNumbers()
                } else {
                    MaterialTheme.typography.bodyMedium
                },
                color = CamNamColors.OnStatusErrorContainer,
            )
        }
    }
}
