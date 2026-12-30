package com.camnam.app.play.navigation

import com.camnam.app.R
import com.camnam.app.ui.navigation.CamNamRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class PlayFlavorNavContributorTest {

    @Test
    fun playContributorPromotesTimerTabAndOmitsAllDirectRoutes() {
        val contributor = PlayFlavorNavContributor()
        assertEquals(CamNamRoute.SafetyTimer, contributor.thirdTabRoute)
        assertEquals(R.string.nav_tab_timer, contributor.thirdTabLabelResId)
        assertFalse(contributor.thirdTabIsSos)
        assertNull(contributor.batteryAlertsRoute)
        assertNull(contributor.sosCountdownRoute)
        assertNull(contributor.sosActiveRoute)
    }
}
