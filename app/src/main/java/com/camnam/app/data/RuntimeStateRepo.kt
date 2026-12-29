package com.camnam.app.data

import androidx.datastore.core.DataStore
import com.camnam.app.crypto.EncryptedDataStoreFactory
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable

/**
 * Schema for `camnam_runtime_state.pb` (Tink AEAD encrypted) per `ARCHITECTURE.md §5.2`.
 */
@Serializable
data class RuntimeStatePreferences(
    val knownSimFingerprintsJson: String = "[]",
    val lowBatteryAlertSentLatch: Boolean = false,
    val safetyTimerMainDeadlineEpochMs: Long = 0L,
    val safetyTimerGraceDeadlineEpochMs: Long = 0L,
    val chargerAlarmArmed: Boolean = false,
    val failedUnlockCount: Int = 0,
    val activeSosTrackingEndEpochMs: Long = 0L,
    val activeSosTrackingIntervalMin: Int = 5,
    val activeAntiTheftTrackingEndEpochMs: Long = 0L,
    val activeAntiTheftSender: String = "",
    val activeAntiTheftSubId: Int = -1,
)

@Singleton
class RuntimeStateRepo internal constructor(
    private val dataStore: DataStore<RuntimeStatePreferences>,
) {
    @Inject
    constructor(factory: EncryptedDataStoreFactory) : this(
        dataStore = factory.create(
            fileName = FILE_NAME,
            kSerializer = RuntimeStatePreferences.serializer(),
            defaultValue = RuntimeStatePreferences(),
        ),
    )

    val data: Flow<RuntimeStatePreferences> = dataStore.data

    suspend fun current(): RuntimeStatePreferences = dataStore.data.first()

    suspend fun update(
        transform: (RuntimeStatePreferences) -> RuntimeStatePreferences,
    ): RuntimeStatePreferences = dataStore.updateData(transform)

    suspend fun clearSafetyTimer(): RuntimeStatePreferences = update { state ->
        state.copy(
            safetyTimerMainDeadlineEpochMs = 0L,
            safetyTimerGraceDeadlineEpochMs = 0L,
        )
    }

    suspend fun setChargerAlarmArmed(armed: Boolean): RuntimeStatePreferences = update { state ->
        state.copy(chargerAlarmArmed = armed)
    }

    suspend fun persist(persisted: com.camnam.app.coordinator.PersistedRuntimeState): RuntimeStatePreferences =
        update { existing ->
            existing.copy(
                lowBatteryAlertSentLatch = persisted.lowBatteryAlertSentLatch,
                safetyTimerMainDeadlineEpochMs = persisted.safetyTimerMainDeadlineEpochMs ?: 0L,
                safetyTimerGraceDeadlineEpochMs = persisted.safetyTimerGraceDeadlineEpochMs ?: 0L,
                chargerAlarmArmed = persisted.chargerAlarmArmed,
                failedUnlockCount = persisted.failedUnlockCount,
                activeSosTrackingEndEpochMs = persisted.activeSosTrackingEndEpochMs ?: 0L,
                activeSosTrackingIntervalMin = persisted.activeSosTrackingIntervalMin
                    ?: existing.activeSosTrackingIntervalMin,
                activeAntiTheftTrackingEndEpochMs = persisted.activeAntiTheftTrackingEndEpochMs ?: 0L,
                activeAntiTheftSender = persisted.activeAntiTheftSender.orEmpty(),
                activeAntiTheftSubId = persisted.activeAntiTheftSubId ?: -1,
            )
        }

    companion object {
        const val FILE_NAME = "camnam_runtime_state.pb"
    }
}

fun RuntimeStatePreferences.toPersistedRuntimeState(): com.camnam.app.coordinator.PersistedRuntimeState =
    com.camnam.app.coordinator.PersistedRuntimeState(
        safetyTimerMainDeadlineEpochMs = safetyTimerMainDeadlineEpochMs.takeIf { it > 0L },
        safetyTimerGraceDeadlineEpochMs = safetyTimerGraceDeadlineEpochMs.takeIf { it > 0L },
        chargerAlarmArmed = chargerAlarmArmed,
        lowBatteryAlertSentLatch = lowBatteryAlertSentLatch,
        failedUnlockCount = failedUnlockCount,
        activeSosTrackingEndEpochMs = activeSosTrackingEndEpochMs.takeIf { it > 0L },
        activeSosTrackingIntervalMin = if (activeSosTrackingEndEpochMs > 0L) {
            activeSosTrackingIntervalMin
        } else {
            null
        },
        activeAntiTheftTrackingEndEpochMs = activeAntiTheftTrackingEndEpochMs.takeIf { it > 0L },
        activeAntiTheftSender = activeAntiTheftSender.takeIf { it.isNotBlank() },
        activeAntiTheftSubId = activeAntiTheftSubId.takeIf { it >= 0 },
    )

