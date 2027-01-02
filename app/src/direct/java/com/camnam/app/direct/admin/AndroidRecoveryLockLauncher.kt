package com.camnam.app.direct.admin

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.camnam.app.R
import com.camnam.app.compat.BalCompat
import com.camnam.app.compat.BalStartMode
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.gateway.DeviceAdminResult
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Platform port isolating Android NotificationManager / FSI PendingIntent creation so
 * [AndroidRecoveryLockLauncher] is 100% deterministically JVM unit-testable.
 */
interface RecoveryOverlayPlatformPort {
    fun postFullScreenRecoveryNotification(
        recoveryContact: String,
        recoveryMessage: String,
    ): Boolean

    fun cancelRecoveryNotification()
}

@Singleton
class AndroidRecoveryOverlayPlatformPort @Inject constructor(
    @ApplicationContext private val context: Context,
) : RecoveryOverlayPlatformPort {

    override fun postFullScreenRecoveryNotification(
        recoveryContact: String,
        recoveryMessage: String,
    ): Boolean {
        val localizedContext = com.camnam.app.compat.LocaleCompat.wrapContextForLocale(context)
        NotificationCompatExt.ensureChannel(
            context = context,
            channelId = CHANNEL_ID,
            name = localizedContext.getString(R.string.notif_channel_recovery_lock_name),
            description = localizedContext.getString(R.string.notif_channel_recovery_lock_desc),
            importance = NotificationManager.IMPORTANCE_HIGH,
            silent = false,
            lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC,
        )

        // Strictly primitive String extras ONLY — zero nested Intent extras (Android 16 compliance).
        val launchIntent = Intent(context, RecoveryLockActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP,
            )
            putExtra(RecoveryLockActivity.EXTRA_RECOVERY_CONTACT, recoveryContact)
            putExtra(RecoveryLockActivity.EXTRA_RECOVERY_MESSAGE, recoveryMessage)
        }

        val contentPendingIntent = NotificationCompatExt.createContentActivityPendingIntent(
            context = context,
            requestCode = REQUEST_CODE_RECOVERY_CONTENT,
            intent = launchIntent,
            mode = BalStartMode.ALLOW_IF_VISIBLE,
        )

        val contentText = if (recoveryContact.isNotBlank()) {
            localizedContext.getString(R.string.notif_recovery_lock_text_contact, recoveryContact)
        } else {
            localizedContext.getString(R.string.recovery_lock_notice)
        }

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_neutral_shield)
            .setContentTitle(localizedContext.getString(R.string.recovery_lock_title))
            .setContentText(contentText)
            .setContentIntent(contentPendingIntent)
            .setOngoing(true)
            .setAutoCancel(false)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

        if (NotificationCompatExt.canUseFullScreenIntent(context)) {
            val fsiPendingIntent = BalCompat.createImmutableActivityPendingIntent(
                context = context,
                requestCode = REQUEST_CODE_RECOVERY_FSI,
                intent = launchIntent,
                mode = BalStartMode.ALLOWED,
            )
            builder.setFullScreenIntent(fsiPendingIntent, true)
        }
        val notification = builder.build()

        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return runCatching {
            manager.notify(NotificationCompatExt.NotificationIds.RECOVERY_LOCK_FSI, notification)
            true
        }.getOrDefault(false)
    }

    override fun cancelRecoveryNotification() {
        NotificationCompatExt.cancelNotification(
            context = context,
            notificationId = NotificationCompatExt.NotificationIds.RECOVERY_LOCK_FSI,
        )
    }

    companion object {
        const val CHANNEL_ID = "camnam_recovery_lock_channel"
        private const val REQUEST_CODE_RECOVERY_FSI = 1008
        private const val REQUEST_CODE_RECOVERY_CONTENT = 2008
    }
}

/**
 * Direct-flavor [RecoveryLockLauncher] implementation (`src/direct` ONLY).
 *
 * Posts an `IMPORTANCE_HIGH` / `CATEGORY_CALL` Full-Screen Intent notification to launch
 * [RecoveryLockActivity] over the lock screen, and cancels the notification + broadcasts an
 * in-process [dismissSignal] on [dismissRecoveryOverlay].
 */
@Singleton
class AndroidRecoveryLockLauncher @Inject constructor(
    private val platformPort: RecoveryOverlayPlatformPort,
) : RecoveryLockLauncher {

    private val _dismissSignal = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val dismissSignal: SharedFlow<Unit> = _dismissSignal.asSharedFlow()

    override fun launchRecoveryOverlay(
        message: String,
        callbackNumber: String?,
    ): DeviceAdminResult {
        val rawContact = callbackNumber?.trim()?.takeIf { it.isNotEmpty() } ?: message.trim()
        val sanitizedContact = RecoveryLockPolicy.sanitizeRecoveryContact(rawContact)
        val posted = platformPort.postFullScreenRecoveryNotification(
            recoveryContact = sanitizedContact,
            recoveryMessage = message.trim(),
        )
        return if (posted) {
            DeviceAdminResult.Success
        } else {
            DeviceAdminResult.Failed("recovery_lock_notification_failed")
        }
    }

    override fun dismissRecoveryOverlay() {
        platformPort.cancelRecoveryNotification()
        _dismissSignal.tryEmit(Unit)
    }
}
