package com.camnam.app.ui.readiness

import android.content.Intent
import androidx.datastore.core.DataStoreFactory
import com.camnam.app.compat.OemCheckId
import com.camnam.app.compat.OemFamily
import com.camnam.app.crypto.EncryptedJsonSerializer
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.gateway.DeviceAdminGateway
import com.camnam.app.gateway.DeviceAdminResult
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.ui.navigation.AndroidReadinessSummaryProvider
import com.camnam.app.ui.navigation.ReadinessBadgeLevel
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ReadinessViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    companion object {
        private lateinit var aead: Aead

        @JvmStatic
        @BeforeClass
        fun initTink() {
            AeadConfig.register()
            val handle = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
            aead = handle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun fakeCapabilities(isDirect: Boolean): FlavorCapabilities = object : FlavorCapabilities {
        override val isDirectFlavor = isDirect
        override val supportsSms = isDirect
        override val supportsCall = isDirect
        override val supportsLocation = isDirect
        override val supportsDeviceAdmin = isDirect
        override val supportsSimMonitor = isDirect
        override val supportsTrampoline = isDirect
        override val supportsPowerTrigger = isDirect
        override val supportsBatteryAlerts = isDirect
        override val supportsShizuku = isDirect
        override val runsPersistentWatchdog = isDirect
    }

    private val fakeDeviceAdminGateway = object : DeviceAdminGateway {
        override fun isAdminActive(): Boolean = false
        override suspend fun lockDeviceNow(): DeviceAdminResult = DeviceAdminResult.NotActive
        override suspend fun launchRecoveryOverlay(message: String, callbackNumber: String?): DeviceAdminResult =
            DeviceAdminResult.NotActive
        override suspend fun captureIntruderPhoto(sessionId: String): DeviceAdminResult =
            DeviceAdminResult.NotActive
        override fun createActivateAdminIntent(explanation: String): Intent? = null
    }

    @Test
    fun `direct ViewModel refreshes environment, switches OEMs, and persists checkboxes in encrypted DataStore`() =
        runTest(testDispatcher) {
            val configRepo = ConfigPreferencesRepo(
                DataStoreFactory.create(
                    serializer = EncryptedJsonSerializer(
                        aeadProvider = { aead },
                        associatedData = "TEST_READINESS_DIRECT".encodeToByteArray(),
                        kSerializer = ConfigPreferences.serializer(),
                        defaultValue = ConfigPreferences(),
                    ),
                    scope = backgroundScope,
                    produceFile = { File(tempFolder.root, "readiness_direct.pb") },
                ),
            )
            var currentSnapshot = ReadinessEnvironmentSnapshot(
                sdkInt = 35,
                androidVersionRelease = "15",
                manufacturer = "Samsung",
                detectedOemFamily = OemFamily.SAMSUNG,
                hasCameraPermission = false,
                hasRecordAudioPermission = true,
                hasPostNotificationsPermission = true,
                hasFineLocationPermission = true,
                hasBackgroundLocationPermission = true,
                hasSendSmsPermission = true,
                hasReceiveSmsPermission = true,
                hasCallPhonePermission = true,
                hasReadPhoneStatePermission = true,
                isDeviceSecure = true,
                canScheduleExactAlarms = true,
                hasDndPolicyAccess = true,
                isDeviceAdminActive = true,
                canDrawOverlays = true,
                canUseFullScreenIntent = true,
            )
            val envProvider = ReadinessEnvironmentProvider { currentSnapshot }
            val vm = ReadinessViewModel(
                configPreferencesRepo = configRepo,
                capabilities = fakeCapabilities(isDirect = true),
                environmentProvider = envProvider,
                deviceAdminGateway = fakeDeviceAdminGateway,
                testMarker = true,
            )

            advanceUntilIdle()
            assertEquals(ReadinessBadgeLevel.ERROR, vm.uiState.value.badgeLevel)
            assertEquals(OemFamily.SAMSUNG, vm.uiState.value.selectedOemFamily)

            // Grant camera and refresh -> blocker clears to WARNING (unconfirmed power + OEM steps)
            currentSnapshot = currentSnapshot.copy(hasCameraPermission = true)
            vm.refresh()
            advanceUntilIdle()
            assertEquals(ReadinessBadgeLevel.WARNING, vm.uiState.value.badgeLevel)
            assertEquals(0, vm.uiState.value.blockerCount)

            // Persist 4x power guide and all Samsung OEM steps -> READY
            vm.setPowerConflictGuideConfirmed(true)
            for (step in vm.uiState.value.oemItems) {
                vm.setOemStepConfirmed(step.item.id, true)
            }
            val readyState = vm.uiState.first {
                it.powerConflictGuideConfirmed && it.oemItems.all { s -> s.confirmed }
            }
            assertTrue(readyState.powerConflictGuideConfirmed)
            assertEquals(ReadinessBadgeLevel.READY, readyState.badgeLevel)
            assertEquals(vm.uiState.value.totalCount, vm.uiState.value.readyCount)

            // Switch OEM chip to Xiaomi -> unconfirmed Xiaomi steps drop back to WARNING
            vm.selectOemFamily(OemFamily.XIAOMI)
            advanceUntilIdle()
            assertEquals(OemFamily.XIAOMI, vm.uiState.value.selectedOemFamily)
            assertEquals(5, vm.uiState.value.oemItems.size)
            assertEquals(ReadinessBadgeLevel.WARNING, vm.uiState.value.badgeLevel)
        }

    @Test
    fun `play ViewModel omits direct controls, ignores power guide mutation, and syncs with AndroidReadinessSummaryProvider`() =
        runTest(testDispatcher) {
            val configRepo = ConfigPreferencesRepo(
                DataStoreFactory.create(
                    serializer = EncryptedJsonSerializer(
                        aeadProvider = { aead },
                        associatedData = "TEST_READINESS_PLAY".encodeToByteArray(),
                        kSerializer = ConfigPreferences.serializer(),
                        defaultValue = ConfigPreferences(),
                    ),
                    scope = backgroundScope,
                    produceFile = { File(tempFolder.root, "readiness_play.pb") },
                ),
            )
            val snapshot = ReadinessEnvironmentSnapshot(
                sdkInt = 34,
                androidVersionRelease = "14",
                manufacturer = "Google",
                detectedOemFamily = OemFamily.GOOGLE_AOSP,
                hasCameraPermission = true,
                hasRecordAudioPermission = true,
                hasPostNotificationsPermission = true,
                isDeviceSecure = true,
                canScheduleExactAlarms = true,
                hasDndPolicyAccess = true,
            )
            val playCaps = fakeCapabilities(isDirect = false)
            val envProvider = ReadinessEnvironmentProvider { snapshot }
            val vm = ReadinessViewModel(
                configPreferencesRepo = configRepo,
                capabilities = playCaps,
                environmentProvider = envProvider,
                deviceAdminGateway = fakeDeviceAdminGateway,
                testMarker = true,
            )

            advanceUntilIdle()
            assertFalse(vm.uiState.value.showPowerConflictGuide)
            assertFalse(vm.uiState.value.showRestrictedSettingsGuide)
            assertNull(vm.createActivateAdminIntent("test"))

            // Attempting to toggle direct-only power conflict guide or direct-only OEM steps in play is a no-op
            vm.setPowerConflictGuideConfirmed(true)
            vm.setOemStepConfirmed(OemCheckId.XIAOMI_BACKGROUND_POPUPS, true)
            vm.setOemStepConfirmed(OemCheckId.SAMSUNG_DISABLE_SIDE_BUTTON_DOUBLE_PRESS, true)
            advanceUntilIdle()
            assertFalse(configRepo.current().powerConflictGuideConfirmed)
            assertEquals(0L, configRepo.current().oemStepsConfirmedMask)

            // Confirming the 2 Play-safe Pixel OEM steps makes both S10 and AndroidReadinessSummaryProvider READY
            val summaryProvider = AndroidReadinessSummaryProvider(envProvider, playCaps)
            assertEquals(ReadinessBadgeLevel.WARNING, summaryProvider.evaluateReadiness(configRepo.current()))

            vm.setOemStepConfirmed(OemCheckId.GOOGLE_BATTERY_UNRESTRICTED, true)
            vm.setOemStepConfirmed(OemCheckId.GOOGLE_DISABLE_PAUSE_UNUSED, true)
            val readyPlayState = vm.uiState.first { it.oemItems.all { s -> s.confirmed } }

            assertEquals(ReadinessBadgeLevel.READY, readyPlayState.badgeLevel)
            assertEquals(ReadinessBadgeLevel.READY, summaryProvider.evaluateReadiness(configRepo.current()))
        }

    @Test
    fun `sub-brand OEM override persists across ViewModel recreation and syncs Top Bar summary`() =
        runTest(testDispatcher) {
            val configRepo = ConfigPreferencesRepo(
                DataStoreFactory.create(
                    serializer = EncryptedJsonSerializer(
                        aeadProvider = { aead },
                        associatedData = "TEST_READINESS_SUBBRAND".encodeToByteArray(),
                        kSerializer = ConfigPreferences.serializer(),
                        defaultValue = ConfigPreferences(),
                    ),
                    scope = backgroundScope,
                    produceFile = { File(tempFolder.root, "readiness_subbrand.pb") },
                ),
            )
            val snapshot = ReadinessEnvironmentSnapshot(
                sdkInt = 35,
                androidVersionRelease = "15",
                manufacturer = "Honor",
                detectedOemFamily = OemFamily.GOOGLE_AOSP,
                hasCameraPermission = true,
                hasRecordAudioPermission = true,
                hasPostNotificationsPermission = true,
                isDeviceSecure = true,
                canScheduleExactAlarms = true,
                hasDndPolicyAccess = true,
            )
            val playCaps = fakeCapabilities(isDirect = false)
            val envProvider = ReadinessEnvironmentProvider { snapshot }
            val summaryProvider = AndroidReadinessSummaryProvider(envProvider, playCaps)

            val vm1 = ReadinessViewModel(
                configPreferencesRepo = configRepo,
                capabilities = playCaps,
                environmentProvider = envProvider,
                deviceAdminGateway = fakeDeviceAdminGateway,
                testMarker = true,
            )
            val store1 = androidx.lifecycle.ViewModelStore().apply { put("vm1", vm1) }
            try {
                vm1.uiState.first { it.selectedOemFamily == OemFamily.GOOGLE_AOSP }
                assertEquals(OemFamily.GOOGLE_AOSP, vm1.uiState.value.selectedOemFamily)

                vm1.selectOemFamily(OemFamily.XIAOMI)
                val persistedOverride = configRepo.data.first {
                    it.selectedOemFamilyOverride == "XIAOMI"
                }
                assertEquals("XIAOMI", persistedOverride.selectedOemFamilyOverride)
                val xiaomiState = vm1.uiState.first { it.selectedOemFamily == OemFamily.XIAOMI }
                assertEquals(OemFamily.XIAOMI, xiaomiState.selectedOemFamily)
                assertEquals(ReadinessBadgeLevel.WARNING, summaryProvider.evaluateReadiness(persistedOverride))

                for (step in xiaomiState.oemItems) {
                    vm1.setOemStepConfirmed(step.item.id, true)
                }
                val readyState1 = vm1.uiState.first {
                    it.selectedOemFamily == OemFamily.XIAOMI && it.oemItems.all { s -> s.confirmed }
                }
                assertEquals(ReadinessBadgeLevel.READY, readyState1.badgeLevel)
                assertEquals(ReadinessBadgeLevel.READY, summaryProvider.evaluateReadiness(configRepo.current()))
            } finally {
                store1.clear()
            }

            // Recreate ViewModel (simulates closing and re-opening S10)
            val vm2 = ReadinessViewModel(
                configPreferencesRepo = configRepo,
                capabilities = playCaps,
                environmentProvider = envProvider,
                deviceAdminGateway = fakeDeviceAdminGateway,
                testMarker = true,
            )
            val store2 = androidx.lifecycle.ViewModelStore().apply { put("vm2", vm2) }
            try {
                val restored = vm2.uiState.first { it.selectedOemFamily == OemFamily.XIAOMI }
                assertEquals(OemFamily.XIAOMI, restored.selectedOemFamily)
                assertEquals(ReadinessBadgeLevel.READY, restored.badgeLevel)
                assertEquals(ReadinessBadgeLevel.READY, summaryProvider.evaluateReadiness(configRepo.current()))

                // Selecting back the detected family clears the override cleanly
                vm2.selectOemFamily(OemFamily.GOOGLE_AOSP)
                val cleared = configRepo.data.first { it.selectedOemFamilyOverride == null }
                assertNull(cleared.selectedOemFamilyOverride)
            } finally {
                store2.clear()
            }
        }
}
