package eu.magicsk.transi.util

import android.content.SharedPreferences
import eu.magicsk.transi.BuildConfig
import eu.magicsk.transi.data.models.ArrivalDeparture
import eu.magicsk.transi.data.models.BRATISLAVA
import eu.magicsk.transi.data.models.Journey
import eu.magicsk.transi.data.models.ServerTripAnswer
import eu.magicsk.transi.data.models.transferBuffers
import eu.magicsk.transi.data.remote.responses.Stop
import eu.magicsk.transi.data.remote.responses.idsbk.StopGps
import eu.magicsk.transi.data.remote.responses.idsbk.RaptorRequest
import eu.magicsk.transi.data.remote.responses.idsbk.RaptorResponse
import eu.magicsk.transi.repository.DataRepository
import eu.magicsk.transi.repository.IdsbkSession
import eu.magicsk.transi.timetable.OfflineRoutingEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow

private const val SEARCH_HOURS = 2
private const val RETRY_SEARCH_HOURS = 8
private val cepoDateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd")
private val clockFormat = DateTimeFormatter.ofPattern("HH:mm")

/** A search's first page, or the next page of the R-API, the I-API, or of our server or the offline timetables. */
enum class FetchSource { INITIAL, MORE_RAPTOR, MORE_IMHD, MORE_PLANNED }

/** Where the next page of each source starts; [planned] for our server's and the offline timetables' pages. */
data class PagingDates(val raptor: Instant?, val imhd: Instant?, val planned: Instant? = null)

/**
 * What a search runs between: a stop by its name, or the current location or a place by its [point] and [label], with
 * the nearest [stop] for the planners that only take stops (the R-API, the I-API and, for now, the offline timetables).
 */
data class PlannerEnd(val label: String, val stop: Stop, val point: StopGps? = null)

/** A page of journeys, by who planned it. */
sealed interface PlannerAnswer {
    /** Our server (`s-` journeys) or the offline timetables (`o-`); empty when they found none. */
    data class Planned(val journeys: List<Journey>) : PlannerAnswer

    /**
     * The R-API and I-API: their journeys, [imhd] null when the I-API failed; [imhdFound] every I-API journey, also
     * those not shown, which its paging follows.
     */
    data class Online(
        val raptorAnswered: Boolean,
        val raptor: List<Journey>,
        val imhd: List<Journey>?,
        val imhdFound: List<Journey>? = imhd,
    ) : PlannerAnswer {
        val isEmpty get() = raptor.isEmpty() && imhd.isNullOrEmpty()
    }
}

/**
 * A search's first page, as iOS `fetchTrip`: the offline timetables when [offlineFirst] (on, ready, the newest and with
 * trains that day), else our server. A server that wasn't reached hands over to the offline timetables when they are
 * [offlineReady], else to the R-API and I-API; one that answered without journeys has the same timetables as the
 * offline ones, so the R-API and I-API go first, then the offline timetables. [offline] is null when they can't plan
 * the trip (closed, or a stop they lack), which moves on to the next source.
 */
suspend fun planFirstPage(
    offlineFirst: Boolean,
    offlineReady: Boolean,
    offline: suspend () -> List<Journey>?,
    server: suspend () -> ServerTripAnswer,
    online: suspend () -> PlannerAnswer.Online,
): PlannerAnswer {
    var offlineTried = false
    suspend fun offlineAnswer(): PlannerAnswer? {
        if (offlineTried) return null
        offlineTried = true
        return offline()?.let(PlannerAnswer::Planned)
    }
    if (offlineFirst) offlineAnswer()?.let { return it }
    when (val answer = server()) {
        is ServerTripAnswer.Journeys -> if (answer.journeys.isNotEmpty()) return PlannerAnswer.Planned(answer.journeys)
        ServerTripAnswer.Unreachable -> if (offlineReady) offlineAnswer()?.let { return it }
        ServerTripAnswer.Unplannable -> Unit
    }
    val found = online()
    // The offline timetables never go back online, so this ends there.
    if (found.isEmpty && offlineReady) offlineAnswer()?.let { return it }
    return found
}

/** Our server's query (`timetable/trip`); a page after the first is [continuing], arrive-by ones [arrivingAfter] its date. */
fun serverTripQuery(
    from: PlannerEnd,
    to: PlannerEnd,
    date: Instant,
    arrivalDeparture: ArrivalDeparture,
    maxTransfers: Int,
    maxWalk: Int,
    minChange: Int,
    continuing: Boolean = false,
): Map<String, String> = buildMap {
    put("from", from.label)
    put("to", to.label)
    from.point?.let { put("from_lat", coordinate(it.lat)); put("from_lon", coordinate(it.lon)) }
    to.point?.let { put("to_lat", coordinate(it.lat)); put("to_lon", coordinate(it.lon)) }
    put("date", isoDateTime(date))
    put("mode", if (arrivalDeparture == ArrivalDeparture.ARRIVAL) "arrival" else "departure")
    put("max_transfers", maxTransfers.toString())
    put("max_walk", maxWalk.toString())
    put("min_change", minChange.toString())
    if (continuing && arrivalDeparture == ArrivalDeparture.ARRIVAL) put("arriving_after", isoDateTime(date))
    if (continuing) put("continuing", "true")
}

/** Plain decimal degrees, to about 10 cm. */
private fun coordinate(degrees: Double) = String.format(Locale.ROOT, "%.6f", degrees)

/** ISO 8601 with the Bratislava offset, like 2026-12-07T18:00:00+01:00. */
fun isoDateTime(date: Instant): String =
    date.truncatedTo(ChronoUnit.SECONDS).atZone(BRATISLAVA).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

private const val PLANNED_WINDOW_SECONDS = 3600L
private const val PLANNED_WIDEST_WINDOW_SECONDS = 8 * 3600L

/**
 * Where the next page of our server or the offline timetables starts after a page searched at [date] found [journeys]
 * (iOS advanceOfflineSearchDate): where its window ended, so no journey is skipped, or after its last journey. Arrive-by
 * pages move forward too: the first one covered up to the time asked for, the next ones arrive later.
 */
fun nextPlannedDate(date: Instant, journeys: List<Journey>, arrivalDeparture: ArrivalDeparture, continuing: Boolean): Instant {
    val window = date.plusSeconds(PLANNED_WINDOW_SECONDS)
    val widest = date.plusSeconds(PLANNED_WIDEST_WINDOW_SECONDS)
    if (arrivalDeparture == ArrivalDeparture.DEPARTURE) {
        val latest = journeys.mapNotNull { it.parts.firstOrNull()?.startDeparture }.maxOrNull() ?: return widest
        return maxOf(window, latest.plusSeconds(1))
    }
    val latest = journeys.mapNotNull { it.parts.lastOrNull()?.endArrival }.maxOrNull()
    return when {
        continuing -> latest?.let { maxOf(window, it) } ?: widest
        latest != null && latest > date -> latest
        else -> date
    }
}

/** "Current location" from the stop pickers (id 0 here, -1 on iOS). */
val Stop.isActualLocation get() = type == "location"

/** An address or place from the stop picker, which the planners plan to or from by its position. */
val Stop.isPlace get() = type == "place"

/** The current location or a place: a planner end with a position rather than a stop. */
val Stop.isPoint get() = isActualLocation || isPlace

/**
 * A place as a planner end (iOS `Stop.place`). The same position always gets the same id, below the current location's
 * and the stops'. Positions a few meters apart differ; whole degrees apart don't, but places are searched within less.
 */
fun placeStop(name: String, city: String, lat: Double, lng: Double): Stop {
    val (latCell, lngCell) = listOf(lat, lng).map { Math.round(abs(it) * 40_000) % 40_000 }
    return Stop((-2 - latCell * 40_000 - lngCell).toInt(), 0, name, city, "place", 0, lat, lng, null)
}

/** The first real stop: the stops list is sorted by distance once the location is known. */
fun List<Stop>.nearest() = firstOrNull { it.id > 0 }

/** The stop nearest [point] that the R-API and I-API plan with: a real stop with an IDS BK station. */
fun List<Stop>.nearestTo(point: StopGps): Stop? {
    val cos = cos(Math.toRadians(point.lat))
    return filter { it.id > 0 && it.station_id > 0 }
        .minByOrNull { (it.lat - point.lat).pow(2) + ((it.lng - point.lon) * cos).pow(2) }
}

/**
 * [end] for the planners: a stop by its name; the current location ([location], null without a fix) or a place by its
 * [point][PlannerEnd.point], labelled [currentLocation] or with the place's name, and the stop nearest it for the
 * planners that only take stops. Null without a position or a stop near it.
 */
fun plannerEnd(end: Stop, location: StopGps?, stops: List<Stop>, currentLocation: String): PlannerEnd? {
    if (!end.isPoint) return PlannerEnd(end.name, end)
    val point = if (end.isActualLocation) location else StopGps(lon = end.lng, lat = end.lat)
    point ?: return null
    val nearest = stops.nearestTo(point) ?: return null
    return PlannerEnd(if (end.isActualLocation) currentLocation else end.name, nearest, point)
}

/**
 * The stop a field for the current location or a place names after it: the one [journeys] were planned from
 * ([isFrom]) or to by a planner that only takes stops. Null for a stop, before any journeys, and for our server's,
 * whose walks start or end at the point itself. Never a walk the app made up.
 */
fun plannedStopName(end: Stop?, journeys: List<Journey>?, isFrom: Boolean): String? {
    if (end?.isPoint != true) return null
    // TODO(offline router merge): the ported router plans from points too, so its o- journeys go without the stop.
    val journey = journeys?.firstOrNull()?.takeUnless { it.isServer } ?: return null
    return if (isFrom) journey.parts.firstOrNull()?.startStopName else journey.parts.lastOrNull()?.endStopName
}

/** The R-API needs both its address and its key from local.properties. */
val hasRaptorApi get() = BuildConfig.R_API_KEY.isNotEmpty() && BuildConfig.R_API_URL.isNotEmpty()

fun raptorRequest(
    fromStationId: Int,
    toStationId: Int,
    date: Instant,
    arrivalDeparture: ArrivalDeparture,
    maxWalkDuration: Int,
    maxTransfers: Int,
): RaptorRequest {
    val iso = DateTimeFormatter.ISO_INSTANT.format(date.truncatedTo(ChronoUnit.SECONDS))
    val departure = arrivalDeparture == ArrivalDeparture.DEPARTURE
    return RaptorRequest(
        max_walk_duration = maxWalkDuration,
        max_transfers = maxTransfers,
        search_from_hours = if (departure) null else SEARCH_HOURS,
        search_to_hours = if (departure) SEARCH_HOURS else null,
        search_from = if (departure) iso else null,
        search_to = if (departure) null else iso,
        from_station_id = listOf(fromStationId),
        to_station_id = listOf(toStationId),
    )
}

/** The one retry after an empty R-API answer: the same search over 8 hours; null when nothing would change. */
fun RaptorRequest.widened(): RaptorRequest? = copy(
    search_from_hours = if (search_from_hours == SEARCH_HOURS) RETRY_SEARCH_HOURS else search_from_hours,
    search_to_hours = if (search_to_hours == SEARCH_HOURS) RETRY_SEARCH_HOURS else search_to_hours,
).takeIf { it != this }

/** The R-API answer, retried once over 8 hours when empty; null when it failed. */
suspend fun DataRepository.raptorTrip(session: String, body: RaptorRequest): RaptorResponse? {
    val response = getRaptorTrip(session, body).data ?: return null
    if (!response.journey.isNullOrEmpty()) return response
    val retry = body.widened() ?: return response
    return getRaptorTrip(session, retry).data ?: response
}

/**
 * Journeys from [from] to [to] leaving around [date], soonest first, for a followed trip's other connections (iOS
 * searchJourneys): from both online sources, or from the offline timetables when the offline planner is on and they are
 * ready, and also when the online sources find nothing.
 */
suspend fun searchJourneys(
    repository: DataRepository,
    idsbk: IdsbkSession,
    offline: OfflineRoutingEngine,
    prefs: SharedPreferences,
    stops: List<Stop>,
    from: Stop,
    to: Stop,
    date: Instant,
): List<Journey> = coroutineScope {
    val maxTransfers = prefs.intPref(Prefs.TRIP_MAX_TRANSFERS, Prefs.TRIP_MAX_TRANSFERS_DEFAULT)
    val maxWalk = prefs.intPref(Prefs.TRIP_MAX_WALK_DURATION, Prefs.TRIP_MAX_WALK_DURATION_DEFAULT)
    val minChange = prefs.intPref(Prefs.TRIP_MIN_CHANGE_DURATION, Prefs.TRIP_MIN_CHANGE_DURATION_DEFAULT)
    suspend fun offlineJourneys() = offline.plan(from, to, date, ArrivalDeparture.DEPARTURE, maxTransfers, maxWalk).orEmpty()
    if (offline.isReady && prefs.getBoolean(Prefs.OFFLINE_TRIP_PLANNER, false)) return@coroutineScope offlineJourneys()
    val raptor = async {
        (if (hasRaptorApi) idsbk.token() else null)?.let { session ->
            repository.raptorTrip(
                session, raptorRequest(from.station_id, to.station_id, date, ArrivalDeparture.DEPARTURE, maxWalk, maxTransfers),
            )
        }
    }
    val imhd = async { repository.getTrip("g${from.id}", "g${to.id}", cepoDate(date), clock(date), false).data }
    val raptorJourneys = raptor.await()?.journey.orEmpty()
    val imhdResponse = imhd.await()
    val journeys = withContext(Dispatchers.Default) {
        mergeJourneys(
            emptyList(),
            withTimeToChange(mapRaptorJourneys(raptorJourneys), minChange) +
                withTimeToChange(imhdResponse?.let { mapCepoJourneys(it, stops) }.orEmpty(), minChange),
        )
    }
    if (journeys.isEmpty() && offline.isReady) offlineJourneys() else journeys
}

/**
 * Without the journeys with less time to change than [minimum] minutes, which the R-API and I-API don't know (iOS
 * withTimeToChange); all of them when none has enough.
 */
fun withTimeToChange(journeys: List<Journey>, minimum: Int): List<Journey> =
    journeys.filter { journey -> journey.transferBuffers().values.all { it.minutes >= minimum } }.ifEmpty { journeys }

/** I-API `pd`: the Bratislava date. */
fun cepoDate(date: Instant): String = date.atZone(BRATISLAVA).format(cepoDateFormat)

/** The Bratislava HH:mm: the I-API `pt` and the planner's times on screen. */
fun clock(date: Instant): String = date.atZone(BRATISLAVA).format(clockFormat)

/** Both lists without repeats ([Journey.sameRidesKey]; the first one stays), soonest first. */
fun mergeJourneys(current: List<Journey>, new: List<Journey>): List<Journey> =
    (current + new).distinctBy { it.sameRidesKey }.sortedBy { it.parts.firstOrNull()?.startDeparture ?: Instant.MAX }

/**
 * The paging dates after a response, as iOS: the R-API moves on 2 hours per answer; the I-API 1 hour when it found
 * nothing, else to a minute after the departure of its last journey.
 */
fun nextPagingDates(
    source: FetchSource,
    dates: PagingDates,
    raptorAnswered: Boolean,
    imhdAnswered: Boolean,
    imhdJourneys: List<Journey>,
) = dates.copy(
    raptor = if (raptorAnswered || source == FetchSource.MORE_RAPTOR) dates.raptor?.plusSeconds(7200) else dates.raptor,
    imhd = if ((imhdAnswered || source == FetchSource.MORE_IMHD) && imhdJourneys.isEmpty()) {
        dates.imhd?.plusSeconds(3600)
    } else {
        imhdJourneys.lastOrNull()?.parts?.firstOrNull()?.startDeparture?.plusSeconds(60) ?: dates.imhd
    },
)

/**
 * Paging dates for cached journeys of a search at [date]: a minute after the last one of each online source; for our
 * server's and the offline ones, as after their first page.
 */
fun pagingDatesFor(journeys: List<Journey>, date: Instant, arrivalDeparture: ArrivalDeparture) = PagingDates(
    raptor = journeys.lastOrNull { it.isRaptor }?.parts?.firstOrNull()?.startDeparture?.plusSeconds(60),
    imhd = journeys.lastOrNull { it.isImhd }?.parts?.firstOrNull()?.startDeparture?.plusSeconds(60),
    planned = journeys.filter { it.isServer || it.isOffline }.takeIf { it.isNotEmpty() }
        ?.let { nextPlannedDate(date, it, arrivalDeparture, continuing = false) },
)
