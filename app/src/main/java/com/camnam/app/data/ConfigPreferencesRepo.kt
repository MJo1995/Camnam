package com.camnam.app.data

import androidx.datastore.core.DataStore
import com.camnam.app.crypto.EncryptedDataStoreFactory
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable

@Serializable
data class EmergencyContact(
    val name: String,
    val phone: String,
)

/**
 * Schema for `camnam_config_prefs.pb` (Tink AEAD encrypted) per `ARCHITECTURE.md §5.2`.
 */
@Serializable
data class ConfigPreferences(
    val onboardingCompleted: Boolean = false,
    val emergencyContact1Name: String = "",
    val emergencyContact1Phone: String = "",
    val emergencyContact2Name: String = "",
    val emergencyContact2Phone: String = "",
    val emergencyContact3Name: String = "",
    val emergencyContact3Phone: String = "",
    val sosCountdownSec: Int = 5,
    val sosBypassCountdown: Boolean = false,
    val sosAutoCallEnabled: Boolean = false,
    val sosSpeakerphoneEnabled: Boolean = true,
    val sosTrackingIntervalMin: Int = 5,
    val recLens: String = "BACK",
    val recResolution: String = "1080P",
    val recAudioEnabled: Boolean = true,
    val recChunkMinutes: Int = 3,
    val power4xAction: String = "STEALTH_RECORD",
    val intruderAlertEnabled: Boolean = false,
    val simChangeAlertEnabled: Boolean = false,
    val lowBatteryAlertEnabled: Boolean = false,
    val lowBatteryThresholdPct: Int = 10,
    val safeChargingReassuranceEnabled: Boolean = false,
    /** Legacy schema-compatibility field; outbound SMS language automatically follows active app locale (`DEC-03`, `ISS-08`). */
    val smsArabicTemplateEnabled: Boolean = false,
    val preferredSmsSubscriptionId: Int = -1,
    val safeSimulationModeEnabled: Boolean = false,
    val neutralNotificationTitle: String = "",
    val neutralNotificationIconId: Int = 0,
    val powerConflictGuideConfirmed: Boolean = false,
    val oemStepsConfirmedMask: Long = 0L,
    val selectedOemFamilyOverride: String? = null,
) {
    /**
     * Returns up to `2` configured emergency contacts (`DEC-02`, `ISS-15`).
     * Legacy slot 3 fields remain schema-compatible for seamless encrypted DataStore reads
     * without ever saturating the 6-segment/60s SMS burst window.
     */
    fun emergencyContacts(): List<EmergencyContact> = buildList(MAX_EMERGENCY_CONTACTS) {
        if (emergencyContact1Phone.isNotBlank()) {
            add(EmergencyContact(emergencyContact1Name, emergencyContact1Phone))
        }
        if (emergencyContact2Phone.isNotBlank()) {
            add(EmergencyContact(emergencyContact2Name, emergencyContact2Phone))
        }
    }

    companion object {
        const val MAX_EMERGENCY_CONTACTS = 2
    }
}

@Singleton
class ConfigPreferencesRepo internal constructor(
    private val dataStore: DataStore<ConfigPreferences>,
) {
    @Inject
    constructor(factory: EncryptedDataStoreFactory) : this(
        dataStore = factory.create(
            fileName = FILE_NAME,
            kSerializer = ConfigPreferences.serializer(),
            defaultValue = ConfigPreferences(),
        ),
    )

    val data: Flow<ConfigPreferences> = dataStore.data

    suspend fun current(): ConfigPreferences = dataStore.data.first()

    suspend fun update(
        transform: (ConfigPreferences) -> ConfigPreferences,
    ): ConfigPreferences = dataStore.updateData(transform)

    suspend fun setSafeSimulationMode(enabled: Boolean): ConfigPreferences = update { prefs ->
        prefs.copy(safeSimulationModeEnabled = enabled)
    }

    suspend fun setPreferredSmsSubscriptionId(subscriptionId: Int): ConfigPreferences = update { prefs ->
        prefs.copy(preferredSmsSubscriptionId = subscriptionId)
    }

    companion object {
        const val FILE_NAME = "camnam_config_prefs.pb"
    }
}
