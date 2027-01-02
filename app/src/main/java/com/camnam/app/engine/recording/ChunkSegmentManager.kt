package com.camnam.app.engine.recording

import android.media.MediaMetadataRetriever
import com.camnam.app.coordinator.CameraLens
import com.camnam.app.crypto.VaultCryptoEngine
import com.camnam.app.crypto.VideoThumbnailGenerator
import com.camnam.app.data.DiagnosticSeverity
import com.camnam.app.data.FieldDiagnosticStore
import com.camnam.app.data.VaultEntry
import com.camnam.app.data.VaultMediaType
import com.camnam.app.data.VaultRepository
import com.camnam.app.di.IoDispatcher
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Completed staging MP4 file awaiting thumbnail extraction and streaming `.cnv` encryption.
 */
data class CompletedStagingChunk(
    val sessionId: String,
    val sequence: Int,
    val file: File,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long,
)

/**
 * Manages rolling 2–5 minute staging chunks (`filesDir/vault/staging/<sessionId>_<seq>.mp4.tmp`),
 * encrypted thumbnail generation (`VideoThumbnailGenerator`), streaming `.cnv` encryption
 * (`VaultCryptoEngine`), and `vault_index.cnv` updates (`VaultRepository`).
 */
@Singleton
class ChunkSegmentManager internal constructor(
    private val vaultRepository: VaultRepository,
    private val vaultCryptoEngine: VaultCryptoEngine,
    private val generateThumbnail: (stagingFile: File, destThumbFile: File) -> Boolean,
    private val extractDurationMs: (stagingFile: File) -> Long?,
    private val idGenerator: () -> String,
    private val clockEpochMs: () -> Long,
    private val ioDispatcher: CoroutineDispatcher,
    private val onDiagnosticError: (tag: String, Throwable) -> Unit = { _, _ -> },
) {
    @Inject
    constructor(
        vaultRepository: VaultRepository,
        vaultCryptoEngine: VaultCryptoEngine,
        videoThumbnailGenerator: VideoThumbnailGenerator,
        fieldDiagnosticStore: FieldDiagnosticStore,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        vaultRepository = vaultRepository,
        vaultCryptoEngine = vaultCryptoEngine,
        generateThumbnail = { staging, dest ->
            videoThumbnailGenerator.generateEncryptedThumbnail(staging, dest)
        },
        extractDurationMs = ::extractVideoDurationMs,
        idGenerator = { UUID.randomUUID().toString() },
        clockEpochMs = System::currentTimeMillis,
        ioDispatcher = ioDispatcher,
        onDiagnosticError = { tag, throwable ->
            fieldDiagnosticStore.recordAsync(
                severity = DiagnosticSeverity.ENGINE_ERROR,
                tag = tag,
                throwable = throwable,
            )
        },
    )

    private val lock = Any()
    private var activeSessionId: String? = null
    private var activeSequence: Int = 0
    private var activeFile: File? = null
    private var activeStartedAtEpochMs: Long = 0L

    private var pendingNextSequence: Int? = null
    private var pendingNextFile: File? = null

    /**
     * Allocates sequence `0` staging file for a new stealth recording session.
     */
    fun prepareInitialChunk(sessionId: String): File {
        vaultRepository.ensureVaultStructure()
        val file = vaultRepository.stagingFileFor(sessionId, sequence = 0)
        deleteStagingChecked(file, "prepare_initial_chunk")
        synchronized(lock) {
            activeSessionId = sessionId
            activeSequence = 0
            activeFile = file
            activeStartedAtEpochMs = clockEpochMs()
            pendingNextSequence = null
            pendingNextFile = null
        }
        return file
    }

    /**
     * Allocates the next staging file when `MediaRecorder` emits
     * `MEDIA_RECORDER_INFO_MAX_FILESIZE_APPROACHING` for `setNextOutputFile()`.
     */
    fun prepareNextChunk(sessionId: String): File? {
        synchronized(lock) {
            if (activeSessionId != sessionId) return null
            pendingNextFile?.let { return it }
            val nextSeq = activeSequence + 1
            val nextFile = vaultRepository.stagingFileFor(sessionId, sequence = nextSeq)
            deleteStagingChecked(nextFile, "prepare_next_chunk")
            pendingNextSequence = nextSeq
            pendingNextFile = nextFile
            return nextFile
        }
    }

    /**
     * Rotates the active staging chunk when `MediaRecorder` emits
     * `MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED`, returning the finalized previous chunk.
     */
    fun onNextChunkStarted(sessionId: String): CompletedStagingChunk? {
        val now = clockEpochMs()
        synchronized(lock) {
            if (activeSessionId != sessionId) return null
            val finishedFile = activeFile ?: return null
            val nextFile = pendingNextFile ?: return null
            val nextSeq = pendingNextSequence ?: return null

            val completed = CompletedStagingChunk(
                sessionId = sessionId,
                sequence = activeSequence,
                file = finishedFile,
                startedAtEpochMs = activeStartedAtEpochMs,
                endedAtEpochMs = now,
            )

            activeSequence = nextSeq
            activeFile = nextFile
            activeStartedAtEpochMs = now
            pendingNextSequence = null
            pendingNextFile = null
            return completed
        }
    }

    /**
     * Detaches the active staging chunk for final atomic encryption and deletes any unused
     * pre-allocated next staging file.
     */
    fun takeActiveChunkForFinalization(sessionId: String): CompletedStagingChunk? {
        val now = clockEpochMs()
        val unusedNext: File?
        val completed: CompletedStagingChunk?
        synchronized(lock) {
            if (activeSessionId != sessionId) return null
            val currentFile = activeFile
            unusedNext = pendingNextFile
            completed = currentFile?.let { file ->
                CompletedStagingChunk(
                    sessionId = sessionId,
                    sequence = activeSequence,
                    file = file,
                    startedAtEpochMs = activeStartedAtEpochMs,
                    endedAtEpochMs = now,
                )
            }
            activeSessionId = null
            activeSequence = 0
            activeFile = null
            activeStartedAtEpochMs = 0L
            pendingNextSequence = null
            pendingNextFile = null
        }
        if (unusedNext != null) {
            deleteStagingChecked(unusedNext, "unused_next_chunk")
        }
        return completed
    }

    /**
     * Validates whether a staging MP4 file contains playable container metadata/duration
     * (used to discard corrupt staging files after a `MediaRecorder.stop()` failure).
     */
    fun isPlayableStagingFile(stagingFile: File): Boolean {
        if (!stagingFile.exists() || stagingFile.length() <= 0L) return false
        val duration = runCatching { extractDurationMs(stagingFile) }.getOrNull()
        return duration != null && duration > 0L
    }

    /**
     * Generates an encrypted thumbnail, stream-encrypts [chunk] into `vault/media/<uuid>.cnv`,
     * updates `vault_index.cnv`, and deletes the staging `.mp4.tmp` file.
     *
     * When [discardStaging] is `true` or [isDiscardRequested] flips `true` mid-flight (e.g.,
     * P1 `RemoteWipe` preemption), immediately deletes all outputs and the staging `.mp4.tmp`
     * without indexing. On any fatal error, deletes both partial encrypted artifacts and the
     * plaintext `.mp4.tmp` staging file so plaintext media never leaks on disk.
     */
    suspend fun finalizeAndEncryptChunk(
        chunk: CompletedStagingChunk,
        lensFacing: CameraLens,
        discardStaging: Boolean,
        isDiscardRequested: () -> Boolean = { false },
    ): String? = withContext(NonCancellable + ioDispatcher) {
        val stagingFile = chunk.file
        if (discardStaging || isDiscardRequested() || !stagingFile.exists() || stagingFile.length() <= 0L) {
            deleteStagingChecked(stagingFile, "discard_or_empty_staging")
            return@withContext null
        }

        val wipeGen = vaultRepository.currentWipeGeneration()
        val entryId = idGenerator()
        var destThumbFile: File? = null

        try {
            if (isDiscardRequested() || vaultRepository.currentWipeGeneration() != wipeGen) {
                deleteStagingChecked(stagingFile, "abort_before_encrypt")
                return@withContext null
            }

            val fallbackDurationMs = (chunk.endedAtEpochMs - chunk.startedAtEpochMs).coerceAtLeast(0L)
            val encryptedFile = java.io.FileInputStream(stagingFile).use { input ->
                vaultRepository.encryptStreamAndAddEntry(
                    entryId = entryId,
                    mediaType = VaultMediaType.VIDEO,
                    plaintextStream = input,
                    createdAtEpochMs = chunk.startedAtEpochMs,
                    durationMs = fallbackDurationMs,
                    lensFacing = lensFacing.name,
                    recovered = false,
                    expectedWipeGeneration = wipeGen,
                    shouldAbort = isDiscardRequested,
                    resolveDurationMs = {
                        val measuredDurationMs = runCatching {
                            extractDurationMs(stagingFile)
                        }.getOrNull()
                        measuredDurationMs?.takeIf { it > 0L } ?: fallbackDurationMs
                    },
                    onBeforeIndexLocked = {
                        // Runs exclusively under VaultRepository.mutex after wipeGeneration is
                        // confirmed, so thumbnail encryption can never recreate a wiped KEK.
                        val thumbFile = File(vaultRepository.thumbsDir, "$entryId.thumb.cnv")
                        destThumbFile = thumbFile
                        runCatching {
                            generateThumbnail(stagingFile, thumbFile)
                        }.onFailure { t ->
                            onDiagnosticError(TAG_CHUNK_SEGMENT, t)
                        }
                    },
                )
            }

            if (encryptedFile == null) {
                destThumbFile?.let { deleteStagingChecked(it, "aborted_thumb_cleanup") }
                deleteStagingChecked(stagingFile, "aborted_staging_cleanup")
                return@withContext null
            }

            deleteStagingChecked(stagingFile, "post_encrypt_staging_cleanup")
            entryId
        } catch (fnf: java.io.FileNotFoundException) {
            destThumbFile?.let { deleteStagingChecked(it, "fnf_thumb_cleanup") }
            deleteStagingChecked(stagingFile, "fnf_staging_cleanup")
            if (isDiscardRequested() || vaultRepository.currentWipeGeneration() != wipeGen) {
                null
            } else {
                onDiagnosticError(TAG_CHUNK_SEGMENT, fnf)
                throw fnf
            }
        } catch (t: Throwable) {
            destThumbFile?.let { deleteStagingChecked(it, "error_thumb_cleanup") }
            deleteStagingChecked(stagingFile, "error_staging_cleanup")
            onDiagnosticError(TAG_CHUNK_SEGMENT, t)
            throw t
        }
    }

    private fun deleteStagingChecked(file: File, reason: String) {
        if (!file.exists()) return
        val deleted = runCatching { file.delete() }.getOrElse { t ->
            onDiagnosticError(TAG_CHUNK_SEGMENT, IOException("delete_failed:$reason:${t::class.java.simpleName}", t))
            return
        }
        if (!deleted && file.exists()) {
            onDiagnosticError(TAG_CHUNK_SEGMENT, IOException("delete_returned_false:$reason"))
        }
    }

    companion object {
        const val TAG_CHUNK_SEGMENT = "CHUNK_SEGMENT"

        private fun extractVideoDurationMs(stagingFile: File): Long? {
            if (!stagingFile.exists() || stagingFile.length() <= 0L) return null
            val retriever = MediaMetadataRetriever()
            return try {
                retriever.setDataSource(stagingFile.absolutePath)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
            } catch (_: RuntimeException) {
                null
            } finally {
                runCatching { retriever.release() }
            }
        }
    }
}
