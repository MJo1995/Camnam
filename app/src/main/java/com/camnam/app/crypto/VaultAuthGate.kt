package com.camnam.app.crypto

import android.content.Context
import android.os.SystemClock
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.camnam.app.data.SecurityPreferencesRepo
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.DefaultDispatcher
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface BiometricAuthResult {
    data object Succeeded : BiometricAuthResult
    data object FallbackToPin : BiometricAuthResult
    data class Failed(val errorCode: Int, val message: String) : BiometricAuthResult
}

/**
 * Interactive authentication gate for the encrypted vault.
 *
 * Enforces:
 * - Primary factor: `BiometricPrompt` (`BIOMETRIC_STRONG or BIOMETRIC_WEAK`).
 * - Fallback factor: 6-digit ASCII PIN verified in constant time via [PinHasher] on [defaultDispatcher].
 * - Auto-lock on app background (`ProcessLifecycleOwner` `ON_STOP`) OR reactively after 2 minutes
 *   of inactivity via a resettable timer coroutine on [scope].
 */
@Singleton
class VaultAuthGate internal constructor(
    private val securityPreferencesRepo: SecurityPreferencesRepo,
    private val pinHasher: PinHasher,
    private val scope: CoroutineScope,
    private val defaultDispatcher: CoroutineDispatcher,
    private val clockElapsedMs: () -> Long,
) {
    @Inject
    constructor(
        securityPreferencesRepo: SecurityPreferencesRepo,
        pinHasher: PinHasher,
        @ApplicationScope scope: CoroutineScope,
        @DefaultDispatcher defaultDispatcher: CoroutineDispatcher,
    ) : this(
        securityPreferencesRepo = securityPreferencesRepo,
        pinHasher = pinHasher,
        scope = scope,
        defaultDispatcher = defaultDispatcher,
        clockElapsedMs = SystemClock::elapsedRealtime,
    )

    private val lifecycleAttached = AtomicBoolean(false)
    private val stateLock = Any()
    private var authGeneration: Long = 0L
    private var lastActivityElapsedMs: Long = 0L
    private var inactivityTimerJob: Job? = null

    private val _isUnlocked = MutableStateFlow(false)
    val isUnlocked: StateFlow<Boolean> = _isUnlocked.asStateFlow()

    /**
     * Registers a process-level lifecycle observer so moving the app to background (`ON_STOP`)
     * immediately re-locks the vault session.
     */
    fun attachProcessLifecycle() {
        if (!lifecycleAttached.compareAndSet(false, true)) return
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStop(owner: LifecycleOwner) {
                    onProcessBackgrounded()
                }
            },
        )
    }

    internal fun onProcessBackgrounded() {
        lockNow()
    }

    /**
     * Checks whether the current vault session is unlocked and within the 2-minute inactivity window.
     * Automatically transitions to locked if the timeout has elapsed.
     */
    fun isSessionValid(): Boolean = synchronized(stateLock) {
        if (!_isUnlocked.value) return false
        val elapsed = clockElapsedMs() - lastActivityElapsedMs
        if (elapsed >= INACTIVITY_TIMEOUT_MS) {
            lockLocked()
            return false
        }
        true
    }

    /**
     * Extends the 2-minute inactivity timeout when the user interacts with an unlocked vault screen.
     */
    fun touchActivity(): Boolean = synchronized(stateLock) {
        if (!isSessionValid()) return false
        lastActivityElapsedMs = clockElapsedMs()
        scheduleInactivityAutoLockLocked()
        true
    }

    fun lockNow() {
        synchronized(stateLock) {
            lockLocked()
        }
    }

    fun currentAuthGeneration(): Long = synchronized(stateLock) { authGeneration }

    suspend fun hasPinConfigured(): Boolean = securityPreferencesRepo.current().hasVaultPin

    /**
     * Validates and stores a 6-digit ASCII vault PIN hash (PBKDF2-HMAC-SHA256, 210,000 iterations).
     */
    suspend fun configureVaultPin(pin: String) {
        require(pin.length == REQUIRED_PIN_LENGTH && pin.all { it in '0'..'9' }) {
            "Vault PIN must be exactly $REQUIRED_PIN_LENGTH ASCII digits"
        }
        val hashed = withContext(defaultDispatcher) {
            pinHasher.hash(pin)
        }
        securityPreferencesRepo.saveVaultPinHash(hashed)
    }

    /**
     * Verifies [candidatePin] against the stored PBKDF2 hash in constant time and unlocks on match
     * only if no `lockNow()` / `ON_STOP` intervened while PBKDF2 ran.
     */
    suspend fun verifyPinAndUnlock(candidatePin: String): Boolean {
        val genBefore = currentAuthGeneration()
        val prefs = securityPreferencesRepo.current()
        if (!prefs.hasVaultPin) return false
        val matches = withContext(defaultDispatcher) {
            pinHasher.verify(
                candidatePin = candidatePin,
                expectedHashBase64 = prefs.vaultPinHashB64,
                saltBase64 = prefs.vaultPinSaltB64,
                iterations = prefs.vaultPinIterations,
            )
        }
        return if (matches) markUnlockedIfGenerationMatches(genBefore) else false
    }

    /**
     * Verifies [candidatePinChars] without creating immutable JVM `String` copies.
     * Caller owns zeroing [candidatePinChars] after completion.
     * Returns `true` only when the hash matched AND no `lockNow()` / `ON_STOP` intervened.
     */
    suspend fun verifyPinAndUnlock(candidatePinChars: CharArray): Boolean {
        val genBefore = currentAuthGeneration()
        val prefs = securityPreferencesRepo.current()
        if (!prefs.hasVaultPin) return false
        val matches = withContext(defaultDispatcher) {
            pinHasher.verify(
                candidatePinChars = candidatePinChars,
                expectedHashBase64 = prefs.vaultPinHashB64,
                saltBase64 = prefs.vaultPinSaltB64,
                iterations = prefs.vaultPinIterations,
            )
        }
        return if (matches) markUnlockedIfGenerationMatches(genBefore) else false
    }

    fun canAuthenticateBiometric(context: Context): Boolean {
        val status = BiometricManager.from(context).canAuthenticate(ALLOWED_BIOMETRIC_AUTHENTICATORS)
        return status == BiometricManager.BIOMETRIC_SUCCESS
    }

    /**
     * Creates a [BiometricPrompt] bound to [activity] that unlocks this [VaultAuthGate] on success.
     * Call unconditionally during Compose startup (via `rememberVaultBiometricUnlockLauncher`) so
     * surviving system prompts re-attach cleanly across rotation / Android 16 resizability.
     */
    fun createBiometricPrompt(
        activity: FragmentActivity,
        onResult: (BiometricAuthResult) -> Unit,
    ): BiometricPrompt {
        val executor = ContextCompat.getMainExecutor(activity)
        return BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    markUnlocked()
                    onResult(BiometricAuthResult.Succeeded)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                        errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                        errorCode == BiometricPrompt.ERROR_CANCELED
                    ) {
                        onResult(BiometricAuthResult.FallbackToPin)
                    } else {
                        onResult(BiometricAuthResult.Failed(errorCode, errString.toString()))
                    }
                }
            },
        )
    }

    /**
     * Presents AndroidX [BiometricPrompt] using `BIOMETRIC_STRONG or BIOMETRIC_WEAK`
     * with a PIN fallback negative button.
     */
    fun authenticateWithBiometric(
        activity: FragmentActivity,
        title: CharSequence,
        subtitle: CharSequence,
        negativeButtonText: CharSequence,
        onResult: (BiometricAuthResult) -> Unit,
    ) {
        val prompt = createBiometricPrompt(activity, onResult)
        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setNegativeButtonText(negativeButtonText)
            .setAllowedAuthenticators(ALLOWED_BIOMETRIC_AUTHENTICATORS)
            .build()
        prompt.authenticate(promptInfo)
    }

    internal fun markUnlocked() {
        synchronized(stateLock) {
            lastActivityElapsedMs = clockElapsedMs()
            _isUnlocked.value = true
            scheduleInactivityAutoLockLocked()
        }
    }

    private fun markUnlockedIfGenerationMatches(expectedGeneration: Long): Boolean = synchronized(stateLock) {
        if (authGeneration != expectedGeneration) return false
        lastActivityElapsedMs = clockElapsedMs()
        _isUnlocked.value = true
        scheduleInactivityAutoLockLocked()
        true
    }

    private fun scheduleInactivityAutoLockLocked() {
        inactivityTimerJob?.cancel()
        val expectedActivityMs = lastActivityElapsedMs
        inactivityTimerJob = scope.launch(defaultDispatcher) {
            delay(INACTIVITY_TIMEOUT_MS)
            synchronized(stateLock) {
                if (_isUnlocked.value && lastActivityElapsedMs == expectedActivityMs) {
                    authGeneration += 1L
                    _isUnlocked.value = false
                    lastActivityElapsedMs = 0L
                    inactivityTimerJob = null
                }
            }
        }
    }

    private fun lockLocked() {
        authGeneration += 1L
        inactivityTimerJob?.cancel()
        inactivityTimerJob = null
        _isUnlocked.value = false
        lastActivityElapsedMs = 0L
    }

    companion object {
        const val REQUIRED_PIN_LENGTH = 6
        const val INACTIVITY_TIMEOUT_MS = 120_000L // 2 minutes
        const val ALLOWED_BIOMETRIC_AUTHENTICATORS =
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.BIOMETRIC_WEAK
    }
}
