package com.camnam.app.ui.alarm

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.PowerOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.camnam.app.R
import com.camnam.app.compat.LocaleCompat
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.ui.components.CamNamNumericKeypad
import com.camnam.app.ui.components.PinDotIndicatorRow
import com.camnam.app.ui.components.rememberBiometricVerificationLauncher
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamShapes
import com.camnam.app.ui.theme.CamNamSpacing
import com.camnam.app.ui.theme.CamNamTheme
import com.camnam.app.ui.theme.tabularNumbers
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/**
 * Shared lock-screen Charger Unplug Alarm dismiss activity (`UI_UX_SPEC.md §4.2`).
 *
 * Security & OS invariants:
 * - Extends [FragmentActivity] to host AndroidX `BiometricPrompt` cleanly across resizability.
 * - Renders over lock screen (`setShowWhenLocked(true)`, `setTurnScreenOn(true)`), keeps screen on
 *   (`FLAG_KEEP_SCREEN_ON`), blocks screenshots/recents preview (`FLAG_SECURE`), and NEVER calls
 *   `requestDismissKeyguard`.
 * - Intercepts Predictive Back via `BackHandler(true) {}`; silences ONLY upon authenticated
 *   Biometric/PIN verification (`UiDismissChargerAlarmAuthenticated`) or P1–P4 preemption.
 */
@AndroidEntryPoint
class ChargerAlarmActivity : FragmentActivity() {

    private val viewModel: ChargerAlarmViewModel by viewModels()

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleCompat.wrapContextForLocale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SECURE,
        )
        super.onCreate(savedInstanceState)

        observeDismissTrigger()

        setContent {
            CamNamTheme {
                val state by viewModel.uiState.collectAsStateWithLifecycle()

                ChargerAlarmScreen(
                    activity = this@ChargerAlarmActivity,
                    state = state,
                    onShowPinPad = viewModel::showInlinePinPad,
                    onBiometricResult = viewModel::onBiometricResult,
                    onPinDigit = viewModel::onPinDigit,
                    onPinBackspace = viewModel::onPinBackspace,
                )
            }
        }
    }

    private fun observeDismissTrigger() {
        lifecycleScope.launch {
            viewModel.uiState.collect { state ->
                if (state.shouldFinish) {
                    dismissOverlayCleanly()
                }
            }
        }
    }

    private fun dismissOverlayCleanly() {
        NotificationCompatExt.cancelNotification(
            this,
            NotificationCompatExt.NotificationIds.CHARGER_ALARM,
        )
        NotificationCompatExt.cancelNotification(
            this,
            NotificationCompatExt.NotificationIds.ALARM_FALLBACK,
        )
        if (!isFinishing && !isDestroyed) {
            finishAndRemoveTask()
        }
    }
}

@Composable
private fun ChargerAlarmScreen(
    activity: FragmentActivity,
    state: ChargerAlarmUiState,
    onShowPinPad: () -> Unit,
    onBiometricResult: (com.camnam.app.crypto.BiometricAuthResult) -> Unit,
    onPinDigit: (Char) -> Unit,
    onPinBackspace: () -> Unit,
) {
    // Strictly block back-button dismissal; only authenticated verification or P1-P4 preemption exits.
    BackHandler(enabled = true) {}

    val biometricLauncher = rememberBiometricVerificationLauncher(
        activity = activity,
        onResult = onBiometricResult,
    )
    val biometricTitle = stringResource(R.string.charger_alarm_biometric_title)
    val biometricSubtitle = stringResource(R.string.charger_alarm_biometric_subtitle)
    val biometricNegative = stringResource(R.string.pin_use_pin_instead)

    val pulseTransition = rememberInfiniteTransition(label = "charger_alarm_pulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 700),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "charger_alarm_pulse_alpha",
    )

    val borderColor = CamNamColors.SosCrimson.copy(alpha = pulseAlpha)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(CamNamColors.SurfaceBase)
            .border(width = 3.dp, color = borderColor)
            .windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 520.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = CamNamSpacing.Xl, vertical = CamNamSpacing.Xl),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Lg, Alignment.CenterVertically),
        ) {
            // Pulsing Crimson Header Badge
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = CamNamColors.SosContainer,
                border = BorderStroke(1.5.dp, borderColor),
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Row(
                    modifier = Modifier.padding(
                        horizontal = CamNamSpacing.Lg,
                        vertical = CamNamSpacing.Sm,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PowerOff,
                        contentDescription = null,
                        tint = CamNamColors.SosCrimsonBright,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = stringResource(R.string.charger_alarm_header),
                        style = MaterialTheme.typography.labelLarge,
                        color = CamNamColors.OnSosContainer,
                    )
                }
            }

            // Volume-locked USAGE_ALARM siren indicator
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = CamNamShapes.Card,
                color = CamNamColors.SurfaceContainer,
                border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.OutlineVariant),
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(CamNamSpacing.Lg),
                    horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.VolumeUp,
                        contentDescription = null,
                        tint = CamNamColors.SosCrimsonBright,
                        modifier = Modifier.size(28.dp),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                    ) {
                        Text(
                            text = stringResource(R.string.charger_alarm_siren_indicator),
                            style = MaterialTheme.typography.titleMedium,
                            color = CamNamColors.OnSurface,
                        )
                        Text(
                            text = stringResource(R.string.charger_alarm_siren_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = CamNamColors.OnSurfaceVariant,
                        )
                    }
                }
            }

            // Primary 72dp CTA: "Verify Identity to Silence" (hidden when no biometric and PIN pad is already visible)
            if (state.canUseBiometric || !state.showPinPad) {
                Button(
                    onClick = {
                        if (state.canUseBiometric) {
                            biometricLauncher.launch(
                                title = biometricTitle,
                                subtitle = biometricSubtitle,
                                negativeButtonText = biometricNegative,
                            )
                        } else {
                            onShowPinPad()
                        }
                    },
                    enabled = !state.isVerifying,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 72.dp),
                    shape = CamNamShapes.Card,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CamNamColors.SosCrimson,
                        contentColor = CamNamColors.OnSos,
                    ),
                ) {
                    if (state.isVerifying) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp),
                            color = CamNamColors.OnSos,
                            strokeWidth = 2.5.dp,
                        )
                    } else {
                        if (state.canUseBiometric) {
                            Icon(
                                imageVector = Icons.Rounded.Fingerprint,
                                contentDescription = null,
                                modifier = Modifier
                                    .padding(end = CamNamSpacing.Sm)
                                    .size(24.dp),
                            )
                        }
                        Text(
                            text = stringResource(R.string.charger_alarm_verify_cta),
                            style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }

            if (state.canUseBiometric && !state.showPinPad) {
                TextButton(
                    onClick = onShowPinPad,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(
                        text = stringResource(R.string.pin_use_pin_instead),
                        style = MaterialTheme.typography.labelLarge,
                        color = CamNamColors.Primary,
                    )
                }
            }

            if (state.showPinPad || !state.canUseBiometric) {
                Spacer(modifier = Modifier.height(CamNamSpacing.Xs))

                Text(
                    text = stringResource(R.string.charger_alarm_pin_prompt),
                    style = MaterialTheme.typography.bodyLarge,
                    color = CamNamColors.OnSurfaceVariant,
                    textAlign = TextAlign.Center,
                )

                PinDotIndicatorRow(
                    enteredLength = state.enteredPinLength,
                    pinLength = ChargerAlarmPolicy.PIN_LENGTH,
                    isError = state.error == ChargerAlarmError.INCORRECT_PIN ||
                        state.error == ChargerAlarmError.LOCKED_OUT,
                    shakeTrigger = state.shakeTrigger,
                )

                ChargerAlarmErrorBanner(state = state)

                CamNamNumericKeypad(
                    onDigitClick = onPinDigit,
                    onBackspaceClick = onPinBackspace,
                    enabled = !state.isVerifying && !state.isLockedOut && state.hasVaultPin,
                    canBackspace = state.enteredPinLength > 0,
                )
            }
        }
    }
}

@Composable
private fun ChargerAlarmErrorBanner(state: ChargerAlarmUiState) {
    val text = when (state.error) {
        ChargerAlarmError.NONE -> null
        ChargerAlarmError.INCORRECT_PIN -> stringResource(R.string.vault_pin_incorrect)
        ChargerAlarmError.LOCKED_OUT -> stringResource(
            R.string.pin_error_locked_out,
            state.lockoutRemainingSeconds,
        )
        ChargerAlarmError.BIOMETRIC_FAILED -> stringResource(R.string.pin_error_biometric_failed)
        ChargerAlarmError.PIN_NOT_CONFIGURED -> stringResource(R.string.charger_alarm_pin_missing)
    } ?: return

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = CamNamShapes.Card,
        color = CamNamColors.StatusErrorContainer,
        border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.StatusError),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = CamNamSpacing.Lg, vertical = CamNamSpacing.Md),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = text,
                style = if (state.error == ChargerAlarmError.LOCKED_OUT) {
                    MaterialTheme.typography.bodyMedium.tabularNumbers()
                } else {
                    MaterialTheme.typography.bodyMedium
                },
                color = CamNamColors.OnStatusErrorContainer,
                textAlign = TextAlign.Center,
            )
        }
    }
}
