package com.camnam.app

import org.junit.Assert.assertEquals
import org.junit.Test

class BuildConfigSanityTest {

    @Test
    fun applicationIdMatchesSpec() {
        assertEquals("com.camnam.app", BuildConfig.APPLICATION_ID)
    }

    @Test
    fun flavorFlagMatchesBuildFlavor() {
        val expectedDirect = BuildConfig.FLAVOR == "direct"
        assertEquals(expectedDirect, BuildConfig.IS_DIRECT_FLAVOR)
    }
}
