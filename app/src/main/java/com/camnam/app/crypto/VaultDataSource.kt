package com.camnam.app.crypto

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.GeneralSecurityException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Offline Media3 [BaseDataSource] providing zero-copy, seekable random-access decryption
 * over framed `CNV001` `.cnv` vault files (`ARCHITECTURE.md §2.4`).
 *
 * Maps any byte offset `pos` directly to `chunkIndex = pos / 65_536` and
 * `offsetInChunk = pos % 65_536` inside [VaultRandomAccessReader], decrypting only the
 * requested 64 KB frame in RAM so MP4 `moov` seeking at EOF works instantaneously without
 * ever writing a plaintext temporary file to disk.
 */
@OptIn(UnstableApi::class)
class VaultDataSource(
    private val vaultCryptoEngine: VaultCryptoEngine,
) : BaseDataSource(/* isNetwork = */ false) {

    private var reader: VaultRandomAccessReader? = null
    private var currentUri: Uri? = null
    private var currentPosition: Long = 0L
    private var bytesRemaining: Long = 0L
    private var opened: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        val uri = dataSpec.uri
        val path = uri.path
            ?: throw FileNotFoundException("VaultDataSource URI missing file path: $uri")
        val cnvFile = File(path)
        if (!cnvFile.exists() || !cnvFile.isFile || !cnvFile.canRead()) {
            throw FileNotFoundException("Vault file not found or unreadable: ${cnvFile.absolutePath}")
        }

        transferInitializing(dataSpec)

        val openedReader = try {
            vaultCryptoEngine.openRandomAccess(cnvFile)
        } catch (e: GeneralSecurityException) {
            throw IOException("Failed to authenticate/decrypt vault header", e)
        }

        val totalLength = openedReader.plaintextLength
        if (dataSpec.position < 0L || dataSpec.position > totalLength) {
            runCatching { openedReader.close() }
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }

        val availableFromPosition = totalLength - dataSpec.position
        val resolvedLength = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            minOf(dataSpec.length, availableFromPosition)
        } else {
            availableFromPosition
        }

        reader = openedReader
        currentUri = uri
        currentPosition = dataSpec.position
        bytesRemaining = resolvedLength
        opened = true

        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        val activeReader = reader ?: return C.RESULT_END_OF_INPUT
        val maxRead = minOf(length.toLong(), bytesRemaining).toInt()
        val bytesRead = try {
            activeReader.readAt(
                plaintextOffset = currentPosition,
                destination = buffer,
                destOffset = offset,
                length = maxRead,
            )
        } catch (e: GeneralSecurityException) {
            throw IOException("Vault chunk authentication failed at offset $currentPosition", e)
        }

        if (bytesRead <= 0) {
            return C.RESULT_END_OF_INPUT
        }

        currentPosition += bytesRead
        bytesRemaining -= bytesRead
        bytesTransferred(bytesRead)
        return bytesRead
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        currentUri = null
        currentPosition = 0L
        bytesRemaining = 0L
        val activeReader = reader
        reader = null
        try {
            activeReader?.close()
        } finally {
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }

    /**
     * Injectable Media3 [DataSource.Factory] for binding [VaultDataSource] to `ExoPlayer` /
     * `ProgressiveMediaSource.Factory` in `S05` Vault Player and instrumented tests.
     */
    @Singleton
    class Factory @Inject constructor(
        private val vaultCryptoEngine: VaultCryptoEngine,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = VaultDataSource(vaultCryptoEngine)
    }
}
