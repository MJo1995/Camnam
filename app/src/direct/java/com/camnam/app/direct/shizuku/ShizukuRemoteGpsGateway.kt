package com.camnam.app.direct.shizuku

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Process
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.camnam.app.compat.CompatLayer
import com.camnam.app.gateway.RemoteGpsGateway
import com.camnam.app.gateway.RemoteGpsResult
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper

/**
 * Narrow platform port abstracting `WRITE_SECURE_SETTINGS` and Shizuku binder calls
 * so [ShizukuRemoteGpsGateway] can be unit-tested exhaustively on JVM without binder IPC.
 */
interface RemoteGpsPlatformPort {
    fun isLocationCurrentlyEnabled(): Boolean
    fun hasWriteSecureSettingsPermission(): Boolean
    fun enableLocationViaSecureSettings(): Boolean
    fun isShizukuBinderAlive(): Boolean
    fun isShizukuPreV11(): Boolean
    fun hasShizukuPermission(): Boolean
    fun enableLocationViaShizuku(): Boolean
}

@Singleton
class AndroidRemoteGpsPlatformPort @Inject constructor(
    @ApplicationContext private val appContext: Context,
) : RemoteGpsPlatformPort {

    override fun isLocationCurrentlyEnabled(): Boolean =
        CompatLayer.isLocationEnabled(appContext)

    override fun hasWriteSecureSettingsPermission(): Boolean = try {
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.WRITE_SECURE_SETTINGS,
        ) == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    override fun enableLocationViaSecureSettings(): Boolean = try {
        Settings.Secure.putInt(
            appContext.contentResolver,
            LOCATION_MODE_KEY,
            LOCATION_MODE_HIGH_ACCURACY,
        )
        // `Settings.Secure.LOCATION_MODE` is deprecated since API 28; verify actual OS state.
        isLocationCurrentlyEnabled()
    } catch (_: Throwable) {
        false
    }

    override fun isShizukuBinderAlive(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    override fun isShizukuPreV11(): Boolean = try {
        Shizuku.isPreV11()
    } catch (_: Throwable) {
        true
    }

    override fun hasShizukuPermission(): Boolean = try {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    override fun enableLocationViaShizuku(): Boolean = try {
        val rawBinder = SystemServiceHelper.getSystemService(Context.LOCATION_SERVICE)
            ?: return false
        val wrappedBinder = ShizukuBinderWrapper(rawBinder)
        val stubClass = Class.forName("android.location.ILocationManager\$Stub")
        val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
        val locationService = asInterface.invoke(null, wrappedBinder) ?: return false
        val userId = Process.myUid() / PER_USER_RANGE
        val method = locationService.javaClass.getMethod(
            "setLocationEnabledForUser",
            Boolean::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        method.invoke(locationService, true, userId)
        isLocationCurrentlyEnabled()
    } catch (_: Throwable) {
        false
    }

    companion object {
        private const val LOCATION_MODE_KEY = "location_mode"
        private const val LOCATION_MODE_HIGH_ACCURACY = 3
        private const val PER_USER_RANGE = 100_000
    }
}

/**
 * Direct-flavor optional remote GPS enabler (`src/direct` only).
 *
 * Gracefully degrades whenever Shizuku is uninstalled, stopped, pre-v11, denied, or throws
 * any binder/security/linkage error — NEVER crashes the emergency pipeline.
 */
@Singleton
class ShizukuRemoteGpsGateway @Inject constructor(
    private val platformPort: RemoteGpsPlatformPort,
) : RemoteGpsGateway {

    override fun isAvailable(): Boolean = try {
        platformPort.hasWriteSecureSettingsPermission() || isShizukuReady()
    } catch (_: Throwable) {
        false
    }

    override suspend fun ensureLocationEnabled(): RemoteGpsResult {
        return try {
            if (platformPort.isLocationCurrentlyEnabled()) {
                return RemoteGpsResult.AlreadyEnabled
            }
            val hasSecureSettings = platformPort.hasWriteSecureSettingsPermission()
            if (hasSecureSettings && platformPort.enableLocationViaSecureSettings()) {
                return RemoteGpsResult.Enabled
            }
            if (isShizukuReady()) {
                return if (platformPort.enableLocationViaShizuku()) {
                    RemoteGpsResult.Enabled
                } else {
                    RemoteGpsResult.Failed("Shizuku location toggle failed")
                }
            }
            if (hasSecureSettings) {
                RemoteGpsResult.Failed("WRITE_SECURE_SETTINGS location toggle failed")
            } else {
                RemoteGpsResult.PermissionUnavailable
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            RemoteGpsResult.PermissionUnavailable
        }
    }

    private fun isShizukuReady(): Boolean =
        platformPort.isShizukuBinderAlive() &&
            !platformPort.isShizukuPreV11() &&
            platformPort.hasShizukuPermission()
}
