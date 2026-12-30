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
) : CallDispatchGateway {

    @Inject
    constructor(
        simulationSmsDecorator: SimulationSmsDecorator,
        callPlacer: PlatformCallPlacer,
        configPreferencesRepo: ConfigPreferencesRepo,
    ) : this(
        simulationSmsDecorator = simulationSmsDecorator,
        callPlacer = callPlacer,
        isSpeakerphoneEnabled = readSpeakerphonePreference(configPreferencesRepo),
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
            return CallDispatchResult.Failed("invalid_phone_number")
        }
        val sanitizedNumber = SmsRateLimiter.normalizeRecipient(phoneNumber)
        if (sanitizedNumber.isEmpty()) {
            return CallDispatchResult.Failed("invalid_phone_number")
        }

        val speakerphone = enableSpeakerphone ?: try {
            isSpeakerphoneEnabled()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            true
        }

        return simulationSmsDecorator.executeOrSimulateCall(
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
    }

    companion object {
        private fun readSpeakerphonePreference(
            configPreferencesRepo: ConfigPreferencesRepo,
        ): suspend () -> Boolean = {
            configPreferencesRepo.current().sosSpeakerphoneEnabled
        }
    }
}
