package com.camnam.app.engine.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.CellIdentityGsm
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellIdentityWcdma
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.CellSignalStrengthNr
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.Executor
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Offline serving cell-tower snapshot reader used as Fallback 3 when no GPS/Fused/Last-Known
 * coordinates are available.
 */
interface CellTowerReader {
    suspend fun readServingCell(timeoutMs: Long = DEFAULT_TIMEOUT_MS): LocationOutcome.CellTowerFallback?

    companion object {
        const val DEFAULT_TIMEOUT_MS = 2_000L
    }
}

/**
 * Pure-Kotlin snapshot candidate extracted from platform [CellInfo] objects for deterministic
 * selection and unit testing.
 */
data class ServingCellCandidate(
    val isRegistered: Boolean,
    val radioType: String, // "NR", "LTE", "WCDMA", "GSM"
    val mcc: String?,
    val mnc: String?,
    val lacOrTac: Long,
    val cellId: Long,
    val signalDbm: Int?,
)

/**
 * Pure-Kotlin selector preferring registered serving cells in modern-radio order
 * (`NR` > `LTE` > `WCDMA` > `GSM`) with valid MCC/MNC/LAC-TAC/CellID values.
 */
object CellTowerSelector {

    private val radioPriority = mapOf(
        "NR" to 0,
        "LTE" to 1,
        "WCDMA" to 2,
        "GSM" to 3,
    )

    fun selectBestServingCell(
        candidates: Iterable<ServingCellCandidate>,
    ): LocationOutcome.CellTowerFallback? {
        return candidates
            .asSequence()
            .filter { candidate ->
                candidate.isRegistered &&
                    !candidate.mcc.isNullOrBlank() &&
                    !candidate.mnc.isNullOrBlank() &&
                    candidate.lacOrTac >= 0L &&
                    candidate.cellId >= 0L &&
                    candidate.radioType in radioPriority
            }
            .minWithOrNull(
                compareBy<ServingCellCandidate> { radioPriority[it.radioType] ?: Int.MAX_VALUE }
                    .thenByDescending { it.signalDbm ?: Int.MIN_VALUE },
            )
            ?.let { chosen ->
                LocationOutcome.CellTowerFallback(
                    radioType = chosen.radioType,
                    mcc = chosen.mcc!!,
                    mnc = chosen.mnc!!,
                    lacOrTac = chosen.lacOrTac,
                    cellId = chosen.cellId,
                    signalDbm = chosen.signalDbm,
                )
            }
    }
}

@Singleton
class AndroidCellTowerReader @Inject constructor(
    @ApplicationContext private val context: Context,
) : CellTowerReader {

    private val directExecutor = Executor { command -> command.run() }

    @SuppressLint("MissingPermission")
    override suspend fun readServingCell(timeoutMs: Long): LocationOutcome.CellTowerFallback? {
        if (!hasFineLocationPermission()) return null
        val telephonyManager = context.getSystemService(TelephonyManager::class.java) ?: return null

        val freshCells: List<CellInfo>? = withTimeoutOrNull(timeoutMs.coerceAtLeast(250L)) {
            requestFreshCellInfo(telephonyManager)
        }

        val cells = if (!freshCells.isNullOrEmpty()) {
            freshCells
        } else {
            runCatching { telephonyManager.allCellInfo }.getOrNull().orEmpty()
        }

        if (cells.isEmpty()) return null
        return CellTowerSelector.selectBestServingCell(cells.mapNotNull(::toCandidate))
    }

    private fun hasFineLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private suspend fun requestFreshCellInfo(
        telephonyManager: TelephonyManager,
    ): List<CellInfo>? = suspendCancellableCoroutine { cont ->
        try {
            telephonyManager.requestCellInfoUpdate(
                directExecutor,
                object : TelephonyManager.CellInfoCallback() {
                    override fun onCellInfo(cellInfo: MutableList<CellInfo>) {
                        if (cont.isActive) cont.resume(cellInfo)
                    }

                    override fun onError(errorCode: Int, detail: Throwable?) {
                        if (cont.isActive) cont.resume(null)
                    }
                },
            )
        } catch (_: SecurityException) {
            if (cont.isActive) cont.resume(null)
        } catch (_: RuntimeException) {
            if (cont.isActive) cont.resume(null)
        }
    }

    private fun toCandidate(info: CellInfo): ServingCellCandidate? {
        return when (info) {
            is CellInfoNr -> {
                val id = info.cellIdentity as? CellIdentityNr ?: return null
                val tac = id.tac
                val nci = id.nci
                if (tac == CellInfo.UNAVAILABLE || nci == CellInfo.UNAVAILABLE_LONG) return null
                val dbm = (info.cellSignalStrength as? CellSignalStrengthNr)?.dbm
                    ?.takeUnless { it == CellInfo.UNAVAILABLE }
                ServingCellCandidate(
                    isRegistered = info.isRegistered,
                    radioType = "NR",
                    mcc = id.mccString,
                    mnc = id.mncString,
                    lacOrTac = tac.toLong(),
                    cellId = nci,
                    signalDbm = dbm,
                )
            }
            is CellInfoLte -> {
                val id: CellIdentityLte = info.cellIdentity
                val tac = id.tac
                val ci = id.ci
                if (tac == CellInfo.UNAVAILABLE || ci == CellInfo.UNAVAILABLE) return null
                val dbm = info.cellSignalStrength.dbm.takeUnless { it == CellInfo.UNAVAILABLE }
                ServingCellCandidate(
                    isRegistered = info.isRegistered,
                    radioType = "LTE",
                    mcc = id.mccString,
                    mnc = id.mncString,
                    lacOrTac = tac.toLong(),
                    cellId = ci.toLong(),
                    signalDbm = dbm,
                )
            }
            is CellInfoWcdma -> {
                val id: CellIdentityWcdma = info.cellIdentity
                val lac = id.lac
                val cid = id.cid
                if (lac == CellInfo.UNAVAILABLE || cid == CellInfo.UNAVAILABLE) return null
                val dbm = info.cellSignalStrength.dbm.takeUnless { it == CellInfo.UNAVAILABLE }
                ServingCellCandidate(
                    isRegistered = info.isRegistered,
                    radioType = "WCDMA",
                    mcc = id.mccString,
                    mnc = id.mncString,
                    lacOrTac = lac.toLong(),
                    cellId = cid.toLong(),
                    signalDbm = dbm,
                )
            }
            is CellInfoGsm -> {
                val id: CellIdentityGsm = info.cellIdentity
                val lac = id.lac
                val cid = id.cid
                if (lac == CellInfo.UNAVAILABLE || cid == CellInfo.UNAVAILABLE) return null
                val dbm = info.cellSignalStrength.dbm.takeUnless { it == CellInfo.UNAVAILABLE }
                ServingCellCandidate(
                    isRegistered = info.isRegistered,
                    radioType = "GSM",
                    mcc = id.mccString,
                    mnc = id.mncString,
                    lacOrTac = lac.toLong(),
                    cellId = cid.toLong(),
                    signalDbm = dbm,
                )
            }
            else -> null
        }
    }
}
