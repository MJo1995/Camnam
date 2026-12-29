package com.camnam.app.compat

import android.app.Activity
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.os.Build
import android.os.Bundle
import android.util.SparseArray
import java.util.Collections
import java.util.IdentityHashMap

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
     * Disables open/close transitions cleanly across Android 10–16 without calling
     * deprecated API 34+ `overridePendingTransition`.
     */
    fun disableActivityTransitions(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN, 0, 0)
            activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            activity.overridePendingTransition(0, 0)
        }
    }

    /**
     * Guards against Android 16 Intent Redirection by recursively ensuring no nested [Intent],
     * [PendingIntent], [IntentSender], selector, or [ClipData] intent parcelables are embedded.
     */
    fun assertNoNestedIntentExtras(intent: Intent) {
        require(intent.selector == null) {
            "Intent selector is forbidden (Android 16 Intent Redirection policy)"
        }
        intent.clipData?.let(::inspectClipDataForNestedIntents)
        val extras = intent.extras ?: return
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        inspectBundleForNestedIntents(extras, visited)
    }

    private fun inspectClipDataForNestedIntents(clipData: ClipData) {
        for (i in 0 until clipData.itemCount) {
            require(clipData.getItemAt(i).intent == null) {
                "Nested ClipData Intent is forbidden (Android 16 Intent Redirection policy)"
            }
        }
    }

    private fun inspectBundleForNestedIntents(
        bundle: Bundle,
        visited: MutableSet<Any>,
    ) {
        if (!visited.add(bundle)) return
        for (key in bundle.keySet()) {
            @Suppress("DEPRECATION")
            val value = bundle.get(key) ?: continue
            inspectValueForNestedIntents(key, value, visited)
        }
    }

    private fun inspectValueForNestedIntents(
        key: String,
        value: Any,
        visited: MutableSet<Any>,
    ) {
        require(value !is Intent && value !is PendingIntent && value !is IntentSender) {
            "Nested Intent/PendingIntent/IntentSender extra '$key' is forbidden (Android 16 Intent Redirection policy)"
        }
        when (value) {
            is Bundle -> inspectBundleForNestedIntents(value, visited)
            is ClipData -> inspectClipDataForNestedIntents(value)
            is SparseArray<*> -> {
                if (!visited.add(value)) return
                for (i in 0 until value.size()) {
                    val element = value.valueAt(i)
                    if (element != null) {
                        inspectValueForNestedIntents(key, element, visited)
                    }
                }
            }
            is Array<*> -> {
                if (!visited.add(value)) return
                for (element in value) {
                    if (element != null) {
                        inspectValueForNestedIntents(key, element, visited)
                    }
                }
            }
            is Iterable<*> -> {
                if (!visited.add(value)) return
                for (element in value) {
                    if (element != null) {
                        inspectValueForNestedIntents(key, element, visited)
                    }
                }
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
        require((extraFlags and PendingIntent.FLAG_MUTABLE) == 0) {
            "PendingIntent.FLAG_MUTABLE is forbidden"
        }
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
        require((extraFlags and PendingIntent.FLAG_MUTABLE) == 0) {
            "PendingIntent.FLAG_MUTABLE is forbidden"
        }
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
        require((extraFlags and PendingIntent.FLAG_MUTABLE) == 0) {
            "PendingIntent.FLAG_MUTABLE is forbidden"
        }
        val flags = extraFlags or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getService(context, requestCode, intent, flags)
    }
}
