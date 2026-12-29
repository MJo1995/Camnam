package com.camnam.app.compat

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle

/**
 * Explicit Background Activity Launch (BAL) opt-in modes mapped across Android 14–16.
 */
enum class BalStartMode {
    ALLOWED,
    ALLOW_IF_VISIBLE,
    DENIED,
}

/**
 * Android 14–16 Background Activity Launch (BAL) & Safer Intents helper.
 * Always produces immutable PendingIntents (`FLAG_IMMUTABLE`) and rejects nested `Intent`
 * extras to comply with Android 16 Intent Redirection protections.
 */
object BalCompat {

    fun createActivityLaunchOptions(
        mode: BalStartMode = BalStartMode.ALLOW_IF_VISIBLE,
    ): ActivityOptions {
        val options = ActivityOptions.makeBasic()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            val platformMode = when (mode) {
                BalStartMode.ALLOWED -> ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
                BalStartMode.ALLOW_IF_VISIBLE -> ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE
                BalStartMode.DENIED -> ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_DENIED
            }
            options.setPendingIntentBackgroundActivityStartMode(platformMode)
            options.setPendingIntentCreatorBackgroundActivityStartMode(platformMode)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            @Suppress("DEPRECATION")
            val platformMode = when (mode) {
                BalStartMode.ALLOWED,
                BalStartMode.ALLOW_IF_VISIBLE,
                -> ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED

                BalStartMode.DENIED -> ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_DENIED
            }
            options.setPendingIntentBackgroundActivityStartMode(platformMode)
            options.setPendingIntentCreatorBackgroundActivityStartMode(platformMode)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            val platformMode = when (mode) {
                BalStartMode.ALLOWED,
                BalStartMode.ALLOW_IF_VISIBLE,
                -> ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED

                BalStartMode.DENIED -> ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_DENIED
            }
            options.setPendingIntentBackgroundActivityStartMode(platformMode)
        }
        return options
    }

    fun createActivityLaunchOptionsBundle(
        mode: BalStartMode = BalStartMode.ALLOW_IF_VISIBLE,
    ): Bundle = createActivityLaunchOptions(mode).toBundle()

    /**
     * Guards against Android 16 Intent Redirection by ensuring no nested [Intent] or
     * [PendingIntent] parcelables are embedded inside [intent] extras.
     */
    fun assertNoNestedIntentExtras(intent: Intent) {
        val extras = intent.extras ?: return
        for (key in extras.keySet()) {
            @Suppress("DEPRECATION")
            val value = extras.get(key)
            require(value !is Intent && value !is PendingIntent) {
                "Nested Intent/PendingIntent extra '$key' is forbidden (Android 16 Intent Redirection policy)"
            }
        }
    }

    fun createImmutableActivityPendingIntent(
        context: Context,
        requestCode: Int,
        intent: Intent,
        mode: BalStartMode = BalStartMode.ALLOW_IF_VISIBLE,
        extraFlags: Int = PendingIntent.FLAG_UPDATE_CURRENT,
    ): PendingIntent {
        assertNoNestedIntentExtras(intent)
        val flags = extraFlags or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            flags,
            createActivityLaunchOptionsBundle(mode),
        )
    }

    fun createImmutableBroadcastPendingIntent(
        context: Context,
        requestCode: Int,
        intent: Intent,
        extraFlags: Int = PendingIntent.FLAG_UPDATE_CURRENT,
    ): PendingIntent {
        assertNoNestedIntentExtras(intent)
        val flags = extraFlags or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, requestCode, intent, flags)
    }

    fun createImmutableServicePendingIntent(
        context: Context,
        requestCode: Int,
        intent: Intent,
        extraFlags: Int = PendingIntent.FLAG_UPDATE_CURRENT,
    ): PendingIntent {
        assertNoNestedIntentExtras(intent)
        val flags = extraFlags or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getService(context, requestCode, intent, flags)
    }
}
