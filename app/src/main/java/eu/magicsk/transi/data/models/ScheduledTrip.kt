package eu.magicsk.transi.data.models

import eu.magicsk.transi.R
import eu.magicsk.transi.util.clock
import java.time.Duration
import java.time.Instant

/** A journey the traveller wants to follow once it is close (iOS ScheduledTrip). */
data class ScheduledTrip(
    val id: String,
    val journey: Journey,
    /** When its alarm starts following it; null when it only starts from its reminder. */
    val startsAt: Instant?,
    /** When its reminder is due; null without one, also once it was posted. */
    val remindsAt: Instant?,
)

fun encodeScheduledTrips(trips: List<ScheduledTrip>): String = plannerGson.toJson(trips.toTypedArray())

/** The stored trips, or none when [json] is missing or unreadable. */
fun decodeScheduledTrips(json: String?): List<ScheduledTrip> = try {
    plannerGson.fromJson(json, Array<ScheduledTrip>::class.java)?.filter { it.journey.rideCount > 0 }.orEmpty()
} catch (_: RuntimeException) {
    emptyList()
}

/**
 * The minutes before departure a trip reminds (iOS `scheduledTripReminderMinutes`). Without its start [armed], the
 * reminder is the only way it starts. With it, only a reminder before the start: the started trip alerts by itself and is
 * followed live from then on, so a reminder at or after the start would only repeat it. iOS keeps a later one, because
 * its Live Activity only shows up at the start and doesn't follow the trip until the app opens.
 */
fun scheduledTripReminderMinutes(reminder: Int, start: Int, armed: Boolean): Int? =
    if (armed) reminder.takeIf { it > start } else if (reminder > 0) reminder else start

/** What the trip's reminder and its alarm's start say at [now]: the first ride, and the time left until the journey leaves. */
fun Journey.reminderText(now: Instant): TripAlert? {
    val ride = parts.firstOrNull { !it.isWalk } ?: return null
    val left = Duration.between(now, parts.first().startDeparture).toMillis()
    return TripAlert(
        "scheduled",
        if (left > 0) TripText.Res(R.string.scheduled_trip_leave_in, listOf((left + 59_999) / 60_000)) else TripText.Res(R.string.scheduled_trip_leave_now),
        TripText.Res(
            R.string.scheduled_trip_reminder_body,
            listOf(ride.routeShortName.orEmpty(), ride.startStopName.orEmpty(), clock(ride.startDeparture)),
        ),
    )
}
