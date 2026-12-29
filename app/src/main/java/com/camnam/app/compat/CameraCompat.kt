package com.camnam.app.compat

import android.media.CamcorderProfile
import android.media.EncoderProfiles
import android.media.MediaRecorder
import android.os.Build
import android.util.Size

/**
 * Hardware-clamped video/audio encoding parameters resolved for a Camera2 lens
 * across API 29–30 (`CamcorderProfile`) and API 31–36 (`EncoderProfiles`).
 */
data class ResolvedVideoProfile(
    val width: Int,
    val height: Int,
    val frameRate: Int,
    val videoBitRate: Int,
    val videoEncoder: Int,
    val audioSampleRate: Int,
    val audioBitRate: Int,
)

/**
 * Isolates API 29–36 Camera2 / `EncoderProfiles` / `CamcorderProfile` checks
 * inside `com.camnam.app.compat.*` per `ARCHITECTURE.md §4.1`.
 */
object CameraCompat {

    private const val DEFAULT_FPS = 30
    private const val MIN_VIDEO_BIT_RATE = 1_500_000
    private const val DEFAULT_AUDIO_SAMPLE_RATE = 44_100
    private const val DEFAULT_AUDIO_BIT_RATE = 128_000

    /**
     * Resolves hardware-supported video recording parameters for [cameraId], clamping the
     * user's requested resolution ([requestedWidth] x [requestedHeight]) to [supportedSizes]
     * from `StreamConfigurationMap.getOutputSizes(MediaRecorder::class.java)`.
     */
    fun resolveVideoProfile(
        cameraId: String,
        requestedWidth: Int,
        requestedHeight: Int,
        defaultBitRate: Int,
        preferredQuality: Int,
        supportedSizes: List<Size>,
    ): ResolvedVideoProfile {
        val sizePairs = supportedSizes.map { it.width to it.height }
        val (clampedW, clampedH) = selectClampedSize(
            requestedWidth = requestedWidth,
            requestedHeight = requestedHeight,
            supportedSizes = sizePairs,
        )

        val fallbackQualities = buildQualityFallbackChain(preferredQuality)
        val platformProfile = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            queryEncoderProfilesApi31(cameraId, fallbackQualities)
        } else {
            queryCamcorderProfileLegacy(cameraId, fallbackQualities)
        }

        val frameRate = (platformProfile?.frameRate ?: DEFAULT_FPS).coerceIn(15, 60)
        val videoBitRate = clampVideoBitRate(
            platformBitRate = platformProfile?.videoBitRate,
            defaultBitRate = defaultBitRate,
        )
        val videoEncoder = platformProfile?.videoEncoder ?: MediaRecorder.VideoEncoder.H264
        val audioSampleRate = (platformProfile?.audioSampleRate ?: DEFAULT_AUDIO_SAMPLE_RATE)
            .coerceAtLeast(16_000)
        val audioBitRate = (platformProfile?.audioBitRate ?: DEFAULT_AUDIO_BIT_RATE)
            .coerceAtLeast(64_000)

        return ResolvedVideoProfile(
            width = clampedW,
            height = clampedH,
            frameRate = frameRate,
            videoBitRate = videoBitRate,
            videoEncoder = videoEncoder,
            audioSampleRate = audioSampleRate,
            audioBitRate = audioBitRate,
        )
    }

    /**
     * Pure-Kotlin video bitrate clamp preventing fallback profiles (e.g., `QUALITY_HIGH` 4K)
     * from assigning an excessive bitrate to a lower clamped resolution (e.g., 720p).
     */
    fun clampVideoBitRate(
        platformBitRate: Int?,
        defaultBitRate: Int,
    ): Int {
        val maxBitRate = ((defaultBitRate.toLong() * 3L) / 2L)
            .coerceAtLeast(MIN_VIDEO_BIT_RATE.toLong())
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        val candidate = platformBitRate ?: defaultBitRate
        return candidate.coerceIn(MIN_VIDEO_BIT_RATE, maxBitRate)
    }

    /**
     * Pure-Kotlin size clamping helper (JVM unit-testable).
     * Picks the largest supported resolution whose width and height do not exceed the requested
     * bounds (preferring an exact match, then 16:9 / highest area within bounds), or falls back
     * to the smallest supported size if every supported size exceeds the requested dimensions.
     */
    fun selectClampedSize(
        requestedWidth: Int,
        requestedHeight: Int,
        supportedSizes: List<Pair<Int, Int>>,
    ): Pair<Int, Int> {
        if (supportedSizes.isEmpty()) {
            return requestedWidth to requestedHeight
        }

        // Exact match first.
        supportedSizes.firstOrNull { (w, h) ->
            w == requestedWidth && h == requestedHeight
        }?.let { return it }

        val withinBounds = supportedSizes.filter { (w, h) ->
            w <= requestedWidth && h <= requestedHeight
        }
        if (withinBounds.isNotEmpty()) {
            val targetAspect = requestedWidth.toDouble() / requestedHeight.coerceAtLeast(1).toDouble()
            return withinBounds.maxWith(
                compareBy<Pair<Int, Int>> { (w, h) -> w.toLong() * h.toLong() }
                    .thenByDescending { (w, h) ->
                        val aspect = w.toDouble() / h.coerceAtLeast(1).toDouble()
                        kotlin.math.abs(aspect - targetAspect)
                    },
            )
        }

        // If all hardware sizes are larger than requested, pick the smallest valid one.
        return supportedSizes.minBy { (w, h) -> w.toLong() * h.toLong() }
    }

    private fun buildQualityFallbackChain(preferredQuality: Int): List<Int> = buildList {
        add(preferredQuality)
        if (preferredQuality != CamcorderProfile.QUALITY_1080P) {
            add(CamcorderProfile.QUALITY_1080P)
        }
        if (preferredQuality != CamcorderProfile.QUALITY_720P) {
            add(CamcorderProfile.QUALITY_720P)
        }
        add(CamcorderProfile.QUALITY_HIGH)
        add(CamcorderProfile.QUALITY_LOW)
    }.distinct()

    private fun queryEncoderProfilesApi31(
        cameraId: String,
        qualities: List<Int>,
    ): PlatformProfileMetrics? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        for (quality in qualities) {
            val profiles: EncoderProfiles = runCatching {
                CamcorderProfile.getAll(cameraId, quality)
            }.getOrNull() ?: continue

            val video = profiles.videoProfiles.firstOrNull { it != null } ?: continue
            val audio = profiles.audioProfiles.firstOrNull { it != null }
            val encoder = when (video.codec) {
                MediaRecorder.VideoEncoder.HEVC -> MediaRecorder.VideoEncoder.HEVC
                MediaRecorder.VideoEncoder.H264 -> MediaRecorder.VideoEncoder.H264
                else -> MediaRecorder.VideoEncoder.H264
            }
            return PlatformProfileMetrics(
                frameRate = video.frameRate,
                videoBitRate = video.bitrate,
                videoEncoder = encoder,
                audioSampleRate = audio?.sampleRate ?: DEFAULT_AUDIO_SAMPLE_RATE,
                audioBitRate = audio?.bitrate ?: DEFAULT_AUDIO_BIT_RATE,
            )
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun queryCamcorderProfileLegacy(
        cameraId: String,
        qualities: List<Int>,
    ): PlatformProfileMetrics? {
        val numericId = cameraId.toIntOrNull() ?: return null
        for (quality in qualities) {
            val hasProfile = runCatching {
                CamcorderProfile.hasProfile(numericId, quality)
            }.getOrDefault(false)
            if (!hasProfile) continue

            val profile = runCatching {
                CamcorderProfile.get(numericId, quality)
            }.getOrNull() ?: continue

            val encoder = when (profile.videoCodec) {
                MediaRecorder.VideoEncoder.HEVC -> MediaRecorder.VideoEncoder.HEVC
                MediaRecorder.VideoEncoder.H264 -> MediaRecorder.VideoEncoder.H264
                else -> MediaRecorder.VideoEncoder.H264
            }
            return PlatformProfileMetrics(
                frameRate = profile.videoFrameRate,
                videoBitRate = profile.videoBitRate,
                videoEncoder = encoder,
                audioSampleRate = profile.audioSampleRate,
                audioBitRate = profile.audioBitRate,
            )
        }
        return null
    }

    private data class PlatformProfileMetrics(
        val frameRate: Int,
        val videoBitRate: Int,
        val videoEncoder: Int,
        val audioSampleRate: Int,
        val audioBitRate: Int,
    )
}
