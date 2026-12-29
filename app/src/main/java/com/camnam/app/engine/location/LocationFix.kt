package com.camnam.app.engine.location

/**
 * Pure-Kotlin representation of a candidate geographic fix independent of `android.location.Location`,
 * using monotonic [elapsedRealtimeNanos] for wall-clock-immune freshness scoring.
 */
data class LocationFix(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float,
    val provider: String,
    val elapsedRealtimeNanos: Long,
) {
    fun ageMs(nowElapsedRealtimeNanos: Long): Long =
        ((nowElapsedRealtimeNanos - elapsedRealtimeNanos).coerceAtLeast(0L)) / NANOS_PER_MILLI

    fun toCoordinatesOutcome(
        ageMs: Long,
        isLastKnownFallback: Boolean,
    ): LocationOutcome.Coordinates = LocationOutcome.Coordinates(
        latitude = latitude,
        longitude = longitude,
        accuracyMeters = accuracyMeters,
        provider = provider,
        ageMs = ageMs,
        isLastKnownFallback = isLastKnownFallback,
    )

    companion object {
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}

/**
 * Unified offline location result returned by [LocationEngine] across all safety consumers.
 * Canonical contract: `docs/ARCHITECTURE.md §2.2`.
 */
sealed interface LocationOutcome {
    data class Coordinates(
        val latitude: Double,
        val longitude: Double,
        val accuracyMeters: Float,
        val provider: String,
        val ageMs: Long,
        val isLastKnownFallback: Boolean,
    ) : LocationOutcome

    data class CellTowerFallback(
        val radioType: String, // "NR", "LTE", "WCDMA", "GSM"
        val mcc: String,
        val mnc: String,
        val lacOrTac: Long,
        val cellId: Long,
        val signalDbm: Int?,
    ) : LocationOutcome {
        /**
         * Formats the raw zero-URL Cell Tower tuple used by SMS #2 fallback payloads.
         */
        fun toSmsPayload(): String {
            val areaLabel = if (radioType == "NR" || radioType == "LTE") "TAC" else "LAC"
            return "CELL $radioType MCC:$mcc MNC:$mnc $areaLabel:$lacOrTac CID:$cellId"
        }
    }

    data class Unavailable(val reason: String) : LocationOutcome
}
