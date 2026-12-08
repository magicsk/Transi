package eu.magicsk.transi.data.models

import com.google.gson.annotations.SerializedName
import eu.magicsk.transi.data.remote.responses.Stop
import eu.magicsk.transi.data.remote.responses.idsbk.StopGps
import java.time.Duration
import java.time.Instant

const val RECENT_SEARCH_LIMIT = 10
/** Journeys kept per recent search, to keep the backed-up prefs file small. */
const val CACHED_JOURNEY_LIMIT = 30

/** Stored as "arrival"/"departure" in the recents JSON. */
enum class ArrivalDeparture {
    @SerializedName("arrival")
    ARRIVAL,

    @SerializedName("departure")
    DEPARTURE,
}

data class RecentTripSearch(
    val from: Stop,
    val to: Stop,
    val arrivalDeparture: ArrivalDeparture,
    val arrivalDepartureDate: Instant,
    val arrivalDepartureCustomDate: Boolean,
    /** The journeys found, kept for [Prefs.TRIP_SAVE_DURATION][eu.magicsk.transi.util.Prefs.TRIP_SAVE_DURATION]. */
    val trip: List<Journey>? = null,
    val tripSavedAt: Instant? = null,
    /** Where the current location was when [trip] was searched, which its next pages plan from; null for a stop. */
    val fromPoint: StopGps? = null,
    val toPoint: StopGps? = null,
) {
    val id get() = searchId(from, to)

    /** Tells a search from another between the same stops, as the one on screen when the process was killed. */
    // A "now" search stores the instant it ran, so the key survives being reopened with that date as a custom one.
    val cacheID get() = "$id:$arrivalDeparture:$arrivalDepartureDate"
}

fun searchId(from: Stop?, to: Stop?) = "${from?.id}:${to?.id}"

/**
 * This search with the journeys [trip] found, saved at [savedAt]: searched at [date] (a refreshed "Now" search shows the
 * time it ran again, not its old one) from and to [fromPoint] and [toPoint], where those were points.
 */
fun RecentTripSearch.withJourneys(trip: List<Journey>, date: Instant, savedAt: Instant, fromPoint: StopGps?, toPoint: StopGps?) =
    copy(
        trip = trip.take(CACHED_JOURNEY_LIMIT), tripSavedAt = savedAt, arrivalDepartureDate = date,
        fromPoint = fromPoint, toPoint = toPoint,
    )

/**
 * The search on screen when the process was killed, as its stored recent: with its journeys (whatever the save
 * duration) and the points they were planned from, which the saved criteria lack. Just [killed] when not stored.
 */
fun restoredSearch(killed: RecentTripSearch, stored: List<RecentTripSearch>): RecentTripSearch =
    stored.firstOrNull { it.cacheID == killed.cacheID } ?: killed

/** A reopened search's time: [date], whether it is [customDate], and [restoredNow] for a "Now" search shown at its old time. */
data class ReopenedTime(val date: Instant, val customDate: Boolean, val restoredNow: Boolean)

/**
 * The time a recent search reopens at (iOS showRecentSearch): the one it was searched for, with its journeys. A "Now"
 * search whose journeys expired has nothing to show a past time for, so it plans from [now] again.
 */
fun RecentTripSearch.reopenedTime(hasJourneys: Boolean, now: Instant) =
    if (arrivalDepartureCustomDate || hasJourneys) ReopenedTime(arrivalDepartureDate, true, !arrivalDepartureCustomDate)
    else ReopenedTime(now, false, false)

/**
 * When a search runs, and whether at a custom time: its [date] when [customDate], else [now]. A reopened "Now" search,
 * shown at its old time ([restoredNow]), runs from now (iOS restoredNowSearch).
 */
fun searchRunsAt(date: Instant, customDate: Boolean, restoredNow: Boolean, now: Instant): Pair<Instant, Boolean> =
    if (customDate && !restoredNow) date to true else now to false

/** [search] first, without an older search between the same stops, at most [RECENT_SEARCH_LIMIT]. */
fun List<RecentTripSearch>.remember(search: RecentTripSearch) =
    (listOf(search) + filter { it.id != search.id }).take(RECENT_SEARCH_LIMIT)

/** Whether trips saved at [savedAt] may be shown after a restart: -1 hours keeps them forever, 0 never. */
fun canRestoreTrip(savedAt: Instant?, saveDurationHours: Int, now: Instant) =
    saveDurationHours == -1 ||
        (saveDurationHours > 0 && savedAt != null &&
            Duration.between(savedAt, now) < Duration.ofHours(saveDurationHours.toLong()))

/**
 * Whether trips saved at [savedAt] are out of date while the app keeps running: saved [saveDurationHours] ago or longer.
 * -1 (forever) and 0 (until the app restarts) keep them.
 */
fun hasTripExpired(savedAt: Instant?, saveDurationHours: Int, now: Instant) =
    saveDurationHours > 0 &&
        (savedAt == null || Duration.between(savedAt, now) >= Duration.ofHours(saveDurationHours.toLong()))

/** The searches as restored on launch: trips saved longer ago than [saveDurationHours] are dropped. */
fun List<RecentTripSearch>.restorable(saveDurationHours: Int, now: Instant) =
    map { if (canRestoreTrip(it.tripSavedAt, saveDurationHours, now)) it else it.copy(trip = null) }

fun encodeRecentSearches(searches: List<RecentTripSearch>): String = plannerGson.toJson(searches.toTypedArray())

/** The stored searches, or none when [json] is missing or unreadable. */
fun decodeRecentSearches(json: String?): List<RecentTripSearch> = try {
    plannerGson.fromJson(json, Array<RecentTripSearch>::class.java)?.take(RECENT_SEARCH_LIMIT).orEmpty()
} catch (_: RuntimeException) {
    // ponytail: corrupt or foreign data starts the recents afresh rather than crashing the planner.
    emptyList()
}
