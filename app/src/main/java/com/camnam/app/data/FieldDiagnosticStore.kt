package com.camnam.app.data

import android.content.Context
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

/**
 * 100% offline, PII-free ring-buffer diagnostic store persisted atomically under private app
 * storage (`filesDir/diagnostics/last_events.json`, `allowBackup="false"`, zero `MediaStore`,
 * zero network).
 */
@Singleton
class FieldDiagnosticStore internal constructor(
    private val diagnosticsFile: File,
    private val applicationScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val clockEpochMs: () -> Long = System::currentTimeMillis,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        @ApplicationScope applicationScope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        diagnosticsFile = File(File(context.filesDir, DIAGNOSTICS_DIR), DIAGNOSTICS_FILE),
        applicationScope = applicationScope,
        ioDispatcher = ioDispatcher,
        clockEpochMs = System::currentTimeMillis,
    )

    private val fileLock = Any()
    private val sequence = AtomicLong(0L)
    private var loadedFromDisk: Boolean = false

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _entries = MutableStateFlow<List<FieldDiagnosticEntry>>(emptyList())
    val entries: StateFlow<List<FieldDiagnosticEntry>> = _entries.asStateFlow()

    /**
     * Most recent unseen `FATAL` or `FGS_BLOCKED` diagnostic event for surfacing a dismissible
     * banner in `MainShell` when no active `SafetyCoordinator` health notice is displayed.
     */
    val latestUnseenBannerEntry: Flow<FieldDiagnosticEntry?> = entries.map { list ->
        list.firstOrNull { entry ->
            !entry.seen && (
                entry.severity == DiagnosticSeverity.FATAL ||
                    entry.severity == DiagnosticSeverity.FGS_BLOCKED
                )
        }
    }

    /**
     * Loads persisted diagnostic entries from private disk on [ioDispatcher] without blocking Main.
     */
    fun loadInitialAsync() {
        applicationScope.launch(ioDispatcher) {
            runCatching {
                synchronized(fileLock) {
                    ensureLoadedLocked()
                }
            }
        }
    }

    /**
     * Records a diagnostic event asynchronously on [ioDispatcher].
     */
    fun recordAsync(
        severity: DiagnosticSeverity,
        tag: String,
        throwable: Throwable,
    ) {
        val timestampMs = clockEpochMs()
        val exceptionClass = resolveExceptionClass(throwable)
        val cleanTag = FieldDiagnosticPolicy.sanitizeIdentifier(tag)
        val cleanMessage = FieldDiagnosticPolicy.sanitizeMessage(throwable.message)
        val stackSummary = FieldDiagnosticPolicy.extractStackSummary(
            FieldDiagnosticPolicy.formatStackTraceFrames(throwable),
        )
        applicationScope.launch(ioDispatcher) {
            runCatching {
                appendAndPersist(
                    timestampEpochMs = timestampMs,
                    severity = severity,
                    tag = cleanTag,
                    exceptionClass = exceptionClass,
                    message = cleanMessage,
                    stackSummary = stackSummary,
                )
            }
        }
    }

    /**
     * Bounded fast synchronous persistence path reserved for [Thread.UncaughtExceptionHandler].
     * Always wrapped in `runCatching` so a diagnostic write failure never masks the original crash.
     */
    fun recordFatalSync(
        tag: String,
        throwable: Throwable,
    ) {
        runCatching {
            val timestampMs = clockEpochMs()
            val exceptionClass = resolveExceptionClass(throwable)
            val cleanTag = FieldDiagnosticPolicy.sanitizeIdentifier(tag)
            val cleanMessage = FieldDiagnosticPolicy.sanitizeMessage(throwable.message)
            val stackSummary = FieldDiagnosticPolicy.extractStackSummary(
                FieldDiagnosticPolicy.formatStackTraceFrames(throwable),
            )
            appendAndPersist(
                timestampEpochMs = timestampMs,
                severity = DiagnosticSeverity.FATAL,
                tag = cleanTag,
                exceptionClass = exceptionClass,
                message = cleanMessage,
                stackSummary = stackSummary,
            )
        }
    }

    /**
     * Marks all recorded entries as seen and persists the updated state off Main.
     */
    fun markAllSeen() {
        applicationScope.launch(ioDispatcher) {
            runCatching {
                synchronized(fileLock) {
                    ensureLoadedLocked()
                    val current = _entries.value
                    if (current.none { !it.seen }) return@synchronized
                    val updated = current.map { it.copy(seen = true) }
                    _entries.value = updated
                    writeLocked(updated)
                }
            }
        }
    }

    /**
     * Clears all recorded diagnostic entries from memory and private storage.
     */
    fun clearAll() {
        applicationScope.launch(ioDispatcher) {
            runCatching {
                synchronized(fileLock) {
                    loadedFromDisk = true
                    _entries.value = emptyList()
                    writeLocked(emptyList())
                }
            }
        }
    }

    private fun appendAndPersist(
        timestampEpochMs: Long,
        severity: DiagnosticSeverity,
        tag: String,
        exceptionClass: String,
        message: String,
        stackSummary: String,
    ) {
        synchronized(fileLock) {
            ensureLoadedLocked()
            val entry = FieldDiagnosticEntry(
                id = sequence.incrementAndGet(),
                timestampEpochMs = timestampEpochMs,
                severity = severity,
                tag = tag,
                exceptionClass = exceptionClass,
                message = message,
                stackSummary = stackSummary,
                seen = false,
            )
            val updated = buildList(minOf(_entries.value.size + 1, FieldDiagnosticPolicy.MAX_ENTRIES)) {
                add(entry)
                val keepCount = minOf(_entries.value.size, FieldDiagnosticPolicy.MAX_ENTRIES - 1)
                for (i in 0 until keepCount) {
                    add(_entries.value[i])
                }
            }
            _entries.value = updated
            writeLocked(updated)
        }
    }

    private fun ensureLoadedLocked() {
        if (loadedFromDisk) return
        loadedFromDisk = true
        val diskEntries = readLocked()
        if (diskEntries.isEmpty()) return
        val maxId = maxOf(
            diskEntries.maxOfOrNull { it.id } ?: 0L,
            _entries.value.maxOfOrNull { it.id } ?: 0L,
        )
        sequence.updateAndGet { current -> maxOf(current, maxId) }
        val merged = (_entries.value + diskEntries)
            .distinctBy { it.id }
            .sortedByDescending { it.id }
            .take(FieldDiagnosticPolicy.MAX_ENTRIES)
        _entries.value = merged
    }

    private fun readLocked(): List<FieldDiagnosticEntry> {
        if (!diagnosticsFile.exists()) return emptyList()
        return runCatching {
            val raw = diagnosticsFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) {
                emptyList()
            } else {
                json.decodeFromString(FieldDiagnosticLog.serializer(), raw)
                    .entries
                    .take(FieldDiagnosticPolicy.MAX_ENTRIES)
            }
        }.getOrDefault(emptyList())
    }

    private fun writeLocked(entries: List<FieldDiagnosticEntry>) {
        val parent = diagnosticsFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val payload = json.encodeToString(
            FieldDiagnosticLog.serializer(),
            FieldDiagnosticLog(entries = entries.take(FieldDiagnosticPolicy.MAX_ENTRIES)),
        ).toByteArray(Charsets.UTF_8)
        val tempFile = File(parent, "${diagnosticsFile.name}.tmp")
        try {
            java.io.FileOutputStream(tempFile).use { fos ->
                fos.write(payload)
                fos.fd.sync()
            }
            try {
                java.nio.file.Files.move(
                    tempFile.toPath(),
                    diagnosticsFile.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(
                    tempFile.toPath(),
                    diagnosticsFile.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (t: Throwable) {
            runCatching { tempFile.delete() }
            throw t
        }
    }

    private fun resolveExceptionClass(throwable: Throwable): String {
        val simple = throwable::class.java.simpleName
        val candidate = if (simple.isNotBlank()) simple else throwable::class.java.name
        return FieldDiagnosticPolicy.sanitizeIdentifier(
            raw = candidate,
            maxCodePoints = FieldDiagnosticPolicy.MAX_CLASS_CODE_POINTS,
        )
    }

    companion object {
        private const val DIAGNOSTICS_DIR = "diagnostics"
        private const val DIAGNOSTICS_FILE = "last_events.json"
    }
}
