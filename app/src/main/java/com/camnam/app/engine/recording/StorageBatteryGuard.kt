package com.camnam.app.engine.recording

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.StatFs
import com.camnam.app.compat.CompatLayer
import com.camnam.app.data.VaultRepository
import com.camnam.app.di.IoDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Recording-scoped storage and battery cutoff guard (`ARCHITECTURE.md §2.3`):
 * - Checks free storage (`< 250 MB` via `StatFs`) on start, at chunk boundaries, and every 30s.
 * - Dynamically registers `ACTION_BATTERY_CHANGED` **strictly while `StealthRecord` is active**
 *   (and unregisters immediately in `stopMonitoring()`) to catch the `<= 3%` emergency save cutoff.
 *
 * Strictly zero idle `ACTION_BATTERY_CHANGED` registration and zero idle polling.
 */
@Singleton
class StorageBatteryGuard internal constructor(
    private val availableBytesProvider: () -> Long,
    private val currentBatteryPctProvider: () -> Int? = { null },
    private val registerBatteryReceiver: ((BroadcastReceiver, IntentFilter) -> Intent?)?,
    private val unregisterBatteryReceiver: ((BroadcastReceiver) -> Unit)?,
    private val ioDispatcher: CoroutineDispatcher,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        vaultRepository: VaultRepository,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        availableBytesProvider = {
            StorageBatteryGuard.queryAvailableBytes(vaultRepository.ensureVaultStructure())
        },
        currentBatteryPctProvider = {
            val sticky = try {
                context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            } catch (_: RuntimeException) {
                null
            }
            if (sticky != null) {
                StorageBatteryGuard.computeBatteryPct(
                    level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1),
                    scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, -1),
                )
            } else {
                null
            }
        },
        registerBatteryReceiver = { receiver, filter ->
            CompatLayer.registerDynamicReceiver(
                context = context,
                receiver = receiver,
                filter = filter,
                exported = true,
            )
        },
        unregisterBatteryReceiver = { receiver ->
            try {
                context.unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {
                // Receiver already unregistered.
            }
        },
        ioDispatcher = ioDispatcher,
    )

    private val lock = Any()
    private val batteryCutoffFired = AtomicBoolean(false)
    private val lowStorageFired = AtomicBoolean(false)

    private var activeBatteryReceiver: BroadcastReceiver? = null
    private var storageCheckJob: Job? = null
    private var activeOnLowStorage: ((Long) -> Unit)? = null
    private var activeOnBatteryCutoff: ((Int) -> Unit)? = null

    fun availableBytes(): Long = availableBytesProvider()

    fun currentBatteryPct(): Int? = currentBatteryPctProvider()

    fun hasSufficientStorage(): Boolean = !isLowStorage(availableBytes())

    /**
     * Begins recording-scoped storage (30s periodic + chunk-boundary) and `ACTION_BATTERY_CHANGED`
     * monitoring. Idempotently cleans up any prior active guard before starting.
     */
    fun startMonitoring(
        scope: CoroutineScope,
        onLowStorage: (freeBytes: Long) -> Unit,
        onBatteryEmergencyCutoff: (batteryPct: Int) -> Unit,
        storagePollIntervalMs: Long = STORAGE_POLL_INTERVAL_MS,
    ) {
        stopMonitoring()

        batteryCutoffFired.set(false)
        lowStorageFired.set(false)

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
                evaluateBatteryIntent(intent)
            }
        }

        val stickyIntent: Intent?
        synchronized(lock) {
            activeOnLowStorage = onLowStorage
            activeOnBatteryCutoff = onBatteryEmergencyCutoff
            activeBatteryReceiver = receiver
            stickyIntent = registerBatteryReceiver?.invoke(
                receiver,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            )
            storageCheckJob = scope.launch(ioDispatcher) {
                while (isActive) {
                    delay(storagePollIntervalMs)
                    if (!checkStorageNow()) {
                        break
                    }
                }
            }
        }

        // Immediately evaluate sticky battery snapshot and current free storage.
        stickyIntent?.let { evaluateBatteryIntent(it) }
        checkStorageNow()
    }

    /**
     * Explicitly evaluates free storage (invoked at start, chunk roll boundaries, and every 30s).
     * Returns `true` if storage is healthy (`>= 250 MB`), `false` if cutoff triggered.
     */
    fun checkStorageNow(): Boolean {
        val freeBytes = availableBytes()
        if (isLowStorage(freeBytes)) {
            if (lowStorageFired.compareAndSet(false, true)) {
                val callback = synchronized(lock) { activeOnLowStorage }
                callback?.invoke(freeBytes)
            }
            return false
        }
        return true
    }

    /**
     * Evaluates a battery percentage reading directly (also used by JVM unit tests).
     */
    internal fun onBatteryReading(level: Int, scale: Int): Boolean {
        val pct = computeBatteryPct(level, scale) ?: return false
        if (isEmergencyBatteryCutoff(pct)) {
            if (batteryCutoffFired.compareAndSet(false, true)) {
                val callback = synchronized(lock) { activeOnBatteryCutoff }
                callback?.invoke(pct)
            }
            return true
        }
        return false
    }

    /**
     * Unregisters recording-scoped `ACTION_BATTERY_CHANGED` and cancels the 30s storage job.
     * Safe to invoke multiple times from `finally` blocks.
     */
    fun stopMonitoring() {
        val receiverToUnregister: BroadcastReceiver?
        val jobToCancel: Job?
        synchronized(lock) {
            receiverToUnregister = activeBatteryReceiver
            activeBatteryReceiver = null
            jobToCancel = storageCheckJob
            storageCheckJob = null
            activeOnLowStorage = null
            activeOnBatteryCutoff = null
        }
        jobToCancel?.cancel()
        if (receiverToUnregister != null) {
            unregisterBatteryReceiver?.invoke(receiverToUnregister)
        }
    }

    private fun evaluateBatteryIntent(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        onBatteryReading(level = level, scale = scale)
    }

    companion object {
        const val MIN_FREE_STORAGE_BYTES = 250L * 1024L * 1024L // 250 MiB
        const val EMERGENCY_BATTERY_CUTOFF_PCT = 3
        const val STORAGE_POLL_INTERVAL_MS = 30_000L

        fun computeBatteryPct(level: Int, scale: Int): Int? {
            if (level < 0 || scale <= 0) return null
            return ((level * 100L) / scale.toLong()).toInt().coerceIn(0, 100)
        }

        fun isEmergencyBatteryCutoff(batteryPct: Int): Boolean =
            batteryPct in 0..EMERGENCY_BATTERY_CUTOFF_PCT

        fun isLowStorage(freeBytes: Long): Boolean =
            freeBytes < MIN_FREE_STORAGE_BYTES

        private fun queryAvailableBytes(directory: File): Long = runCatching {
            StatFs(directory.absolutePath).availableBytes
        }.getOrDefault(0L)
    }
}
