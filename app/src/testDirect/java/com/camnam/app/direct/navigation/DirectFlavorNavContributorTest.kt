package com.camnam.app.direct.navigation

import com.camnam.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectFlavorNavContributorTest {

    @Test
    fun directContributorExposesSosTabAndRestrictedRoutes() {
        val contributor = DirectFlavorNavContributor()
        assertEquals(SosDashboardRoute, contributor.thirdTabRoute)
        assertEquals(R.string.nav_tab_sos, contributor.thirdTabLabelResId)
        assertTrue(contributor.thirdTabIsSos)
        assertNotNull(contributor.batteryAlertsRoute)
        assertNotNull(contributor.sosCountdownRoute)
        assertNotNull(contributor.sosActiveRoute)
    }
}
