package com.camnam.app.direct.call

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.DiagnosticSeverity
import com.camnam.app.data.FieldDiagnosticStore
import com.camnam.app.direct.sms.SimulationSmsDecorator
import com.camnam.app.direct.sms.SmsRateLimiter
import com.camnam.app.gateway.CallDispatchGateway
import com.camnam.app.gateway.CallDispatchResult
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * Platform call placement port enabling deterministic JVM unit testing of Safe Simulation
 * interception, missing `CALL_PHONE`, speakerphone extras, and `SecurityException` safety.
 */
interface PlatformCallPlacer {
    fun hasCallPhonePermission(): Boolean
    fun placeDirectCall(phoneNumber: String, speakerphoneEnabled: Boolean): CallDispatchResult
    fun openDialer(phoneNumber: String): CallDispatchResult
}

@Singleton
class AndroidPlatformCallPlacer @Inject constructor(
    @ApplicationContext private val context: Context,
) : PlatformCallPlacer {

    override fun hasCallPhonePermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CALL_PHONE,
        ) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    override fun placeDirectCall(phoneNumber: String, speakerphoneEnabled: Boolean): CallDispatchResult {
        val telUri = Uri.fromParts("tel", phoneNumber, null)
        val telecomManager = context.getSystemService(TelecomManager::class.java)
        return try {
            if (telecomManager != null) {
                val hasTelephony = runCatching {
                    context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
                }.getOrDefault(true)
                if (!hasTelephony) {
                    return CallDispatchResult.Failed("telephony_feature_unavailable")
                }
                if (ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.READ_PHONE_STATE,
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    val accounts = runCatching { telecomManager.callCapablePhoneAccounts }.getOrNull()
                    if (accounts != null && accounts.isEmpty()) {
                        return CallDispatchResult.Failed("no_callable_phone_account")
                    }
                }
                // Delegate speakerphone lifecycle directly to TelecomManager so global AudioManager
                // state is never mutated or leaked after the call ends.
                val extras = Bundle().apply {
                    putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, speakerphoneEnabled)
                }
                telecomManager.placeCall(telUri, extras)
                CallDispatchResult.Initiated
            } else {
                val intent = Intent(Intent.ACTION_CALL, telUri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (intent.resolveActivity(context.packageManager) == null) {
                    return CallDispatchResult.Failed("call_activity_unavailable")
                }
                context.startActivity(intent)
                CallDispatchResult.Initiated
            }
        } catch (se: SecurityException) {
            CallDispatchResult.Failed(se.message ?: "call_phone_security_exception")
        } catch (anfe: ActivityNotFoundException) {
            CallDispatchResult.Failed(anfe.message ?: "call_activity_unavailable")
        } catch (re: RuntimeException) {
            CallDispatchResult.Failed(re.message ?: "call_dispatch_runtime_error")
        }
    }

    override fun openDialer(phoneNumber: String): CallDispatchResult {
        val telUri = Uri.fromParts("tel", phoneNumber, null)
        val intent = Intent(Intent.ACTION_DIAL, telUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            if (intent.resolveActivity(context.packageManager) == null) {
                return CallDispatchResult.Failed("dialer_unavailable")
            }
            context.startActivity(intent)
            CallDispatchResult.DialerOpened
        } catch (anfe: ActivityNotFoundException) {
            CallDispatchResult.Failed(anfe.message ?: "dialer_unavailable")
        } catch (re: RuntimeException) {
            CallDispatchResult.Failed(re.message ?: "dialer_runtime_error")
        }
    }
}

/**
 * Direct-flavor emergency call gateway (`src/direct` only).
 *
 * Guarantees:
 * - 100% of outbound call attempts route through [SimulationSmsDecorator.executeOrSimulateCall]
 *   FIRST before touching `TelecomManager` or `Intent.ACTION_CALL`.
 * - Missing `CALL_PHONE` degrades cleanly to `DialerOpened` on explicit user tap, or
 *   `Failed("call_phone_permission_missing")` on automated triggers.
 * - Speakerphone preference is passed via `TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE`
 *   with ZERO `AudioManager` mutation/leak.
 */
@Singleton
class DirectCallDispatchGateway internal constructor(
    private val simulationSmsDecorator: SimulationSmsDecorator,
    private val callPlacer: PlatformCallPlacer,
    private val isSpeakerphoneEnabled: suspend () -> Boolean,
    private val onDiagnosticError: (tag: String, Throwable) -> Unit = { _, _ -> },
) : CallDispatchGateway {

    @Inject
    constructor(
        simulationSmsDecorator: SimulationSmsDecorator,
        callPlacer: PlatformCallPlacer,
        configPreferencesRepo: ConfigPreferencesRepo,
        fieldDiagnosticStore: FieldDiagnosticStore,
    ) : this(
        simulationSmsDecorator = simulationSmsDecorator,
        callPlacer = callPlacer,
        isSpeakerphoneEnabled = readSpeakerphonePreference(configPreferencesRepo),
        onDiagnosticError = { tag, throwable ->
            fieldDiagnosticStore.recordAsync(
                severity = DiagnosticSeverity.ENGINE_ERROR,
                tag = tag,
                throwable = throwable,
            )
        },
    )

    override suspend fun placeEmergencyCall(
        phoneNumber: String,
        isUserInitiatedTap: Boolean,
    ): CallDispatchResult = placeEmergencyCall(
        phoneNumber = phoneNumber,
        isUserInitiatedTap = isUserInitiatedTap,
        enableSpeakerphone = null,
    )

    override suspend fun placeEmergencyCall(
        phoneNumber: String,
        isUserInitiatedTap: Boolean,
        enableSpeakerphone: Boolean?,
    ): CallDispatchResult {
        if (phoneNumber.contains('*') || phoneNumber.contains('#')) {
            val failed = CallDispatchResult.Failed("invalid_phone_number")
            recordCallFailure(failed.reason)
            return failed
        }
        val sanitizedNumber = SmsRateLimiter.normalizeRecipient(phoneNumber)
        if (sanitizedNumber.isEmpty()) {
            val failed = CallDispatchResult.Failed("invalid_phone_number")
            recordCallFailure(failed.reason)
            return failed
        }

        val speakerphone = enableSpeakerphone ?: try {
            isSpeakerphoneEnabled()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            onDiagnosticError(TAG_AUTO_CALL, t)
            true
        }

        val result = simulationSmsDecorator.executeOrSimulateCall(
            phoneNumber = sanitizedNumber,
            speakerphoneEnabled = speakerphone,
        ) {
            if (!callPlacer.hasCallPhonePermission()) {
                return@executeOrSimulateCall if (isUserInitiatedTap) {
                    callPlacer.openDialer(sanitizedNumber)
                } else {
                    CallDispatchResult.Failed("call_phone_permission_missing")
                }
            }
            val placed = callPlacer.placeDirectCall(
                phoneNumber = sanitizedNumber,
                speakerphoneEnabled = speakerphone,
            )
            if (placed is CallDispatchResult.Failed &&
                isUserInitiatedTap &&
                placed.reason.contains("security", ignoreCase = true)
            ) {
                callPlacer.openDialer(sanitizedNumber)
            } else {
                placed
            }
        }
        if (result is CallDispatchResult.Failed) {
            recordCallFailure(result.reason)
        }
        return result
    }

    private fun recordCallFailure(reason: String) {
        onDiagnosticError(TAG_AUTO_CALL, IllegalStateException("call_failed:$reason"))
    }

    companion object {
        const val TAG_AUTO_CALL = "AUTO_CALL"

        private fun readSpeakerphonePreference(
            configPreferencesRepo: ConfigPreferencesRepo,
        ): suspend () -> Boolean = {
            configPreferencesRepo.current().sosSpeakerphoneEnabled
        }
    }
}
