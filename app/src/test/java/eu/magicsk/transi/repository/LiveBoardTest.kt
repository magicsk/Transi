package eu.magicsk.transi.repository

import eu.magicsk.transi.data.models.MHDTableData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveBoardTest {
    @Test
    fun aConnectionSilentPastThePingIntervalIsStale() {
        val heard = 1_000_000L
        assertFalse(isSilent(connected = true, lastHeard = heard, now = heard + 40_000))
        assertTrue(isSilent(connected = true, lastHeard = heard, now = heard + 40_001))
        assertFalse("a board that is down is retried, not restarted", isSilent(false, heard, heard + 120_000))
    }

    @Test
    fun withoutAConnectionRowsOverAMinutePastLeave() {
        val now = 10_000_000L
        val rows = listOf(row("left", now - 61_000), row("just left", now - 60_000), row("coming", now + 30_000))
        assertEquals(listOf("just left", "coming"), withoutDeparted(rows, now).map { it.id })
    }

    private fun row(id: String, departureTime: Long) = MHDTableData(
        id = id, tripId = 0, line = "21", platform = 1, stopId = 1, busID = "1:1", headsign = "Hlavná stanica",
        departureTimeCP = departureTime / 1000, departureTime = departureTime, delay = 0, type = "online",
        currentStopId = -1, lastStopId = -1, lastStopName = "none", stuck = false,
    )
}
