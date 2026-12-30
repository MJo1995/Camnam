package com.camnam.app.ui.vault

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.camnam.app.crypto.VaultAuthGate
import com.camnam.app.crypto.VaultCryptoEngine
import com.camnam.app.data.VaultEntry
import com.camnam.app.data.VaultMediaType
import com.camnam.app.data.VaultRepository
import com.camnam.app.di.IoDispatcher
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.Arrays
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

sealed interface VaultBitmapResult {
    data class Loaded(val bitmap: Bitmap) : VaultBitmapResult
    data object Missing : VaultBitmapResult
    data object DecryptError : VaultBitmapResult
}

/**
 * Abstract port for in-memory thumbnail/photo decryption so ViewModels remain JVM unit-testable.
 */
interface VaultMediaPreviewPort {
    suspend fun loadThumbnail(entry: VaultEntry): VaultBitmapResult
    suspend fun loadFullPhoto(entry: VaultEntry): VaultBitmapResult
    fun evict(entryId: String)
    fun evictFullPhoto(entryId: String)
    fun clearAll()
}

/**
 * Pure-RAM thumbnail & intruder-photo decryptor backed by bounded [LruCache] (`<= 8 MB`).
 *
 * Security invariants:
 * - Zero temp files in `cacheDir`, `filesDir`, or `MediaStore`.
 * - Zeroes EVERY intermediate growing byte buffer + final buffer unconditionally before GC.
 * - Decodes directly from internal buffer without duplicate `toByteArray()` heap copy.
 * - Prevents TOCTOU cache repopulation after `ON_STOP` lock or `RemoteWipe` via `cacheLock`
 *   + `clearGeneration` + `vaultAuthGate.isSessionValid()`.
 * - Converts crypto/IO/OOM faults cleanly into [VaultBitmapResult.DecryptError] (never crashes).
 */
@Singleton
class AndroidVaultMediaPreviewPort @Inject constructor(
    private val vaultAuthGate: VaultAuthGate,
    private val vaultRepository: VaultRepository,
    private val vaultCryptoEngine: VaultCryptoEngine,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : VaultMediaPreviewPort {

    private val cacheLock = Any()
    private var clearGeneration = 0L

    private val memoryCache = object : LruCache<String, Bitmap>(MAX_CACHE_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

    override suspend fun loadThumbnail(entry: VaultEntry): VaultBitmapResult =
        loadBitmap(
            entry = entry,
            cacheKey = thumbKey(entry.id),
            maxDimensionPx = THUMB_MAX_DIMENSION_PX,
            isThumbnail = true,
        )

    override suspend fun loadFullPhoto(entry: VaultEntry): VaultBitmapResult =
        loadBitmap(
            entry = entry,
            cacheKey = fullKey(entry.id),
            maxDimensionPx = FULL_PHOTO_MAX_DIMENSION_PX,
            isThumbnail = false,
        )

    override fun evict(entryId: String) {
        synchronized(cacheLock) {
            memoryCache.remove(thumbKey(entryId))
            memoryCache.remove(fullKey(entryId))
        }
    }

    override fun evictFullPhoto(entryId: String) {
        synchronized(cacheLock) {
            memoryCache.remove(fullKey(entryId))
        }
    }

    override fun clearAll() {
        synchronized(cacheLock) {
            clearGeneration += 1L
            memoryCache.evictAll()
        }
    }

    private suspend fun loadBitmap(
        entry: VaultEntry,
        cacheKey: String,
        maxDimensionPx: Int,
        isThumbnail: Boolean,
    ): VaultBitmapResult = withContext(ioDispatcher) {
        val genBefore: Long
        val wipeGenBefore: Long
        synchronized(cacheLock) {
            if (!vaultAuthGate.isSessionValid()) {
                return@withContext VaultBitmapResult.Missing
            }
            memoryCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { cached ->
                return@withContext VaultBitmapResult.Loaded(cached)
            }
            genBefore = clearGeneration
            wipeGenBefore = vaultRepository.currentWipeGeneration()
        }

        val targetFile = when {
            isThumbnail && entry.mediaType == VaultMediaType.VIDEO ->
                vaultRepository.thumbnailFileFor(entry.id)
            else -> vaultRepository.mediaFileFor(entry.id, entry.mediaType)
        }
        if (!targetFile.exists() || !targetFile.isFile || targetFile.length() <= 0L) {
            return@withContext VaultBitmapResult.Missing
        }

        val initialCap = targetFile.length().coerceIn(4_096L, MAX_INITIAL_BUFFER_BYTES).toInt()
        val out = ZeroingByteArrayOutputStream(initialCap)
        try {
            vaultCryptoEngine.decryptFile(targetFile, out)
            val byteLength = out.size()
            if (byteLength <= 0) {
                return@withContext VaultBitmapResult.DecryptError
            }
            val decoded = decodeDownsampledBitmap(out.rawBuffer(), byteLength, maxDimensionPx)
                ?: return@withContext VaultBitmapResult.DecryptError

            // Guard atomically against lock / clearAll / RemoteWipe racing during decrypt.
            val cachedOk = synchronized(cacheLock) {
                if (clearGeneration == genBefore &&
                    vaultAuthGate.isSessionValid() &&
                    vaultRepository.currentWipeGeneration() == wipeGenBefore
                ) {
                    memoryCache.put(cacheKey, decoded)
                    true
                } else {
                    false
                }
            }
            if (cachedOk) {
                VaultBitmapResult.Loaded(decoded)
            } else {
                decoded.recycle()
                VaultBitmapResult.Missing
            }
        } catch (_: GeneralSecurityException) {
            VaultBitmapResult.DecryptError
        } catch (_: IOException) {
            VaultBitmapResult.DecryptError
        } catch (_: IllegalArgumentException) {
            VaultBitmapResult.DecryptError
        } catch (_: OutOfMemoryError) {
            clearAll()
            VaultBitmapResult.DecryptError
        } finally {
            out.wipe()
        }
    }

    private fun decodeDownsampledBitmap(
        bytes: ByteArray,
        length: Int,
        maxDimensionPx: Int,
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, length, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return null

        var sampleSize = 1
        while ((width / sampleSize) > maxDimensionPx * 2 || (height / sampleSize) > maxDimensionPx * 2) {
            sampleSize *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, length, decodeOpts)
    }

    /**
     * [ByteArrayOutputStream] variant that zeroes every superseded backing array immediately
     * during growth and avoids an extra duplicate copy when decoding bitmaps.
     */
    private class ZeroingByteArrayOutputStream(initialCapacity: Int) : ByteArrayOutputStream(initialCapacity) {
        private fun ensureZeroedGrowth(minCapacity: Int) {
            if (minCapacity <= buf.size) return
            val grownSize = maxOf(buf.size * 2, minCapacity)
            val newBuf = ByteArray(grownSize)
            System.arraycopy(buf, 0, newBuf, 0, count)
            Arrays.fill(buf, 0)
            buf = newBuf
        }

        override fun write(b: Int) {
            ensureZeroedGrowth(count + 1)
            buf[count] = b.toByte()
            count += 1
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            ensureZeroedGrowth(count + len)
            System.arraycopy(b, off, buf, count, len)
            count += len
        }

        fun rawBuffer(): ByteArray = buf

        fun wipe() {
            Arrays.fill(buf, 0)
            count = 0
        }
    }

    private fun thumbKey(id: String): String = "thumb:$id"
    private fun fullKey(id: String): String = "full:$id"

    companion object {
        private const val MAX_CACHE_KB = 8 * 1024 // 8 MB bounded in-RAM cache
        private const val MAX_INITIAL_BUFFER_BYTES = 16L * 1024L * 1024L
        private const val THUMB_MAX_DIMENSION_PX = 256
        private const val FULL_PHOTO_MAX_DIMENSION_PX = 1920
    }
}
