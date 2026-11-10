package eu.magicsk.transi.data.models

import eu.magicsk.transi.adapters.TripAction
import eu.magicsk.transi.adapters.TripDetailRow
import eu.magicsk.transi.adapters.tripDetailRows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ScheduledTripTest {
    private val now = Instant.parse("2026-11-09T12:00:00Z")

    private fun part(startSeconds: Long, endSeconds: Long, routeType: Int = 3, line: String? = "72") = Part(
        "From", "To", "A", null, now.plusSeconds(startSeconds), now.plusSeconds(endSeconds), routeType, "Head", line, tripId = 7,
    )

    private fun journey(vararg parts: Part) = Journey("r-1", parts.toList(), listOf("100"))

    @Test
    fun aJourneyCanStartFromHalfAnHourBefore() {
        assertTrue("exactly 30:00 before", journey(part(1800, 2400)).canStart(now))
        assertFalse("30:01 before", journey(part(1801, 2400)).canStart(now))
        assertTrue("past the timetabled arrival", journey(part(-600, -60)).canStart(now))
        assertTrue("a first walk counts", journey(part(1800, 2100, ROUTE_TYPE_WALK, null), part(3000, 3600)).canStart(now))
        assertFalse("a first walk counts", journey(part(1801, 2100, ROUTE_TYPE_WALK, null), part(3000, 3600)).canStart(now))
        assertFalse("no parts", journey().canStart(now))
    }

    @Test
    fun reminderMinutesComeBeforeAnArmedStart() {
        assertEquals(20, scheduledTripReminderMinutes(20, 15, armed = true))
        assertNull("the start alerts by itself", scheduledTripReminderMinutes(15, 15, armed = true))
        assertNull("after the start, which follows the trip live", scheduledTripReminderMinutes(10, 15, armed = true))
        assertNull("off", scheduledTripReminderMinutes(0, 15, armed = true))
        assertEquals(10, scheduledTripReminderMinutes(10, 15, armed = false))
        assertEquals(20, scheduledTripReminderMinutes(20, 15, armed = false))
        assertEquals(15, scheduledTripReminderMinutes(15, 15, armed = false))
        assertEquals("the only way it starts", 15, scheduledTripReminderMinutes(0, 15, armed = false))
    }

    @Test
    fun aScheduledTripSurvivesItsJson() {
        val trip = ScheduledTrip("id", journey(part(3600, 4200)), now.plusSeconds(2700), null)
        val decoded = decodeScheduledTrips(encodeScheduledTrips(listOf(trip)))
        assertEquals(listOf(trip), decoded)
        assertEquals(trip.journey.sameRidesKey, decoded.single().journey.sameRidesKey)
        assertEquals(emptyList<ScheduledTrip>(), decodeScheduledTrips(null))
        assertEquals(emptyList<ScheduledTrip>(), decodeScheduledTrips("{broken"))
    }

    @Test
    fun theOneButtonGoesEndStartScheduleOrCancel() {
        fun action(state: TripDetailState) =
            (tripDetailRows(state, TicketCoverage.Unknown, notificationsOn = true).first() as TripDetailRow.Summary).trip.action
        val soon = journey(part(1800, 2400))
        val later = journey(part(1801, 2400))
        val scheduled = ScheduledTrip("id", later, null, null)
        assertEquals(TripAction.START, action(TripDetailState(soon, now = now)))
        assertEquals(TripAction.START, action(TripDetailState(soon, now = now, scheduled = scheduled)))
        assertEquals(TripAction.SCHEDULE, action(TripDetailState(later, now = now)))
        assertEquals(TripAction.CANCEL_SCHEDULE, action(TripDetailState(later, now = now, scheduled = scheduled)))
        assertNull("over", action(TripDetailState(journey(part(-600, 0)), now = now)))
        val late = journey(part(-600, -60))
        assertEquals("running late past its timetable", TripAction.START, action(TripDetailState(late, tripDelays = mapOf(0 to 120), now = now)))
        assertEquals(TripAction.START, action(TripDetailState(late, tripDelays = mapOf(0 to 120), now = now, scheduled = scheduled)))
        assertNull("no ride", action(TripDetailState(journey(part(1801, 2400, ROUTE_TYPE_WALK, null)), now = now)))
    }
}
