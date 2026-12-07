package eu.magicsk.transi

import org.junit.Assert.assertEquals
import org.junit.Test

class OfflineOnboardingTest {
    @Test
    fun showsOnlyWhileBothOfflineSettingsAreOff() {
        assertEquals(true, OfflineOnboardingSheet.shouldShow(done = false, offlineTimetables = false, offlineTripPlanner = false))
        assertEquals(false, OfflineOnboardingSheet.shouldShow(done = false, offlineTimetables = true, offlineTripPlanner = false))
        assertEquals(false, OfflineOnboardingSheet.shouldShow(done = false, offlineTimetables = false, offlineTripPlanner = true))
    }

    @Test
    fun neverShowsOnceDone() {
        assertEquals(null, OfflineOnboardingSheet.shouldShow(done = true, offlineTimetables = false, offlineTripPlanner = false))
        assertEquals(null, OfflineOnboardingSheet.shouldShow(done = true, offlineTimetables = true, offlineTripPlanner = true))
    }
}
