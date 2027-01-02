package com.camnam.app.compat

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telephony.SubscriptionManager
import java.util.concurrent.Executor
import kotlinx.serialization.Serializable

/**
 * Privacy-safe SIM subscription fingerprint derived strictly from `SubscriptionInfo`
 * metadata (`subscriptionId`, `carrierId`, `simSlotIndex`, `mccString`, `mncString`).
 * Never reads restricted `getIccId()`.
 */
@Serializable
data class SimFingerprint(
    val subscriptionId: Int,
    val carrierId: Int,
    val simSlotIndex: Int,
    val mccString: String?,
    val mncString: String?,
) {
    fun stableKey(): String =
        "$subscriptionId:$carrierId:$simSlotIndex:${mccString.orEmpty()}:${mncString.orEmpty()}"
}

/**
 * API 29–36 `SubscriptionManager` compatibility wrapper for dynamic SIM change detection
 * without `getIccId()` or static `SIM_STATE_CHANGED` receivers.
 */
object SimCompat {

    @SuppressLint("MissingPermission")
    fun readActiveSimFingerprints(context: Context): List<SimFingerprint> {
        val manager = context.getSystemService(SubscriptionManager::class.java) ?: return emptyList()
        val infos = try {
            manager.activeSubscriptionInfoList.orEmpty()
        } catch (_: SecurityException) {
            return emptyList()
        }
        return infos.map { info ->
            SimFingerprint(
                subscriptionId = info.subscriptionId,
                carrierId = info.carrierId,
                simSlotIndex = info.simSlotIndex,
                mccString = info.mccString,
                mncString = info.mncString,
            )
        }.sortedBy { it.simSlotIndex }
    }

    fun isTransientIncompleteMetadata(sim: SimFingerprint): Boolean =
        sim.carrierId < 0 || sim.mccString.isNullOrBlank() || sim.mncString.isNullOrBlank()

    /**
     * Returns `true` when [sim] has transient incomplete metadata during roaming or carrier-config
     * reload (`carrierId < 0` or blank `mcc`/`mnc`) while its `(subscriptionId, simSlotIndex)`
     * already matches a SIM in the trusted [baseline].
     */
    fun isTransientIncompleteForTrustedSlot(
        baseline: List<SimFingerprint>,
        sim: SimFingerprint,
    ): Boolean {
        if (!isTransientIncompleteMetadata(sim)) return false
        return baseline.any { trusted ->
            trusted.subscriptionId == sim.subscriptionId &&
                trusted.simSlotIndex == sim.simSlotIndex
        }
    }

    /**
     * Pure comparison detecting SIM insertion, slot move, or carrier/MCC/MNC change
     * against a previously captured baseline inventory.
     *
     * Returns `false` when [baseline] is empty (first capture) or when [current] is empty
     * (airplane mode / transient radio reset where no SIM is available to send SMS anyway).
     */
    fun hasSimInventoryChanged(
        baseline: List<SimFingerprint>,
        current: List<SimFingerprint>,
    ): Boolean {
        if (baseline.isEmpty() || current.isEmpty()) return false
        val baselineKeys = baseline.mapTo(HashSet()) { it.stableKey() }
        val currentKeys = current.mapTo(HashSet()) { it.stableKey() }
        return baselineKeys != currentKeys
    }

    fun addOnSubscriptionsChangedListener(
        context: Context,
        executor: Executor,
        listener: SubscriptionManager.OnSubscriptionsChangedListener,
    ): Boolean {
        val manager = context.getSystemService(SubscriptionManager::class.java) ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                manager.addOnSubscriptionsChangedListener(executor, listener)
            } else {
                @Suppress("DEPRECATION")
                manager.addOnSubscriptionsChangedListener(listener)
            }
            true
        } catch (_: SecurityException) {
            false
        }
    }

    fun removeOnSubscriptionsChangedListener(
        context: Context,
        listener: SubscriptionManager.OnSubscriptionsChangedListener,
    ) {
        val manager = context.getSystemService(SubscriptionManager::class.java) ?: return
        runCatching { manager.removeOnSubscriptionsChangedListener(listener) }
    }

    /**
     * Resolves active, non-opportunistic SIM subscription IDs in priority order for outbound
     * emergency SMS on Dual-SIM devices (including when OS default SMS SIM is "Ask every time").
     */
    @SuppressLint("MissingPermission")
    fun readOutboundSmsSubscriptionIds(
        context: Context,
        explicitReplySubId: Int? = null,
        preferredConfigSubId: Int? = null,
    ): List<Int> {
        if (isConcreteSubscriptionId(explicitReplySubId)) {
            return listOf(explicitReplySubId!!)
        }
        val defaultSmsSubId = runCatching {
            SubscriptionManager.getDefaultSmsSubscriptionId()
        }.getOrDefault(SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        val manager = context.getSystemService(SubscriptionManager::class.java)
        val activeNonOpportunistic = if (manager != null) {
            try {
                manager.activeSubscriptionInfoList.orEmpty()
                    .filter { !it.isOpportunistic && isConcreteSubscriptionId(it.subscriptionId) }
                    .sortedBy { it.simSlotIndex }
                    .map { it.subscriptionId }
            } catch (_: SecurityException) {
                emptyList()
            }
        } else {
            emptyList()
        }
        return rankOutboundSubscriptionIds(
            explicitReplySubId = explicitReplySubId,
            preferredConfigSubId = preferredConfigSubId,
            defaultSmsSubId = defaultSmsSubId,
            activeNonOpportunisticSubIds = activeNonOpportunistic,
        )
    }

    fun isConcreteSubscriptionId(subscriptionId: Int?): Boolean =
        subscriptionId != null &&
            subscriptionId >= 0 &&
            subscriptionId != SubscriptionManager.DEFAULT_SUBSCRIPTION_ID

    /**
     * Pure-Kotlin deterministic outbound SIM ranking (`ISS-04`):
     * 1. Explicit incoming reply `subscriptionId` (strict reply affinity, no cross-SIM leak).
     * 2. User-configured preferred SMS SIM (if active or inventory unreadable).
     * 3. OS default SMS SIM (if concrete and active or inventory unreadable).
     * 4. Remaining active non-opportunistic SIMs in slot order (enabling automatic Dual-SIM
     *    resolution on "Ask every time" devices and automatic secondary-SIM failover).
     */
    fun rankOutboundSubscriptionIds(
        explicitReplySubId: Int? = null,
        preferredConfigSubId: Int? = null,
        defaultSmsSubId: Int = SubscriptionManager.INVALID_SUBSCRIPTION_ID,
        activeNonOpportunisticSubIds: List<Int> = emptyList(),
    ): List<Int> {
        if (isConcreteSubscriptionId(explicitReplySubId)) {
            return listOf(explicitReplySubId!!)
        }
        val activeSet = activeNonOpportunisticSubIds.filter(::isConcreteSubscriptionId)
        val ranked = LinkedHashSet<Int>()
        if (isConcreteSubscriptionId(preferredConfigSubId) &&
            (activeSet.isEmpty() || preferredConfigSubId in activeSet)
        ) {
            ranked.add(preferredConfigSubId!!)
        }
        if (isConcreteSubscriptionId(defaultSmsSubId) &&
            (activeSet.isEmpty() || defaultSmsSubId in activeSet)
        ) {
            ranked.add(defaultSmsSubId)
        }
        for (subId in activeSet) {
            ranked.add(subId)
        }
        if (ranked.isEmpty()) {
            ranked.add(SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        }
        return ranked.toList()
    }
}
