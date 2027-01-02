package com.camnam.app.data

import com.camnam.app.crypto.VaultCryptoEngine
import com.camnam.app.crypto.VaultKeyProvider
import com.camnam.app.crypto.VaultStreamFormat
import com.camnam.app.crypto.WrappedDek
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VaultRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    companion object {
        private lateinit var aead: Aead

        @JvmStatic
        @BeforeClass
        fun initTink() {
            AeadConfig.register()
            val handle = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
            aead = handle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        }
    }

    private class TestKeyProvider : VaultKeyProvider {
        private var key: ByteArray? = ByteArray(32).also { SecureRandom().nextBytes(it) }
        private val random = SecureRandom()

        override fun wrapDek(dekBytes: ByteArray): WrappedDek {
            val k = key ?: error("KEK destroyed")
            val iv = ByteArray(VaultStreamFormat.KEK_WRAP_IV_SIZE).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, iv))
            return WrappedDek(iv, cipher.doFinal(dekBytes))
        }

        override fun unwrapDek(iv: ByteArray, wrappedDekWithTag: ByteArray): ByteArray {
            val k = key ?: throw IllegalStateException("KEK destroyed")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, iv))
            return cipher.doFinal(wrappedDekWithTag)
        }

        override fun hasVaultKek(): Boolean = key != null
        override fun destroyVaultKek() {
            key?.fill(0)
            key = null
        }
    }

    @Test
    fun indexCrudSafExportAndRemoteWipePurge() = runTest {
        val keyProvider = TestKeyProvider()
        val cryptoEngine = VaultCryptoEngine(keyProvider)
        val repo = VaultRepository(
            filesDir = tempFolder.root,
            aeadProvider = { aead },
            vaultCryptoEngine = cryptoEngine,
            keyProvider = keyProvider,
            ioDispatcher = Dispatchers.IO,
        )

        repo.ensureVaultStructure()
        assertTrue(File(tempFolder.root, ".nomedia").exists())
        assertTrue(File(repo.vaultRootDir, ".nomedia").exists())

        // Write an encrypted video and register in vault_index.cnv
        val payload = "simulated-mp4-video-payload".encodeToByteArray()
        val mediaFile = repo.mediaFileFor("clip-1", VaultMediaType.VIDEO)
        val thumbFile = repo.thumbnailFileFor("clip-1")
        mediaFile.writeBytes(cryptoEngine.encryptBytes(payload))
        thumbFile.writeBytes(cryptoEngine.encryptBytes("thumb-jpeg".encodeToByteArray()))

        val entry = VaultEntry(
            id = "clip-1",
            createdAtEpochMs = 1_700_000_000_000L,
            durationMs = 12_500L,
            sizeBytes = payload.size.toLong(),
            mediaType = VaultMediaType.VIDEO,
            lensFacing = "BACK",
            recovered = false,
        )
        repo.addEntry(entry)

        // Verify vault_index.cnv is encrypted on disk (no plaintext entry id)
        assertTrue(repo.indexFile.exists())
        assertFalse(repo.indexFile.readText(Charsets.ISO_8859_1).contains("clip-1"))

        // Reload index and verify SAF stream export
        val loaded = repo.loadIndex()
        assertEquals(listOf(entry), loaded)
        val exported = ByteArrayOutputStream()
        repo.exportDecryptedToStream(entry, exported)
        assertArrayEquals(payload, exported.toByteArray())

        // RemoteWipe destroys KEK, purges all vault files, verifies 0 remaining, and recreates empty dirs + .nomedia
        val wipeResult = repo.purgeAllForRemoteWipe()
        assertTrue(wipeResult.success)
        assertEquals(3, wipeResult.filesDeleted) // media + thumb + vault_index.cnv
        assertFalse(keyProvider.hasVaultKek())
        assertFalse(mediaFile.exists())
        assertFalse(thumbFile.exists())
        assertTrue(repo.entries.value.isEmpty())
        assertTrue(File(repo.vaultRootDir, ".nomedia").exists())
        assertTrue(repo.mediaDir.isDirectory)
        assertTrue(repo.thumbsDir.isDirectory)
        assertTrue(repo.stagingDir.isDirectory)
        assertTrue(repo.indexDir.isDirectory)
    }

    @Test
    fun corruptedVaultIndexFailsClosedAndDoesNotOverwriteExistingIndexOnAddEntry() = runTest {
        val keyProvider = TestKeyProvider()
        val cryptoEngine = VaultCryptoEngine(keyProvider)
        val repo = VaultRepository(
            filesDir = tempFolder.root,
            aeadProvider = { aead },
            vaultCryptoEngine = cryptoEngine,
            keyProvider = keyProvider,
            ioDispatcher = Dispatchers.IO,
        )

        val firstEntry = VaultEntry(
            id = "clip-original",
            createdAtEpochMs = 1_700_000_000_000L,
            durationMs = 5_000L,
            sizeBytes = 128L,
            mediaType = VaultMediaType.VIDEO,
            lensFacing = "BACK",
        )
        repo.addEntry(firstEntry)
        val originalCiphertext = repo.indexFile.readBytes()

        // Simulate transient AEAD/Keystore decryption failure (wrong AEAD key)
        val wrongAead = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
            .getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        val failingRepo = VaultRepository(
            filesDir = tempFolder.root,
            aeadProvider = { wrongAead },
            vaultCryptoEngine = cryptoEngine,
            keyProvider = keyProvider,
            ioDispatcher = Dispatchers.IO,
        )

        var loadFailed = false
        try {
            failingRepo.loadIndex()
        } catch (_: java.security.GeneralSecurityException) {
            loadFailed = true
        }
        assertTrue("Expected loadIndex to fail closed on AEAD error", loadFailed)

        var addFailed = false
        try {
            failingRepo.addEntry(firstEntry.copy(id = "clip-new"))
        } catch (_: java.security.GeneralSecurityException) {
            addFailed = true
        }
        assertTrue("Expected addEntry to fail closed instead of wiping existing index", addFailed)

        // Original encrypted vault_index.cnv MUST remain untouched and readable once Keystore recovers
        assertArrayEquals(originalCiphertext, repo.indexFile.readBytes())
        assertEquals(listOf(firstEntry), repo.loadIndex())
    }

    @Test
    fun pathTraversalIdsAreRejected() {
        val keyProvider = TestKeyProvider()
        val repo = VaultRepository(
            filesDir = tempFolder.root,
            aeadProvider = { aead },
            vaultCryptoEngine = VaultCryptoEngine(keyProvider),
            keyProvider = keyProvider,
            ioDispatcher = Dispatchers.IO,
        )

        val malicious = listOf("", " ", ".", "..", "../escape", "dir/file", "a\\b", "clip..evil")
        for (bad in malicious) {
            var rejected = false
            try {
                repo.mediaFileFor(bad, VaultMediaType.VIDEO)
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue("Expected IllegalArgumentException for id='$bad'", rejected)
        }
    }

    @Test
    fun encryptStreamAndAddEntrySerializesAgainstRemoteWipeAndAbortsOnStaleGeneration() = runTest {
        val keyProvider = TestKeyProvider()
        val cryptoEngine = VaultCryptoEngine(keyProvider)
        val repo = VaultRepository(
            filesDir = tempFolder.root,
            aeadProvider = { aead },
            vaultCryptoEngine = cryptoEngine,
            keyProvider = keyProvider,
            ioDispatcher = Dispatchers.IO,
        )

        val genBeforeWipe = repo.currentWipeGeneration()
        val written = repo.encryptStreamAndAddEntry(
            entryId = "intruder-1",
            mediaType = VaultMediaType.INTRUDER_PHOTO,
            plaintextStream = "jpeg-data".encodeToByteArray().inputStream(),
            createdAtEpochMs = 1_000L,
            durationMs = 0L,
            lensFacing = "FRONT",
            expectedWipeGeneration = genBeforeWipe,
        )
        assertTrue(written != null && written.exists())
        assertEquals(1, repo.loadIndex().size)

        // RemoteWipe runs and advances wipeGeneration + destroys KEK
        val wipeResult = repo.purgeAllForRemoteWipe()
        assertTrue(wipeResult.success)
        assertFalse(keyProvider.hasVaultKek())
        assertTrue(repo.currentWipeGeneration() > genBeforeWipe)

        // Delayed in-flight write carrying pre-wipe generation MUST abort with zero files and zero KEK recreation
        val aborted = repo.encryptStreamAndAddEntry(
            entryId = "intruder-stale",
            mediaType = VaultMediaType.INTRUDER_PHOTO,
            plaintextStream = "stale-jpeg".encodeToByteArray().inputStream(),
            createdAtEpochMs = 2_000L,
            durationMs = 0L,
            lensFacing = "FRONT",
            expectedWipeGeneration = genBeforeWipe,
        )
        assertEquals(null, aborted)
        assertFalse(keyProvider.hasVaultKek())
        assertTrue(repo.mediaDir.listFiles().orEmpty().isEmpty())
        assertTrue(repo.indexDir.listFiles().orEmpty().isEmpty())
        assertTrue(repo.entries.value.isEmpty())
    }

    @Test
    fun recoverOrphanedStagingFiles_preservesStagingOnEncryptionFailureAndRecoversOnRetry() = runTest {
        var failWrap = true
        val delegate = TestKeyProvider()
        val flakyKeyProvider = object : VaultKeyProvider by delegate {
            override fun wrapDek(dekBytes: ByteArray): WrappedDek {
                if (failWrap) throw IllegalStateException("keystore_temporarily_locked")
                return delegate.wrapDek(dekBytes)
            }
        }
        val diagnostics = mutableListOf<Pair<String, Throwable>>()
        val cryptoEngine = VaultCryptoEngine(flakyKeyProvider)
        val repo = VaultRepository(
            filesDir = tempFolder.root,
            aeadProvider = { aead },
            vaultCryptoEngine = cryptoEngine,
            keyProvider = flakyKeyProvider,
            ioDispatcher = Dispatchers.IO,
            onDiagnosticError = { tag, t -> diagnostics += tag to t },
        )

        repo.ensureVaultStructure()
        val orphan = repo.stagingFileFor("sess-flaky", 0).apply {
            writeBytes("CRITICAL_EVIDENCE_BYTES".encodeToByteArray())
        }

        // 1. Transient encryption failure MUST preserve unencrypted staging file and log VAULT_RECOVERY
        assertEquals(0, repo.recoverOrphanedStagingFiles(nowEpochMs = 1_700_000_001_000L))
        assertTrue("Orphan staging file must survive failed encryption", orphan.exists())
        assertTrue(repo.loadIndex().isEmpty())
        assertTrue(repo.mediaDir.listFiles().orEmpty().isEmpty())
        assertTrue(diagnostics.any { it.first == VaultRepository.TAG_VAULT_RECOVERY })

        // 2. Once Keystore recovers, retry encrypts, indexes atomically, and deletes orphan
        failWrap = false
        assertEquals(1, repo.recoverOrphanedStagingFiles(nowEpochMs = 1_700_000_002_000L))
        assertFalse("Orphan must be deleted only after encryption + index persistence succeed", orphan.exists())
        val recovered = repo.loadIndex()
        assertEquals(1, recovered.size)
        assertTrue(recovered.single().recovered)
    }

    @Test
    fun recoverOrphanedStagingFiles_persistsIndexPerFileAndPreservesOrphanWhenIndexWriteFails() = runTest {
        var encryptCalls = 0
        val flakyAead = object : Aead {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray?): ByteArray {
                encryptCalls++
                if (encryptCalls == 2) throw java.security.GeneralSecurityException("index_write_fail_second")
                return aead.encrypt(plaintext, associatedData)
            }

            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray?): ByteArray =
                aead.decrypt(ciphertext, associatedData)
        }
        val keyProvider = TestKeyProvider()
        val cryptoEngine = VaultCryptoEngine(keyProvider)
        val diagnostics = mutableListOf<Pair<String, Throwable>>()
        val repo = VaultRepository(
            filesDir = tempFolder.root,
            aeadProvider = { flakyAead },
            vaultCryptoEngine = cryptoEngine,
            keyProvider = keyProvider,
            ioDispatcher = Dispatchers.IO,
            onDiagnosticError = { tag, t -> diagnostics += tag to t },
        )

        repo.ensureVaultStructure()
        val orphan1 = repo.stagingFileFor("sess-a", 1).apply { writeBytes("VIDEO_1".encodeToByteArray()) }
        val orphan2 = repo.stagingFileFor("sess-a", 2).apply { writeBytes("VIDEO_2".encodeToByteArray()) }

        // Orphan 1 succeeds and persists to index; orphan 2 fails index write and stays recoverable on disk
        assertEquals(1, repo.recoverOrphanedStagingFiles(nowEpochMs = 1_700_000_010_000L))
        assertFalse("Orphan 1 must be deleted after per-file index persistence", orphan1.exists())
        assertTrue("Orphan 2 must be preserved when index persistence fails", orphan2.exists())
        assertEquals(1, repo.loadIndex().size)
        assertEquals(1, repo.mediaDir.listFiles().orEmpty().size)
        assertTrue(diagnostics.any { it.first == VaultRepository.TAG_VAULT_RECOVERY })

        // Subsequent launch recovers orphan 2 cleanly
        assertEquals(1, repo.recoverOrphanedStagingFiles(nowEpochMs = 1_700_000_020_000L))
        assertFalse(orphan2.exists())
        assertEquals(2, repo.loadIndex().size)
    }

    @Test
    fun purgeAllForRemoteWipe_reportsExplicitKekDestroyFailureAndLogsDiagnostics() = runTest {
        val baseKeyProvider = TestKeyProvider()
        val failingKekProvider = object : VaultKeyProvider by baseKeyProvider {
            override fun destroyVaultKek() {
                throw IllegalStateException("keystore_delete_failed")
            }
        }
        val diagnostics = mutableListOf<Pair<String, Throwable>>()
        val cryptoEngine = VaultCryptoEngine(failingKekProvider)
        val repo = VaultRepository(
            filesDir = tempFolder.root,
            aeadProvider = { aead },
            vaultCryptoEngine = cryptoEngine,
            keyProvider = failingKekProvider,
            ioDispatcher = Dispatchers.IO,
            onDiagnosticError = { tag, t -> diagnostics += tag to t },
        )

        repo.ensureVaultStructure()
        repo.mediaFileFor("clip-wipe", VaultMediaType.VIDEO).writeBytes(cryptoEngine.encryptBytes("abc".encodeToByteArray()))
        val result = repo.purgeAllForRemoteWipe()

        assertFalse(result.success)
        assertFalse(result.kekDestroyed)
        assertTrue(result.kekError?.contains("IllegalStateException") == true)
        assertEquals(1, result.filesDeleted)
        assertTrue(repo.mediaDir.listFiles().orEmpty().isEmpty())
        assertTrue(diagnostics.any { it.first == VaultRepository.TAG_REMOTE_WIPE })
    }
}
