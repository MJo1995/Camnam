package com.camnam.app.compat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompatLayerAndOemRegistryTest {

    @Test
    fun `apiTier classifies Android 10 to 16 accurately`() {
        assertEquals(ApiTier.API_29_30, CompatLayer.apiTier(29))
        assertEquals(ApiTier.API_29_30, CompatLayer.apiTier(30))
        assertEquals(ApiTier.API_31_33, CompatLayer.apiTier(31))
        assertEquals(ApiTier.API_31_33, CompatLayer.apiTier(33))
        assertEquals(ApiTier.API_34_36, CompatLayer.apiTier(34))
        assertEquals(ApiTier.API_34_36, CompatLayer.apiTier(35))
        assertEquals(ApiTier.API_34_36, CompatLayer.apiTier(36))
    }

    @Test
    fun `versioned capability flags align with API 29-36 matrix`() {
        assertFalse(CompatLayer.supportsGetCurrentLocation(29))
        assertTrue(CompatLayer.supportsGetCurrentLocation(30))
        assertFalse(CompatLayer.requiresTwoStepBackgroundLocation(29))
        assertTrue(CompatLayer.requiresTwoStepBackgroundLocation(30))
        assertTrue(CompatLayer.requiresTwoStepBackgroundLocation(36))

        assertFalse(CompatLayer.supportsFusedLocationProvider(30))
        assertTrue(CompatLayer.supportsFusedLocationProvider(31))

        assertFalse(CompatLayer.requiresPostNotificationsPermission(32))
        assertTrue(CompatLayer.requiresPostNotificationsPermission(33))
        assertTrue(CompatLayer.requiresRestrictedSettingsGuide(33))

        assertFalse(CompatLayer.requiresFullScreenIntentGrant(33))
        assertTrue(CompatLayer.requiresFullScreenIntentGrant(34))
        assertTrue(CompatLayer.requiresForegroundServiceTypes(34))
        assertTrue(CompatLayer.requiresTilePendingIntent(34))

        assertFalse(CompatLayer.locksSmsBehindRestrictedSettings(34))
        assertTrue(CompatLayer.locksSmsBehindRestrictedSettings(35))
        assertTrue(CompatLayer.supportsBalCreatorOptIn(35))

        assertFalse(CompatLayer.supportsBalAllowIfVisible(35))
        assertTrue(CompatLayer.supportsBalAllowIfVisible(36))
    }

    @Test
    fun `LocationCompat selects FUSED+GPS on API 31+ and GPS+NETWORK on API 29-30`() {
        assertEquals(
            listOf(LocationCompat.PROVIDER_GPS, LocationCompat.PROVIDER_NETWORK),
            LocationCompat.preferredRaceProviders(29),
        )
        assertEquals(
            listOf(LocationCompat.PROVIDER_GPS, LocationCompat.PROVIDER_NETWORK),
            LocationCompat.preferredRaceProviders(30),
        )
        assertEquals(
            listOf(LocationCompat.PROVIDER_FUSED, LocationCompat.PROVIDER_GPS),
            LocationCompat.preferredRaceProviders(31),
        )
        assertEquals(
            listOf(LocationCompat.PROVIDER_FUSED, LocationCompat.PROVIDER_GPS),
            LocationCompat.preferredRaceProviders(36),
        )
    }

    @Test
    fun `ServiceCompatExt resolves typed FGS bitmasks per API tier`() {
        assertEquals(ServiceCompatExt.TYPE_NONE, ServiceCompatExt.resolveServiceTypeMask(CamNamFgsType.SPECIAL_USE, 33))
        assertEquals(ServiceCompatExt.TYPE_SPECIAL_USE, ServiceCompatExt.resolveServiceTypeMask(CamNamFgsType.SPECIAL_USE, 34))

        assertEquals(ServiceCompatExt.TYPE_NONE, ServiceCompatExt.resolveServiceTypeMask(CamNamFgsType.CAMERA, 29))
        assertEquals(ServiceCompatExt.TYPE_CAMERA, ServiceCompatExt.resolveServiceTypeMask(CamNamFgsType.CAMERA, 30))
        assertEquals(
            ServiceCompatExt.TYPE_CAMERA or ServiceCompatExt.TYPE_MICROPHONE,
            ServiceCompatExt.resolveServiceTypeMask(CamNamFgsType.CAMERA_AND_MICROPHONE, 34),
        )

        assertEquals(ServiceCompatExt.TYPE_LOCATION, ServiceCompatExt.resolveServiceTypeMask(CamNamFgsType.LOCATION, 29))
        assertEquals(ServiceCompatExt.TYPE_MEDIA_PLAYBACK, ServiceCompatExt.resolveServiceTypeMask(CamNamFgsType.MEDIA_PLAYBACK, 29))
    }

    @Test
    fun `SimCompat detects SIM inventory changes without getIccId and ignores empty transient radio state`() {
        val sim1 = SimFingerprint(subscriptionId = 1, carrierId = 1839, simSlotIndex = 0, mccString = "602", mncString = "02")
        val sim2 = SimFingerprint(subscriptionId = 2, carrierId = 1900, simSlotIndex = 1, mccString = "602", mncString = "01")
        val swappedSim1 = sim1.copy(subscriptionId = 5, carrierId = 2001)

        assertFalse(SimCompat.hasSimInventoryChanged(emptyList(), listOf(sim1)))
        assertFalse(SimCompat.hasSimInventoryChanged(listOf(sim1, sim2), listOf(sim2, sim1)))
        assertTrue(SimCompat.hasSimInventoryChanged(listOf(sim1), listOf(swappedSim1)))
        // Airplane mode / transient radio reset (empty active SIM list) must not fire false SIM change alert
        assertFalse(SimCompat.hasSimInventoryChanged(listOf(sim1), emptyList()))

        // SimFingerprint round-trips cleanly via kotlinx.serialization
        val encoded = kotlinx.serialization.json.Json.encodeToString(SimFingerprint.serializer(), sim1)
        val decoded = kotlinx.serialization.json.Json.decodeFromString(SimFingerprint.serializer(), encoded)
        assertEquals(sim1, decoded)
    }

    @Test
    fun `OemReadinessRegistry resolves all OEM profiles and filters direct-only items for Play`() {
        assertEquals(OemFamily.SAMSUNG, OemReadinessRegistry.resolveFamily("Samsung"))
        assertEquals(OemFamily.XIAOMI, OemReadinessRegistry.resolveFamily("Redmi"))
        assertEquals(OemFamily.XIAOMI, OemReadinessRegistry.resolveFamily("POCO"))
        assertEquals(OemFamily.ONEPLUS_OPPO, OemReadinessRegistry.resolveFamily("OnePlus"))
        assertEquals(OemFamily.ONEPLUS_OPPO, OemReadinessRegistry.resolveFamily("OPPO"))
        assertEquals(OemFamily.REALME, OemReadinessRegistry.resolveFamily("realme"))
        assertEquals(OemFamily.MOTOROLA, OemReadinessRegistry.resolveFamily("motorola"))
        assertEquals(OemFamily.GOOGLE_AOSP, OemReadinessRegistry.resolveFamily("Google"))
        assertEquals(OemFamily.GOOGLE_AOSP, OemReadinessRegistry.resolveFamily("Nothing"))

        val xiaomi = OemReadinessRegistry.resolveProfile("Xiaomi")
        assertEquals(5, xiaomi.items.size)
        val playXiaomi = xiaomi.itemsForFlavor(supportsPowerTrigger = false, supportsTrampoline = false)
        assertEquals(3, playXiaomi.size)
        assertTrue(playXiaomi.none { it.directPowerTriggerOnly || it.directOverlayOnly })

        for (family in OemFamily.entries) {
            val profile = OemReadinessRegistry.profileForFamily(family)
            assertEquals(family, profile.family)
            assertTrue(profile.items.isNotEmpty())
        }
    }

    @Test
    fun `LocaleCompat normalizes EN and AR tags and gates LocaleManager at API 33`() {
        assertEquals("en", LocaleCompat.normalizeLanguageTag(null))
        assertEquals("en", LocaleCompat.normalizeLanguageTag(""))
        assertEquals("en", LocaleCompat.normalizeLanguageTag("en-US"))
        assertEquals("en", LocaleCompat.normalizeLanguageTag("fr-FR"))
        assertEquals("ar", LocaleCompat.normalizeLanguageTag("ar"))
        assertEquals("ar", LocaleCompat.normalizeLanguageTag("AR-EG"))
        assertEquals("ar", LocaleCompat.normalizeLanguageTag(" ar_SA "))

        assertFalse(LocaleCompat.usesPlatformLocaleManager(29))
        assertFalse(LocaleCompat.usesPlatformLocaleManager(32))
        assertTrue(LocaleCompat.usesPlatformLocaleManager(33))
        assertTrue(LocaleCompat.usesPlatformLocaleManager(36))
    }

    @Test
    fun `BalCompat creator options plan never sets sender mode across API 29-36`() {
        for (sdkInt in listOf(29, 33)) {
            for (mode in BalStartMode.entries) {
                assertEquals(
                    BalOptionsPlan(creatorMode = null, senderMode = null),
                    BalCompat.resolveBalOptionsPlan(BalOptionsRole.CREATOR, mode, sdkInt),
                )
            }
        }

        for (sdkInt in listOf(34, 35)) {
            assertEquals(
                BalOptionsPlan(creatorMode = BalCompat.MODE_ALLOWED, senderMode = null),
                BalCompat.resolveBalOptionsPlan(BalOptionsRole.CREATOR, BalStartMode.ALLOWED, sdkInt),
            )
            assertEquals(
                BalOptionsPlan(creatorMode = BalCompat.MODE_ALLOWED, senderMode = null),
                BalCompat.resolveBalOptionsPlan(BalOptionsRole.CREATOR, BalStartMode.ALLOW_IF_VISIBLE, sdkInt),
            )
            assertEquals(
                BalOptionsPlan(creatorMode = BalCompat.MODE_DENIED, senderMode = null),
                BalCompat.resolveBalOptionsPlan(BalOptionsRole.CREATOR, BalStartMode.DENIED, sdkInt),
            )
        }

        assertEquals(
            BalOptionsPlan(creatorMode = BalCompat.MODE_ALLOW_ALWAYS, senderMode = null),
            BalCompat.resolveBalOptionsPlan(BalOptionsRole.CREATOR, BalStartMode.ALLOWED, 36),
        )
        assertEquals(
            BalOptionsPlan(creatorMode = BalCompat.MODE_ALLOW_IF_VISIBLE, senderMode = null),
            BalCompat.resolveBalOptionsPlan(BalOptionsRole.CREATOR, BalStartMode.ALLOW_IF_VISIBLE, 36),
        )
        assertEquals(
            BalOptionsPlan(creatorMode = BalCompat.MODE_DENIED, senderMode = null),
            BalCompat.resolveBalOptionsPlan(BalOptionsRole.CREATOR, BalStartMode.DENIED, 36),
        )
    }

    @Test
    fun `BalCompat sender options plan never sets creator mode across API 29-36`() {
        for (sdkInt in listOf(29, 33)) {
            for (mode in BalStartMode.entries) {
                assertEquals(
                    BalOptionsPlan(creatorMode = null, senderMode = null),
                    BalCompat.resolveBalOptionsPlan(BalOptionsRole.SENDER, mode, sdkInt),
                )
            }
        }

        for (sdkInt in listOf(34, 35)) {
            assertEquals(
                BalOptionsPlan(creatorMode = null, senderMode = BalCompat.MODE_ALLOWED),
                BalCompat.resolveBalOptionsPlan(BalOptionsRole.SENDER, BalStartMode.ALLOWED, sdkInt),
            )
            assertEquals(
                BalOptionsPlan(creatorMode = null, senderMode = BalCompat.MODE_ALLOWED),
                BalCompat.resolveBalOptionsPlan(BalOptionsRole.SENDER, BalStartMode.ALLOW_IF_VISIBLE, sdkInt),
            )
            assertEquals(
                BalOptionsPlan(creatorMode = null, senderMode = BalCompat.MODE_DENIED),
                BalCompat.resolveBalOptionsPlan(BalOptionsRole.SENDER, BalStartMode.DENIED, sdkInt),
            )
        }

        assertEquals(
            BalOptionsPlan(creatorMode = null, senderMode = BalCompat.MODE_ALLOW_ALWAYS),
            BalCompat.resolveBalOptionsPlan(BalOptionsRole.SENDER, BalStartMode.ALLOWED, 36),
        )
        assertEquals(
            BalOptionsPlan(creatorMode = null, senderMode = BalCompat.MODE_ALLOW_IF_VISIBLE),
            BalCompat.resolveBalOptionsPlan(BalOptionsRole.SENDER, BalStartMode.ALLOW_IF_VISIBLE, 36),
        )
        assertEquals(
            BalOptionsPlan(creatorMode = null, senderMode = BalCompat.MODE_DENIED),
            BalCompat.resolveBalOptionsPlan(BalOptionsRole.SENDER, BalStartMode.DENIED, 36),
        )
    }

    @Test
    fun `SimCompat ranks Dual-SIM Ask-every-time and enforces strict explicit reply affinity`() {
        val activeSubIds = listOf(10, 20)
        // Strict reply affinity: only the incoming subscriptionId is returned (never leaks to other SIM)
        assertEquals(
            listOf(20),
            SimCompat.rankOutboundSubscriptionIds(
                explicitReplySubId = 20,
                preferredConfigSubId = 10,
                defaultSmsSubId = 10,
                activeNonOpportunisticSubIds = activeSubIds,
            ),
        )
        // Dual-SIM "Ask every time" (defaultSmsSubId == -1): resolves concrete active SIMs in slot order [10, 20]
        assertEquals(
            listOf(10, 20),
            SimCompat.rankOutboundSubscriptionIds(
                explicitReplySubId = null,
                preferredConfigSubId = null,
                defaultSmsSubId = -1,
                activeNonOpportunisticSubIds = activeSubIds,
            ),
        )
        // Preferred config SIM is ranked first, with remaining active SIM as secondary failover
        assertEquals(
            listOf(20, 10),
            SimCompat.rankOutboundSubscriptionIds(
                explicitReplySubId = null,
                preferredConfigSubId = 20,
                defaultSmsSubId = 10,
                activeNonOpportunisticSubIds = activeSubIds,
            ),
        )
        // Empty SIM list + invalid default -> fallback sentinel (-1)
        assertEquals(
            listOf(-1),
            SimCompat.rankOutboundSubscriptionIds(
                explicitReplySubId = null,
                preferredConfigSubId = null,
                defaultSmsSubId = -1,
                activeNonOpportunisticSubIds = emptyList(),
            ),
        )
    }
}
