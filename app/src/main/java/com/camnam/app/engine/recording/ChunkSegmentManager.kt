package com.camnam.app.engine.recording

import android.media.MediaMetadataRetriever
import com.camnam.app.coordinator.CameraLens
import com.camnam.app.crypto.VaultCryptoEngine
import com.camnam.app.crypto.VideoThumbnailGenerator
import com.camnam.app.data.VaultEntry
import com.camnam.app.data.VaultMediaType
import com.camnam.app.data.VaultRepository
import com.camnam.app.di.IoDispatcher
import java.io.File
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
) {
    @Inject
    constructor(
        vaultRepository: VaultRepository,
        vaultCryptoEngine: VaultCryptoEngine,
        videoThumbnailGenerator: VideoThumbnailGenerator,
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
        if (file.exists()) {
            file.delete()
        }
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
            if (nextFile.exists()) {
                nextFile.delete()
            }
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
        if (unusedNext != null && unusedNext.exists()) {
            unusedNext.delete()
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
            if (stagingFile.exists()) {
                stagingFile.delete()
            }
            return@withContext null
        }

        val wipeGen = vaultRepository.currentWipeGeneration()
        val entryId = idGenerator()
        var destThumbFile: File? = null

        try {
            if (isDiscardRequested() || vaultRepository.currentWipeGeneration() != wipeGen) {
                stagingFile.delete()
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
                        }
                    },
                )
            }

            if (encryptedFile == null) {
                destThumbFile?.delete()
                stagingFile.delete()
                return@withContext null
            }

            stagingFile.delete()
            entryId
        } catch (fnf: java.io.FileNotFoundException) {
            destThumbFile?.delete()
            stagingFile.delete()
            if (isDiscardRequested() || vaultRepository.currentWipeGeneration() != wipeGen) {
                null
            } else {
                throw fnf
            }
        } catch (t: Throwable) {
            destThumbFile?.delete()
            stagingFile.delete()
            throw t
        }
    }

    companion object {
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
