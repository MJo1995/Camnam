package com.camnam.app.direct.admin

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.SimulationCategory
import com.camnam.app.data.SimulationLogStore
import com.camnam.app.direct.sms.SimulationSmsDecorator
import com.camnam.app.gateway.DeviceAdminGateway
import com.camnam.app.gateway.DeviceAdminResult
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Clean launcher contract bridging [DirectDeviceAdminGateway] to `RecoveryLockActivity`
 * (wired in `T-37` Phase 4).
 */
interface RecoveryLockLauncher {
    fun launchRecoveryOverlay(
        message: String,
        callbackNumber: String?,
    ): DeviceAdminResult

    fun dismissRecoveryOverlay() = Unit
}

@Singleton
class UnwiredRecoveryLockLauncher @Inject constructor() : RecoveryLockLauncher {
    override fun launchRecoveryOverlay(
        message: String,
        callbackNumber: String?,
    ): DeviceAdminResult = DeviceAdminResult.Failed("recovery_lock_activity_unwired")
}

/**
 * Minimal DevicePolicyManager port enabling deterministic JVM unit testing.
 */
interface DevicePolicyPort {
    fun isAdminActive(): Boolean
    fun lockNow()
    fun createActivateAdminIntent(explanation: String): Intent? = null
    fun removeActiveAdmin(): Boolean = false
}

@Singleton
class AndroidDevicePolicyPort @Inject constructor(
    @ApplicationContext private val context: Context,
) : DevicePolicyPort {
    private val adminComponent by lazy {
        ComponentName(context, CamNamDeviceAdminReceiver::class.java)
    }

    private val policyManager: DevicePolicyManager?
        get() = context.getSystemService(DevicePolicyManager::class.java)

    override fun isAdminActive(): Boolean {
        val manager = policyManager ?: return false
        return runCatching { manager.isAdminActive(adminComponent) }.getOrDefault(false)
    }

    override fun lockNow() {
        val manager = policyManager ?: throw IllegalStateException("DevicePolicyManager unavailable")
        manager.lockNow()
    }

    override fun createActivateAdminIntent(explanation: String): Intent =
        Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent)
            putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, explanation)
        }

    override fun removeActiveAdmin(): Boolean {
        val manager = policyManager ?: return false
        return runCatching {
            if (manager.isAdminActive(adminComponent)) {
                manager.removeActiveAdmin(adminComponent)
            }
            true
        }.getOrDefault(false)
    }
}

/**
 * Direct-flavor [DeviceAdminGateway] implementation (`src/direct` only).
 *
 * Guarantees:
 * - Live `isAdminActive()` query on every call (no stale cache).
 * - `lockDeviceNow()` and `launchRecoveryOverlay()` check Safe Simulation Mode FIRST (fail-closed)
 *   and log to [SimulationLogStore] without locking or launching overlays.
 * - `lockNow()` wrapped in `SecurityException` / `RuntimeException` safety.
 * - `captureIntruderPhoto()` delegates to [IntruderPhotoCapture], skipping cleanly whenever
 *   `StealthRecord` holds the camera.
 */
@Singleton
class DirectDeviceAdminGateway internal constructor(
    private val devicePolicyPort: DevicePolicyPort,
    private val recoveryLockLauncher: RecoveryLockLauncher,
    private val intruderPhotoCapture: IntruderPhotoCapture,
    private val simulationLogStore: SimulationLogStore,
    private val isSimulationEnabled: suspend () -> Boolean,
) : DeviceAdminGateway {

    @Inject
    constructor(
        devicePolicyPort: DevicePolicyPort,
        recoveryLockLauncher: RecoveryLockLauncher,
        intruderPhotoCapture: IntruderPhotoCapture,
        simulationLogStore: SimulationLogStore,
        configPreferencesRepo: ConfigPreferencesRepo,
        safetyCoordinatorProvider: Provider<SafetyCoordinator>,
    ) : this(
        devicePolicyPort = devicePolicyPort,
        recoveryLockLauncher = recoveryLockLauncher,
        intruderPhotoCapture = intruderPhotoCapture,
        simulationLogStore = simulationLogStore,
        isSimulationEnabled = SimulationSmsDecorator.buildFailSafePredicate(
            readLiveFlag = { safetyCoordinatorProvider.get().snapshot.value.telemetry.safeSimulationEnabled },
            readPersistedFlag = { configPreferencesRepo.current().safeSimulationModeEnabled },
        ),
    )

    override fun isAdminActive(): Boolean =
        runCatching { devicePolicyPort.isAdminActive() }.getOrDefault(false)

    override suspend fun lockDeviceNow(): DeviceAdminResult {
        if (isSimulationEnabled()) {
            simulationLogStore.append(
                category = SimulationCategory.LOCK,
                message = "DevicePolicyManager.lockNow() intercepted",
            )
            return DeviceAdminResult.Simulated
        }
        if (!isAdminActive()) {
            return DeviceAdminResult.NotActive
        }
        return try {
            devicePolicyPort.lockNow()
            DeviceAdminResult.Success
        } catch (se: SecurityException) {
            DeviceAdminResult.Failed(se.message ?: "device_admin_security_exception")
        } catch (re: RuntimeException) {
            DeviceAdminResult.Failed(re.message ?: "device_admin_lock_failed")
        }
    }

    override suspend fun launchRecoveryOverlay(
        message: String,
        callbackNumber: String?,
    ): DeviceAdminResult {
        if (isSimulationEnabled()) {
            simulationLogStore.append(
                category = SimulationCategory.LOCK,
                target = callbackNumber?.takeIf { it.isNotBlank() },
                message = "Recovery lock overlay: $message",
            )
            return DeviceAdminResult.Simulated
        }
        return try {
            recoveryLockLauncher.launchRecoveryOverlay(
                message = message,
                callbackNumber = callbackNumber,
            )
        } catch (re: RuntimeException) {
            DeviceAdminResult.Failed(re.message ?: "recovery_overlay_launch_failed")
        }
    }

    override suspend fun captureIntruderPhoto(sessionId: String): DeviceAdminResult {
        return when (val outcome = intruderPhotoCapture.captureAndEncrypt(sessionId = sessionId)) {
            is IntruderCaptureOutcome.Captured -> DeviceAdminResult.Success
            IntruderCaptureOutcome.SkippedRecordingActive ->
                DeviceAdminResult.Failed("camera_held_by_stealth_record")
            is IntruderCaptureOutcome.Failed -> DeviceAdminResult.Failed(outcome.reason)
        }
    }

    override fun dismissRecoveryOverlay() {
        runCatching { recoveryLockLauncher.dismissRecoveryOverlay() }
    }

    override suspend fun abortIntruderCapture(sessionId: String?) {
        intruderPhotoCapture.abortActiveCaptureAndAwait(sessionId)
    }

    override fun createActivateAdminIntent(explanation: String): Intent? =
        runCatching { devicePolicyPort.createActivateAdminIntent(explanation) }.getOrNull()

    override fun removeAdmin(): Boolean =
        runCatching { devicePolicyPort.removeActiveAdmin() }.getOrDefault(false)
}
