package com.camnam.app.ui.components

import android.content.Context
import android.content.ContextWrapper
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.fragment.app.FragmentActivity
import java.util.WeakHashMap

/**
 * Pure-Kotlin reference counter managing shared `FLAG_SECURE` ownership across overlapping
 * Compose routes/dialogs so exiting one secure screen never drops the flag while another
 * secure screen or transition frame is still active.
 */
internal class SecureFlagRefCounter<K : Any> {
    private data class Entry(
        var refCount: Int,
        val hadFlagInitially: Boolean,
    )

    private val entries = WeakHashMap<K, Entry>()

    @Synchronized
    fun acquire(
        target: K,
        hasFlag: (K) -> Boolean,
        addFlag: (K) -> Unit,
    ) {
        val existing = entries[target]
        if (existing == null) {
            entries[target] = Entry(
                refCount = 1,
                hadFlagInitially = hasFlag(target),
            )
            addFlag(target)
        } else {
            existing.refCount += 1
            // Re-assert flag defensively in case an external window reconfiguration cleared it.
            addFlag(target)
        }
    }

    @Synchronized
    fun release(
        target: K,
        clearFlag: (K) -> Unit,
    ) {
        val existing = entries[target] ?: return
        existing.refCount -= 1
        if (existing.refCount <= 0) {
            entries.remove(target)
            if (!existing.hadFlagInitially) {
                clearFlag(target)
            }
        }
    }

    @Synchronized
    fun activeCount(target: K): Int = entries[target]?.refCount ?: 0
}

/**
 * Thread-safe coordinator applying reference-counted `WindowManager.LayoutParams.FLAG_SECURE`
 * onto Android [Window] instances without premature clearing across adjacent secure routes.
 */
internal object SecureWindowFlagController {
    private val refCounter = SecureFlagRefCounter<Window>()

    fun acquire(window: Window) {
        refCounter.acquire(
            target = window,
            hasFlag = { w ->
                (w.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
            },
            addFlag = { w ->
                w.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            },
        )
    }

    fun release(window: Window) {
        refCounter.release(
            target = window,
            clearFlag = { w ->
                w.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            },
        )
    }
}

/**
 * Unwraps [ContextWrapper] chains (including `LocaleCompat`-wrapped contexts) safely
 * to locate the hosting [FragmentActivity] required for `Window` flags and `BiometricPrompt`.
 */
fun Context.findFragmentActivity(): FragmentActivity? {
    var current: Context? = this
    var depth = 0
    while (current != null && depth < 16) {
        if (current is FragmentActivity) return current
        val next = (current as? ContextWrapper)?.baseContext ?: return null
        if (next === current) return null
        current = next
        depth += 1
    }
    return null
}

/**
 * Applies `WindowManager.LayoutParams.FLAG_SECURE` while composed with [enabled] = `true`.
 * Supports both Activity windows and Compose Dialog / ModalBottomSheet windows via
 * [DialogWindowProvider], and uses reference counting via [SecureWindowFlagController] so
 * navigating directly between adjacent secure routes (`S05` <-> `VaultPlayer`, `S03` -> `S05`)
 * never drops protection for an unguarded frame.
 */
@Composable
fun SecureFlagEffect(enabled: Boolean = true) {
    val view = LocalView.current
    val context = LocalContext.current
    val dialogWindow = (view.parent as? DialogWindowProvider)?.window
    val activityWindow = view.context.findFragmentActivity()?.window
        ?: context.findFragmentActivity()?.window
    val windows = listOfNotNull(dialogWindow, activityWindow).distinct()

    DisposableEffect(windows, enabled) {
        if (enabled) {
            windows.forEach { SecureWindowFlagController.acquire(it) }
        }
        onDispose {
            if (enabled) {
                windows.forEach { SecureWindowFlagController.release(it) }
            }
        }
    }
}
