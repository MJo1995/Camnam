package com.camnam.app.ui.vault

import com.camnam.app.data.VaultEntry
import com.camnam.app.data.VaultMediaType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class VaultMediaFilter {
    ALL,
    VIDEOS,
    INTRUDER_PHOTOS,
}

/**
 * Pure-Kotlin filtering, export naming, and LTR metadata formatting rules for `S05` Vault.
 */
object VaultPolicy {

    /**
     * Omits `INTRUDER_PHOTOS` completely when `!supportsDeviceAdmin` (`play` flavor).
     */
    fun availableFilters(supportsDeviceAdmin: Boolean): List<VaultMediaFilter> =
        if (supportsDeviceAdmin) {
            listOf(VaultMediaFilter.ALL, VaultMediaFilter.VIDEOS, VaultMediaFilter.INTRUDER_PHOTOS)
        } else {
            listOf(VaultMediaFilter.ALL, VaultMediaFilter.VIDEOS)
        }

    fun clampFilter(
        requested: VaultMediaFilter,
        supportsDeviceAdmin: Boolean,
    ): VaultMediaFilter =
        if (!supportsDeviceAdmin && requested == VaultMediaFilter.INTRUDER_PHOTOS) {
            VaultMediaFilter.ALL
        } else {
            requested
        }

    fun filterEntries(
        entries: List<VaultEntry>,
        filter: VaultMediaFilter,
        supportsDeviceAdmin: Boolean,
    ): List<VaultEntry> {
        val visibleBase = if (supportsDeviceAdmin) {
            entries
        } else {
            entries.filter { it.mediaType == VaultMediaType.VIDEO }
        }
        return when (clampFilter(filter, supportsDeviceAdmin)) {
            VaultMediaFilter.ALL -> visibleBase
            VaultMediaFilter.VIDEOS -> visibleBase.filter { it.mediaType == VaultMediaType.VIDEO }
            VaultMediaFilter.INTRUDER_PHOTOS -> visibleBase.filter { it.mediaType == VaultMediaType.INTRUDER_PHOTO }
        }
    }

    fun suggestedExportFileName(entry: VaultEntry): String = when (entry.mediaType) {
        VaultMediaType.VIDEO -> "camnam_video_${entry.createdAtEpochMs}.mp4"
        VaultMediaType.INTRUDER_PHOTO -> "camnam_photo_${entry.createdAtEpochMs}.jpg"
    }

    fun mimeTypeFor(entry: VaultEntry): String = when (entry.mediaType) {
        VaultMediaType.VIDEO -> "video/mp4"
        VaultMediaType.INTRUDER_PHOTO -> "image/jpeg"
    }

    fun formatDuration(durationMs: Long): String {
        val totalSeconds = (durationMs.coerceAtLeast(0L)) / 1_000L
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun formatFileSize(bytes: Long): String {
        val safeBytes = bytes.coerceAtLeast(0L)
        val kb = safeBytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(Locale.US, "%.1f GB", gb)
            mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
            kb >= 1.0 -> String.format(Locale.US, "%.0f KB", kb)
            else -> String.format(Locale.US, "%d B", safeBytes)
        }
    }

    fun formatTimestampLtr(epochMs: Long): String {
        val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        return formatter.format(Date(epochMs.coerceAtLeast(0L)))
    }
}
