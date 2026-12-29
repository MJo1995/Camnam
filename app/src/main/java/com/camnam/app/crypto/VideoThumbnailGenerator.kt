package com.camnam.app.crypto

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.Arrays
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Extracts a single scaled JPEG video frame in RAM from a private staging MP4
 * and immediately encrypts it into `vault/thumbs/<uuid>.thumb.cnv`.
 *
 * Never writes plaintext thumbnail images to disk or shared storage.
 */
@Singleton
class VideoThumbnailGenerator @Inject constructor(
    private val vaultCryptoEngine: VaultCryptoEngine,
) {
    /**
     * Generates an encrypted `.thumb.cnv` file from [stagingVideoFile].
     * Returns `true` if a frame was extracted and encrypted, `false` if extraction failed.
     */
    fun generateEncryptedThumbnail(
        stagingVideoFile: File,
        destThumbCnvFile: File,
        maxDimensionPx: Int = DEFAULT_MAX_DIMENSION_PX,
        jpegQuality: Int = DEFAULT_JPEG_QUALITY,
    ): Boolean {
        if (!stagingVideoFile.exists() || stagingVideoFile.length() <= 0L) {
            return false
        }
        val retriever = MediaMetadataRetriever()
        var frame: Bitmap? = null
        var scaled: Bitmap? = null
        var jpegBytes: ByteArray? = null
        try {
            retriever.setDataSource(stagingVideoFile.absolutePath)
            frame = retriever.getFrameAtTime(
                FRAME_TIME_US,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
            ) ?: retriever.getFrameAtTime(0L)
                ?: return false

            val targetBitmap = scaleDownIfNeeded(frame, maxDimensionPx)
            if (targetBitmap !== frame) {
                scaled = targetBitmap
            }

            jpegBytes = ByteArrayOutputStream().use { out ->
                if (!targetBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)) {
                    return false
                }
                out.toByteArray()
            }
            if (jpegBytes.isEmpty()) return false

            val encrypted = vaultCryptoEngine.encryptBytes(jpegBytes)
            destThumbCnvFile.parentFile?.mkdirs()
            val tempFile = File(destThumbCnvFile.parentFile, "${destThumbCnvFile.name}.part")
            try {
                FileOutputStream(tempFile).use { fos ->
                    fos.write(encrypted)
                    fos.fd.sync()
                }
                if (!tempFile.renameTo(destThumbCnvFile)) {
                    FileInputStream(tempFile).use { input ->
                        FileOutputStream(destThumbCnvFile).use { fos ->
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
            return true
        } catch (_: RuntimeException) {
            return false
        } catch (_: IOException) {
            return false
        } catch (_: GeneralSecurityException) {
            return false
        } finally {
            jpegBytes?.let { Arrays.fill(it, 0) }
            scaled?.recycle()
            frame?.recycle()
            try {
                retriever.release()
            } catch (_: RuntimeException) {
                // Ignore retriever release errors on truncated staging chunks.
            }
        }
    }

    private fun scaleDownIfNeeded(source: Bitmap, maxDimensionPx: Int): Bitmap {
        val width = source.width
        val height = source.height
        if (width <= maxDimensionPx && height <= maxDimensionPx) {
            return source
        }
        val scale = maxDimensionPx.toFloat() / maxOf(width, height).toFloat()
        val targetW = (width * scale).toInt().coerceAtLeast(1)
        val targetH = (height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, targetW, targetH, true)
    }

    companion object {
        const val DEFAULT_MAX_DIMENSION_PX = 480
        const val DEFAULT_JPEG_QUALITY = 80
        private const val FRAME_TIME_US = 500_000L // 0.5s into recording
    }
}
