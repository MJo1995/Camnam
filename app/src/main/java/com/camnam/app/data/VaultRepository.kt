package com.camnam.app.data

import android.content.Context
import com.camnam.app.crypto.EncryptedDataStoreFactory
import com.camnam.app.crypto.VaultCryptoEngine
import com.camnam.app.crypto.VaultKeyProvider
import com.camnam.app.di.IoDispatcher
import com.google.crypto.tink.Aead
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
enum class VaultMediaType {
    VIDEO,
    INTRUDER_PHOTO,
}

/**
 * Metadata record persisted inside Tink AEAD-encrypted `vault/index/vault_index.cnv`
 * per `ARCHITECTURE.md §5.1`.
 */
@Serializable
data class VaultEntry(
    val id: String,
    val createdAtEpochMs: Long,
    val durationMs: Long,
    val sizeBytes: Long,
    val mediaType: VaultMediaType,
    val lensFacing: String,
    val recovered: Boolean = false,
)

/**
 * Verified outcome of P1 [VaultRepository.purgeAllForRemoteWipe] per `ARCHITECTURE.md §5.4`.
 */
data class RemoteWipeResult(
    val success: Boolean,
    val filesDeleted: Int,
)

@Serializable
internal data class VaultIndexEnvelope(
    val entries: List<VaultEntry> = emptyList(),
)

/**
 * Manages the app-private encrypted vault directory structure (`filesDir/vault/`),
 * Tink AEAD-encrypted `vault_index.cnv`, encrypted media/thumbnail paths, SAF stream export,
 * and P1 cryptographic + physical `RemoteWipe` purge.
 */
@Singleton
class VaultRepository internal constructor(
    private val filesDir: File,
    private val aeadProvider: () -> Aead,
    private val vaultCryptoEngine: VaultCryptoEngine,
    private val keyProvider: VaultKeyProvider,
    private val ioDispatcher: CoroutineDispatcher,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        encryptedDataStoreFactory: EncryptedDataStoreFactory,
        vaultCryptoEngine: VaultCryptoEngine,
        keyProvider: VaultKeyProvider,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        filesDir = context.filesDir,
        aeadProvider = encryptedDataStoreFactory::getAead,
        vaultCryptoEngine = vaultCryptoEngine,
        keyProvider = keyProvider,
        ioDispatcher = ioDispatcher,
    )

    private val mutex = Mutex()
    private val wipeGeneration = AtomicLong(0L)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _entries = MutableStateFlow<List<VaultEntry>>(emptyList())
    val entries: StateFlow<List<VaultEntry>> = _entries.asStateFlow()

    val vaultRootDir: File get() = File(filesDir, VAULT_DIR)
    val indexDir: File get() = File(vaultRootDir, INDEX_DIR)
    val mediaDir: File get() = File(vaultRootDir, MEDIA_DIR)
    val thumbsDir: File get() = File(vaultRootDir, THUMBS_DIR)
    val stagingDir: File get() = File(vaultRootDir, STAGING_DIR)
    val indexFile: File get() = File(indexDir, VAULT_INDEX_FILE)

    fun currentWipeGeneration(): Long = wipeGeneration.get()

    /**
     * Ensures app-private vault subdirectories and `.nomedia` sentinels exist so
     * Android media scanners never index vault files.
     */
    fun ensureVaultStructure(): File {
        filesDir.mkdirs()
        ensureNoMedia(filesDir)
        vaultRootDir.mkdirs()
        ensureNoMedia(vaultRootDir)
        indexDir.mkdirs()
        mediaDir.mkdirs()
        thumbsDir.mkdirs()
        stagingDir.mkdirs()
        return vaultRootDir
    }

    fun mediaFileFor(id: String, mediaType: VaultMediaType): File {
        requireSafePathSegment(id, "entry id")
        ensureVaultStructure()
        val fileName = when (mediaType) {
            VaultMediaType.VIDEO -> "$id.cnv"
            VaultMediaType.INTRUDER_PHOTO -> "${id}_intruder.cnv"
        }
        return File(mediaDir, fileName)
    }

    fun thumbnailFileFor(id: String): File {
        requireSafePathSegment(id, "entry id")
        ensureVaultStructure()
        return File(thumbsDir, "$id.thumb.cnv")
    }

    fun stagingFileFor(sessionId: String, sequence: Int): File {
        requireSafePathSegment(sessionId, "sessionId")
        require(sequence >= 0) { "Staging sequence must be non-negative: $sequence" }
        ensureVaultStructure()
        return File(stagingDir, "${sessionId}_${sequence}.mp4.tmp")
    }

    suspend fun loadIndex(): List<VaultEntry> = withContext(ioDispatcher) {
        mutex.withLock {
            ensureVaultStructure()
            val loaded = readIndexLocked().sortedByDescending { it.createdAtEpochMs }
            _entries.value = loaded
            loaded
        }
    }

    suspend fun addEntry(entry: VaultEntry): List<VaultEntry> = withContext(ioDispatcher) {
        requireSafePathSegment(entry.id, "entry id")
        mutex.withLock {
            ensureVaultStructure()
            val current = readIndexLocked().filterNot { it.id == entry.id }
            val updated = (current + entry).sortedByDescending { it.createdAtEpochMs }
            writeIndexLocked(updated)
            _entries.value = updated
            updated
        }
    }

    /**
     * Atomically encrypts [plaintextStream] into `vault/media/` and appends its metadata entry
     * to `vault_index.cnv` under [mutex], serialized strictly against [purgeAllForRemoteWipe].
     *
     * If [expectedWipeGeneration] does not match the current wipe generation (or [shouldAbort]
     * returns `true`), returns `null` without creating directories, regenerating Keystore KEK,
     * writing media files, or updating `vault_index.cnv`.
     */
    suspend fun encryptStreamAndAddEntry(
        entryId: String,
        mediaType: VaultMediaType,
        plaintextStream: InputStream,
        createdAtEpochMs: Long,
        durationMs: Long,
        lensFacing: String,
        recovered: Boolean = false,
        expectedWipeGeneration: Long? = null,
        shouldAbort: () -> Boolean = { false },
        resolveDurationMs: ((destFile: File) -> Long)? = null,
        onBeforeIndexLocked: ((destFile: File) -> Unit)? = null,
    ): File? = withContext(ioDispatcher) {
        requireSafePathSegment(entryId, "entry id")
        mutex.withLock {
            if ((expectedWipeGeneration != null && wipeGeneration.get() != expectedWipeGeneration) ||
                shouldAbort()
            ) {
                return@withLock null
            }

            val destFile = mediaFileFor(entryId, mediaType)
            val tempFile = File(destFile.parentFile, "${destFile.name}.part")
            try {
                FileOutputStream(tempFile).use { fos ->
                    vaultCryptoEngine.encryptStream(plaintextStream, fos)
                    fos.fd.sync()
                }

                if ((expectedWipeGeneration != null && wipeGeneration.get() != expectedWipeGeneration) ||
                    shouldAbort()
                ) {
                    tempFile.delete()
                    return@withLock null
                }

                if (!tempFile.renameTo(destFile)) {
                    FileInputStream(tempFile).use { input ->
                        FileOutputStream(destFile).use { fos ->
                            input.copyTo(fos)
                            fos.fd.sync()
                        }
                    }
                    tempFile.delete()
                }

                onBeforeIndexLocked?.invoke(destFile)
                if ((expectedWipeGeneration != null && wipeGeneration.get() != expectedWipeGeneration) ||
                    shouldAbort()
                ) {
                    destFile.delete()
                    return@withLock null
                }
                val finalDurationMs = resolveDurationMs?.invoke(destFile) ?: durationMs
                val entry = VaultEntry(
                    id = entryId,
                    createdAtEpochMs = createdAtEpochMs,
                    durationMs = finalDurationMs,
                    sizeBytes = destFile.length(),
                    mediaType = mediaType,
                    lensFacing = lensFacing,
                    recovered = recovered,
                )
                val current = readIndexLocked().filterNot { it.id == entry.id }
                val updated = (current + entry).sortedByDescending { it.createdAtEpochMs }
                writeIndexLocked(updated)
                _entries.value = updated
                destFile
            } catch (t: Throwable) {
                tempFile.delete()
                destFile.delete()
                throw t
            } finally {
                tempFile.delete()
            }
        }
    }

    suspend fun deleteEntry(id: String): Boolean = withContext(ioDispatcher) {
        requireSafePathSegment(id, "entry id")
        mutex.withLock {
            ensureVaultStructure()
            val current = readIndexLocked()
            val target = current.firstOrNull { it.id == id } ?: return@withLock false
            mediaFileFor(target.id, target.mediaType).delete()
            thumbnailFileFor(target.id).delete()
            val updated = current.filterNot { it.id == id }
            writeIndexLocked(updated)
            _entries.value = updated
            true
        }
    }

    /**
     * Decrypts a vault entry directly to an explicit user-granted SAF [output] stream
     * without ever writing plaintext to shared storage or temp files.
     */
    suspend fun exportDecryptedToStream(
        entry: VaultEntry,
        output: OutputStream,
    ): Long = withContext(ioDispatcher) {
        val file = mediaFileFor(entry.id, entry.mediaType)
        vaultCryptoEngine.decryptFile(file, output)
    }

    /**
     * Boot/process-restart staging sweep (`STATE_AND_INTERACTIONS.md §5.3.2`):
     * - Deletes zero-byte or unreadable `.mp4.tmp` stubs immediately.
     * - Stream-encrypts non-empty orphaned chunks into `vault/media/<uuid>.cnv` tagged
     *   `recovered = true` in `vault_index.cnv` and removes the staging file.
     */
    suspend fun recoverOrphanedStagingFiles(
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Int = withContext(ioDispatcher) {
        mutex.withLock {
            ensureVaultStructure()
            val orphans = stagingDir
                .listFiles { file -> file.name.endsWith(STAGING_SUFFIX) }
                ?.sortedBy { it.name }
                .orEmpty()

            if (orphans.isEmpty()) return@withLock 0

            val existing = readIndexLocked().toMutableList()
            var recoveredCount = 0

            for (orphan in orphans) {
                if (!orphan.isFile || !orphan.canRead() || orphan.length() <= 0L) {
                    orphan.delete()
                    continue
                }

                val entryId = java.util.UUID.randomUUID().toString()
                val destFile = File(mediaDir, "$entryId.cnv")
                val encryptedOk = runCatching {
                    vaultCryptoEngine.encryptFile(orphan, destFile)
                }.isSuccess

                if (encryptedOk && destFile.exists() && destFile.length() > 0L) {
                    val createdAt = orphan.lastModified().takeIf { it > 0L } ?: nowEpochMs
                    existing += VaultEntry(
                        id = entryId,
                        createdAtEpochMs = createdAt,
                        durationMs = 0L,
                        sizeBytes = destFile.length(),
                        mediaType = VaultMediaType.VIDEO,
                        lensFacing = "UNKNOWN",
                        recovered = true,
                    )
                    recoveredCount++
                } else {
                    destFile.delete()
                }
                orphan.delete()
            }

            if (recoveredCount > 0) {
                val sorted = existing.sortedByDescending { it.createdAtEpochMs }
                writeIndexLocked(sorted)
                _entries.value = sorted
            }
            recoveredCount
        }
    }

    /**
     * P1 RemoteWipe execution (`ARCHITECTURE.md §5.4`):
     * 1. Advances [wipeGeneration] under [mutex] to invalidate any concurrent in-flight vault write.
     * 2. Destroys hardware KEK (`camnam_vault_kek_v1`) for instant cryptographic erasure.
     * 3. Recursively deletes `vault/media`, `vault/thumbs`, `vault/staging`, and `vault/index`.
     * 4. Recreates clean empty directories with `.nomedia` markers.
     * 5. Verifies `0` files remain across all four vault directories and returns [RemoteWipeResult].
     */
    suspend fun purgeAllForRemoteWipe(): RemoteWipeResult = withContext(ioDispatcher) {
        mutex.withLock {
            wipeGeneration.incrementAndGet()
            val targetDirs = listOf(mediaDir, thumbsDir, stagingDir, indexDir)
            val filesBefore = targetDirs.sumOf { countFilesRecursively(it) }

            runCatching { keyProvider.destroyVaultKek() }
            val allDeleted = targetDirs
                .map { dir -> !dir.exists() || runCatching { dir.deleteRecursively() }.getOrDefault(false) }
                .all { it }
            ensureVaultStructure()
            _entries.value = emptyList()

            val remainingFiles = targetDirs.sumOf { countFilesRecursively(it) }
            val filesDeleted = (filesBefore - remainingFiles).coerceAtLeast(0)
            RemoteWipeResult(
                success = allDeleted && remainingFiles == 0 && !runCatching { keyProvider.hasVaultKek() }.getOrDefault(true),
                filesDeleted = filesDeleted,
            )
        }
    }

    /**
     * Reads and decrypts `vault_index.cnv`.
     * Intentionally fails closed (propagating `GeneralSecurityException` / `SerializationException`)
     * so transient Keystore errors never cause [addEntry] to overwrite and orphan existing videos.
     */
    private fun readIndexLocked(): List<VaultEntry> {
        if (!indexFile.exists() || indexFile.length() == 0L) return emptyList()
        val ciphertext = indexFile.readBytes()
        val plaintext = aeadProvider().decrypt(ciphertext, INDEX_AAD)
        return json.decodeFromString(VaultIndexEnvelope.serializer(), plaintext.decodeToString()).entries
    }

    private fun writeIndexLocked(entries: List<VaultEntry>) {
        val payload = json.encodeToString(
            VaultIndexEnvelope.serializer(),
            VaultIndexEnvelope(entries = entries),
        ).encodeToByteArray()
        val ciphertext = aeadProvider().encrypt(payload, INDEX_AAD)
        val tempFile = File(indexDir, "$VAULT_INDEX_FILE.part")
        try {
            FileOutputStream(tempFile).use { fos ->
                fos.write(ciphertext)
                fos.fd.sync()
            }
            if (!tempFile.renameTo(indexFile)) {
                FileInputStream(tempFile).use { input ->
                    FileOutputStream(indexFile).use { fos ->
                        input.copyTo(fos)
                        fos.fd.sync()
                    }
                }
                tempFile.delete()
            }
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }

    private fun countFilesRecursively(root: File): Int {
        if (!root.exists()) return 0
        return root.walkTopDown().count { it.isFile }
    }

    private fun requireSafePathSegment(value: String, label: String) {
        require(value.isNotBlank()) { "Invalid $label: must not be blank" }
        require(value != "." && value != ".." && !value.contains("..")) {
            "Invalid $label '$value': path traversal segments are forbidden"
        }
        require(SAFE_SEGMENT_REGEX.matches(value)) {
            "Invalid $label '$value': contains forbidden path characters"
        }
    }

    private fun ensureNoMedia(directory: File) {
        val sentinel = File(directory, ".nomedia")
        if (!sentinel.exists()) {
            sentinel.createNewFile()
        }
    }

    companion object {
        const val VAULT_DIR = "vault"
        const val INDEX_DIR = "index"
        const val MEDIA_DIR = "media"
        const val THUMBS_DIR = "thumbs"
        const val STAGING_DIR = "staging"
        const val STAGING_SUFFIX = ".mp4.tmp"
        const val VAULT_INDEX_FILE = "vault_index.cnv"
        private val INDEX_AAD = "CAMNAM_VAULT_INDEX_V1".encodeToByteArray()
        private val SAFE_SEGMENT_REGEX = Regex("^[A-Za-z0-9._-]+$")
    }
}
