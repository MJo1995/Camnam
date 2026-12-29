package com.camnam.app.direct.shizuku

import com.camnam.app.gateway.RemoteGpsResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuRemoteGpsGatewayTest {

    @Test
    fun alreadyEnabledSkipsSecureSettingsAndShizukuCalls() = runTest {
        val port = FakeRemoteGpsPort(locationEnabled = true)
        val gateway = ShizukuRemoteGpsGateway(port)

        assertEquals(RemoteGpsResult.AlreadyEnabled, gateway.ensureLocationEnabled())
        assertEquals(0, port.secureWriteCalls)
        assertEquals(0, port.shizukuToggleCalls)
    }

    @Test
    fun directWriteSecureSettingsHandlesSuccessAndFailure() = runTest {
        val port = FakeRemoteGpsPort(
            locationEnabled = false,
            writeSecureGranted = true,
            secureToggleResult = true,
        )
        val gateway = ShizukuRemoteGpsGateway(port)

        assertTrue(gateway.isAvailable())
        assertEquals(RemoteGpsResult.Enabled, gateway.ensureLocationEnabled())
        assertEquals(1, port.secureWriteCalls)
        assertEquals(0, port.shizukuToggleCalls)

        port.secureToggleResult = false
        assertTrue(gateway.ensureLocationEnabled() is RemoteGpsResult.Failed)

        // When secure settings fails but Shizuku IS ready, fall back to Shizuku cleanly
        port.shizukuAlive = true
        port.shizukuPreV11 = false
        port.shizukuGranted = true
        port.shizukuToggleResult = true
        assertEquals(RemoteGpsResult.Enabled, gateway.ensureLocationEnabled())
        assertEquals(1, port.shizukuToggleCalls)
    }

    @Test
    fun shizukuUnavailablePreV11OrDeniedReturnsPermissionUnavailableGracefully() = runTest {
        // Dead / uninstalled
        val port = FakeRemoteGpsPort(shizukuAlive = false, shizukuPreV11 = false, shizukuGranted = false)
        val gateway = ShizukuRemoteGpsGateway(port)
        assertFalse(gateway.isAvailable())
        assertEquals(RemoteGpsResult.PermissionUnavailable, gateway.ensureLocationEnabled())

        // Pre-v11
        port.shizukuAlive = true
        port.shizukuPreV11 = true
        port.shizukuGranted = true
        assertFalse(gateway.isAvailable())
        assertEquals(RemoteGpsResult.PermissionUnavailable, gateway.ensureLocationEnabled())

        // Alive but permission denied
        port.shizukuPreV11 = false
        port.shizukuGranted = false
        assertFalse(gateway.isAvailable())
        assertEquals(RemoteGpsResult.PermissionUnavailable, gateway.ensureLocationEnabled())
        assertEquals(0, port.shizukuToggleCalls)
    }

    @Test
    fun shizukuAliveAndGrantedTogglesLocationAndReportsFailureCleanly() = runTest {
        val port = FakeRemoteGpsPort(
            locationEnabled = false,
            writeSecureGranted = false,
            shizukuAlive = true,
            shizukuPreV11 = false,
            shizukuGranted = true,
            shizukuToggleResult = true,
        )
        val gateway = ShizukuRemoteGpsGateway(port)

        assertTrue(gateway.isAvailable())
        assertEquals(RemoteGpsResult.Enabled, gateway.ensureLocationEnabled())
        assertEquals(1, port.shizukuToggleCalls)

        port.shizukuToggleResult = false
        assertTrue(gateway.ensureLocationEnabled() is RemoteGpsResult.Failed)
    }

    @Test
    fun shizukuExceptionsAndLinkageErrorsFailSilentlyWithoutThrowing() = runTest {
        val errors: List<Throwable> = listOf(
            SecurityException("Binder denied"),
            IllegalStateException("Binder dead"),
            NoClassDefFoundError("Shizuku absent"),
        )
        for (error in errors) {
            val port = FakeRemoteGpsPort(throwOnShizuku = error)
            val gateway = ShizukuRemoteGpsGateway(port)
            assertFalse(gateway.isAvailable())
            assertEquals(RemoteGpsResult.PermissionUnavailable, gateway.ensureLocationEnabled())
        }
    }

    @Test(expected = CancellationException::class)
    fun cancellationExceptionPropagates() = runTest {
        val port = FakeRemoteGpsPort(throwOnShizuku = CancellationException("cancelled"))
        val gateway = ShizukuRemoteGpsGateway(port)
        gateway.ensureLocationEnabled()
    }

    private class FakeRemoteGpsPort(
        var locationEnabled: Boolean = false,
        var writeSecureGranted: Boolean = false,
        var secureToggleResult: Boolean = false,
        var shizukuAlive: Boolean = false,
        var shizukuPreV11: Boolean = false,
        var shizukuGranted: Boolean = false,
        var shizukuToggleResult: Boolean = false,
        var throwOnShizuku: Throwable? = null,
    ) : RemoteGpsPlatformPort {
        var secureWriteCalls = 0
        var shizukuToggleCalls = 0

        override fun isLocationCurrentlyEnabled(): Boolean = locationEnabled
        override fun hasWriteSecureSettingsPermission(): Boolean = writeSecureGranted

        override fun enableLocationViaSecureSettings(): Boolean {
            secureWriteCalls++
            return secureToggleResult
        }

        override fun isShizukuBinderAlive(): Boolean {
            throwOnShizuku?.let { throw it }
            return shizukuAlive
        }

        override fun isShizukuPreV11(): Boolean {
            throwOnShizuku?.let { throw it }
            return shizukuPreV11
        }

        override fun hasShizukuPermission(): Boolean {
            throwOnShizuku?.let { throw it }
            return shizukuGranted
        }

        override fun enableLocationViaShizuku(): Boolean {
            shizukuToggleCalls++
            throwOnShizuku?.let { throw it }
            return shizukuToggleResult
        }
    }
}
