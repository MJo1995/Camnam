package com.camnam.app.direct.admin

import com.camnam.app.crypto.VaultCryptoEngine
import com.camnam.app.crypto.VaultKeyProvider
import com.camnam.app.crypto.WrappedDek
import com.camnam.app.data.SimulationCategory
import com.camnam.app.data.SimulationLogStore
import com.camnam.app.data.VaultRepository
import com.camnam.app.gateway.DeviceAdminResult
import com.google.crypto.tink.Aead
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DirectDeviceAdminGatewayTest {

    @Test
    fun liveIsAdminActiveAndLockDeviceNowRespectSimulationNotActiveAndSecurityException() = runTest {
        val tempDir = Files.createTempDirectory("camnam-admin-gw-").toFile()
        try {
            val policyPort = FakeDevicePolicyPort(active = false)
            val simStore = SimulationLogStore()
            var simEnabled = true
            var launcherCalls = 0
            val launcher = object : RecoveryLockLauncher {
                override fun launchRecoveryOverlay(message: String, callbackNumber: String?): DeviceAdminResult {
                    launcherCalls++
                    return DeviceAdminResult.Success
                }
            }
            val capture = buildIntruderCapture(tempDir, StandardTestDispatcher(testScheduler)) { false }
            val gateway = DirectDeviceAdminGateway(
                devicePolicyPort = policyPort,
                recoveryLockLauncher = launcher,
                intruderPhotoCapture = capture,
                simulationLogStore = simStore,
                isSimulationEnabled = { simEnabled },
            )

            // Live admin check reflects toggling immediately.
            assertFalse(gateway.isAdminActive())
            policyPort.active = true
            assertTrue(gateway.isAdminActive())

            // Safe Simulation blocks lockNow() and recovery overlay completely.
            assertEquals(DeviceAdminResult.Simulated, gateway.lockDeviceNow())
            assertEquals(DeviceAdminResult.Simulated, gateway.launchRecoveryOverlay("Call +2010", "+2010"))
            assertEquals(0, policyPort.lockCalls)
            assertEquals(0, launcherCalls)
            assertEquals(2, simStore.entries.value.size)
            assertTrue(simStore.entries.value.all { it.category == SimulationCategory.LOCK })

            // Live mode: NotActive returns NotActive.
            simEnabled = false
            policyPort.active = false
            assertEquals(DeviceAdminResult.NotActive, gateway.lockDeviceNow())

            // Live mode: Active invokes lockNow() and delegates recovery overlay.
            policyPort.active = true
            assertEquals(DeviceAdminResult.Success, gateway.lockDeviceNow())
            assertEquals(1, policyPort.lockCalls)
            assertEquals(DeviceAdminResult.Success, gateway.launchRecoveryOverlay("Lost phone", "+2010"))
            assertEquals(1, launcherCalls)

            // Live mode: SecurityException caught cleanly.
            policyPort.throwOnLock = SecurityException("revoked")
            assertTrue(gateway.lockDeviceNow() is DeviceAdminResult.Failed)

            // Capture intruder photo delegates cleanly (Success when idle, Failed when recording active).
            assertEquals(DeviceAdminResult.Success, gateway.captureIntruderPhoto("sess-1"))
            val busyCapture = buildIntruderCapture(tempDir, StandardTestDispatcher(testScheduler)) { true }
            val busyGateway = DirectDeviceAdminGateway(policyPort, launcher, busyCapture, simStore) { false }
            assertEquals(
                DeviceAdminResult.Failed("camera_held_by_stealth_record"),
                busyGateway.captureIntruderPhoto("sess-2"),
            )

            // Unwired launcher and throwing launcher return Failed cleanly.
            assertEquals(
                DeviceAdminResult.Failed("recovery_lock_activity_unwired"),
                UnwiredRecoveryLockLauncher().launchRecoveryOverlay("msg", null),
            )
            val throwingLauncher = object : RecoveryLockLauncher {
                override fun launchRecoveryOverlay(message: String, callbackNumber: String?): DeviceAdminResult {
                    throw IllegalStateException("overlay crashed")
                }
            }
            val throwGw = DirectDeviceAdminGateway(policyPort, throwingLauncher, capture, simStore) { false }
            assertTrue(throwGw.launchRecoveryOverlay("msg", "+2010") is DeviceAdminResult.Failed)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun buildIntruderCapture(
        filesDir: File,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        isRecording: () -> Boolean,
    ): IntruderPhotoCapture {
        val keyProvider = InMemoryKeyProvider()
        val crypto = VaultCryptoEngine(keyProvider)
        val repo = VaultRepository(filesDir, { TestAead }, crypto, keyProvider, dispatcher)
        val camera = object : IntruderCameraPort {
            override fun hasCameraPermission(): Boolean = true
            override suspend fun captureFrontJpegBytes(timeoutMs: Long): ByteArray = byteArrayOf(1, 2, 3, 4)
        }
        return IntruderPhotoCapture(camera, repo, crypto, isRecording, dispatcher) { 1_000L }
    }

    private class FakeDevicePolicyPort(
        var active: Boolean,
        var throwOnLock: RuntimeException? = null,
    ) : DevicePolicyPort {
        var lockCalls = 0
        override fun isAdminActive(): Boolean = active
        override fun lockNow() {
            throwOnLock?.let { throw it }
            lockCalls++
        }
    }

    private class InMemoryKeyProvider : VaultKeyProvider {
        private val kek = ByteArray(32).also { SecureRandom().nextBytes(it) }
        override fun hasVaultKek(): Boolean = true
        override fun wrapDek(dek: ByteArray): WrappedDek {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(kek, "AES"), GCMParameterSpec(128, iv))
            return WrappedDek(iv, c.doFinal(dek))
        }
        override fun unwrapDek(iv: ByteArray, wrappedDekWithTag: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(kek, "AES"), GCMParameterSpec(128, iv))
            return c.doFinal(wrappedDekWithTag)
        }
        override fun destroyVaultKek() = Unit
    }

    private object TestAead : Aead {
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray?): ByteArray = plaintext.copyOf()
        override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray?): ByteArray = ciphertext.copyOf()
    }
}
