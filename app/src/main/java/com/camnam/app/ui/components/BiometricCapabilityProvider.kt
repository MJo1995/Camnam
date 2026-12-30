package com.camnam.app.ui.components

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.camnam.app.crypto.BiometricAuthResult
import com.camnam.app.crypto.VaultAuthGate
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coarse biometric availability reported to `S03`, `S05`, and `S12`.
 */
enum class BiometricCapability {
    AVAILABLE,
    NONE_ENROLLED,
    UNAVAILABLE,
}

/**
 * Pure interface abstracting `BiometricManager.canAuthenticate(...)` so ViewModels remain
 * deterministically JVM unit-testable.
 */
interface BiometricCapabilityProvider {
    fun checkCapability(): BiometricCapability
}

@Singleton
class AndroidBiometricCapabilityProvider @Inject constructor(
    @ApplicationContext private val context: Context,
) : BiometricCapabilityProvider {
    override fun checkCapability(): BiometricCapability {
        return when (
            BiometricManager.from(context)
                .canAuthenticate(VaultAuthGate.ALLOWED_BIOMETRIC_AUTHENTICATORS)
        ) {
            BiometricManager.BIOMETRIC_SUCCESS -> BiometricCapability.AVAILABLE
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> BiometricCapability.NONE_ENROLLED
            else -> BiometricCapability.UNAVAILABLE
        }
    }
}

/**
 * Lifecycle-safe handle launching AndroidX [BiometricPrompt] without losing callbacks
 * on rotation / Android 16 resizability and without allowing duplicate concurrent prompts.
 */
class BiometricVerificationLauncher internal constructor(
    private val prompt: BiometricPrompt?,
    private val canLaunch: () -> Boolean,
    private val onLaunchStarted: () -> Unit,
    private val onLaunchFailed: () -> Unit = {},
) {
    fun launch(
        title: CharSequence,
        subtitle: CharSequence,
        negativeButtonText: CharSequence,
    ) {
        val activePrompt = prompt ?: return
        if (!canLaunch()) return
        onLaunchStarted()
        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setNegativeButtonText(negativeButtonText)
            .setAllowedAuthenticators(VaultAuthGate.ALLOWED_BIOMETRIC_AUTHENTICATORS)
            .build()
        try {
            activePrompt.authenticate(promptInfo)
        } catch (_: Throwable) {
            onLaunchFailed()
        }
    }
}

/**
 * Unconditionally registers [BiometricPrompt] during composition of [activity] so
 * surviving system prompts cleanly deliver callbacks after configuration changes/resizing.
 * Does NOT mutate `VaultAuthGate.isUnlocked`.
 */
@Composable
fun rememberBiometricVerificationLauncher(
    activity: FragmentActivity?,
    onResult: (BiometricAuthResult) -> Unit,
): BiometricVerificationLauncher {
    val currentOnResult by rememberUpdatedState(onResult)
    var inFlight by remember { mutableStateOf(false) }

    val prompt = remember(activity) {
        if (activity == null) {
            null
        } else {
            val executor = ContextCompat.getMainExecutor(activity)
            BiometricPrompt(
                activity,
                executor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        inFlight = false
                        currentOnResult(BiometricAuthResult.Succeeded)
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        inFlight = false
                        if (errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                            errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                            errorCode == BiometricPrompt.ERROR_CANCELED
                        ) {
                            currentOnResult(BiometricAuthResult.FallbackToPin)
                        } else {
                            currentOnResult(BiometricAuthResult.Failed(errorCode, errString.toString()))
                        }
                    }
                },
            )
        }
    }

    return remember(prompt) {
        BiometricVerificationLauncher(
            prompt = prompt,
            canLaunch = { !inFlight },
            onLaunchStarted = { inFlight = true },
            onLaunchFailed = { inFlight = false },
        )
    }
}

/**
 * Unconditionally registers [BiometricPrompt] via [VaultAuthGate.createBiometricPrompt] during
 * composition so vault biometric unlock callbacks survive rotation / Android 16 resizability
 * and cannot deadlock after process kill restoration.
 */
@Composable
fun rememberVaultBiometricUnlockLauncher(
    activity: FragmentActivity?,
    vaultAuthGate: VaultAuthGate,
    onResult: (BiometricAuthResult) -> Unit,
): BiometricVerificationLauncher {
    val currentOnResult by rememberUpdatedState(onResult)
    var inFlight by remember { mutableStateOf(false) }

    val prompt = remember(activity, vaultAuthGate) {
        if (activity == null) {
            null
        } else {
            vaultAuthGate.createBiometricPrompt(activity) { result ->
                inFlight = false
                currentOnResult(result)
            }
        }
    }

    return remember(prompt) {
        BiometricVerificationLauncher(
            prompt = prompt,
            canLaunch = { !inFlight },
            onLaunchStarted = { inFlight = true },
            onLaunchFailed = { inFlight = false },
        )
    }
}
