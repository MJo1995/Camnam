package com.camnam.app.data

import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class SimulationCategory {
    SMS,
    CALL,
    REMOTE_WIPE,
    LOCK,
    ALARM,
}

data class SimulationLogEntry(
    val id: Long,
    val timestampEpochMs: Long,
    val category: SimulationCategory,
    val target: String?,
    val message: String,
) {
    val formattedLine: String
        get() {
            val tag = when (category) {
                SimulationCategory.SMS -> if (target != null) "SIMULATED SMS -> $target" else "SIMULATED SMS"
                SimulationCategory.CALL -> if (target != null) "SIMULATED CALL -> $target" else "SIMULATED CALL"
                SimulationCategory.REMOTE_WIPE -> "SIMULATED WIPE"
                SimulationCategory.LOCK -> "SIMULATED LOCK"
                SimulationCategory.ALARM -> "SIMULATED ALARM"
            }
            return "[$tag] $message"
        }
}

/**
 * Pure-Kotlin bounded log store capturing intercepted outbound SMS, calls,
 * and RemoteWipe executions when Safe Simulation Mode is enabled.
 */
@Singleton
class SimulationLogStore internal constructor(
    private val clockEpochMs: () -> Long,
) {
    @Inject
    constructor() : this(clockEpochMs = System::currentTimeMillis)

    private val sequence = AtomicLong(0L)
    private val _entries = MutableStateFlow<List<SimulationLogEntry>>(emptyList())
    val entries: StateFlow<List<SimulationLogEntry>> = _entries.asStateFlow()

    fun append(
        category: SimulationCategory,
        message: String,
        target: String? = null,
        timestampEpochMs: Long = clockEpochMs(),
    ): SimulationLogEntry {
        val entry = SimulationLogEntry(
            id = sequence.incrementAndGet(),
            timestampEpochMs = timestampEpochMs,
            category = category,
            target = target,
            message = message,
        )
        _entries.update { current ->
            val updated = ArrayList<SimulationLogEntry>(minOf(current.size + 1, MAX_ENTRIES))
            updated.add(entry)
            val keepCount = minOf(current.size, MAX_ENTRIES - 1)
            for (i in 0 until keepCount) {
                updated.add(current[i])
            }
            updated
        }
        return entry
    }

    fun clear() {
        _entries.value = emptyList()
    }

    companion object {
        const val MAX_ENTRIES = 200
    }
}
