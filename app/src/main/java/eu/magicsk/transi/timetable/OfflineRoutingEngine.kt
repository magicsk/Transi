package eu.magicsk.transi.timetable

import android.database.sqlite.SQLiteDatabase
import eu.magicsk.transi.data.models.ArrivalDeparture
import eu.magicsk.transi.data.models.Journey
import eu.magicsk.transi.data.models.Part
import eu.magicsk.transi.data.models.PartStop
import eu.magicsk.transi.data.models.ROUTE_TYPE_WALK
import eu.magicsk.transi.data.remote.responses.Stop
import eu.magicsk.transi.data.remote.responses.idsbk.StopGps
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Ids of offline journeys, which page like neither online source. */
const val OFFLINE_JOURNEY_PREFIX = "o-"

/** Minutes to spare at every change when the rider set none, as on iOS and the server. */
const val DEFAULT_MIN_CHANGE_MINUTES = 1

/** Departure searches find the journeys leaving within this window after the requested time, arrive-by ones those arriving within it before. */
private const val SEARCH_WINDOW_SECONDS = 60 * 60
/** A window with fewer journeys than this is doubled, up to [MAX_SEARCH_WINDOW_SECONDS]. */
private const val MIN_WINDOW_JOURNEYS = 3
private const val MAX_SEARCH_WINDOW_SECONDS = 8 * 60 * 60
/** Arrive-by searches also try departures this long before the window, so journeys this long still arrive in it. */
private const val MAX_ARRIVE_BY_JOURNEY_SECONDS = 2 * 60 * 60
/** The previous service day's trips run past midnight until about this time. */
private const val EARLY_MORNING_SECONDS = 5 * 60 * 60
/** A search needs at most the previous, requested and next service day. */
private const val DAY_CACHE_LIMIT = 3
private const val FOOTPATH_CACHE_LIMIT = 2

/**
 * A stop name the timetables lack takes the stops this close to where the stop was picked whose name contains it (the
 * widest real station, Americké nám., spans 416 m).
 */
private const val STATION_RADIUS_METERS = 500.0

/** Stop names of the stops list to more timetable names, as on iOS and the server (OfflineStopResolver). */
private val STOP_ALIASES = mapOf(
    "Autobusová stanica" to listOf("Bratislava, AS", "Bratislava, Autobusová stanica"),
    "Hlavná stanica" to listOf("Bratislava hl.st.", "Bratislava hlavná stanica", "Bratislava, Hlavná stanica"),
    "Stn. Petržalka" to listOf("Bratislava-Petržalka", "Bratislava, Petržalka"),
    "Stn. Vajnory" to listOf("Bratislava-Vajnory"),
    "Stn. Vinohrady" to listOf("Bratislava-Vinohrady"),
    "Stn. Nové Mesto" to listOf("Bratislava-Nové Mesto"),
    "Pezinok, Žel. stanica" to listOf("Pezinok"),
    "Senec, Žel. stanica" to listOf("Senec"),
    "Miloslavov, Žel. stanica" to listOf("Miloslavov"),
    "Rovinka" to listOf("Rovinka"),
)

/** Where an offline trip starts or ends. */
sealed interface OfflineTripEnd {
    /**
     * The stops named like [stop], as picked from the stops list. A name the timetables lack takes the stops around
     * where the stop stands whose name contains it, else that place as a [Point].
     */
    data class Named(val stop: Stop) : OfflineTripEnd

    /** A place, like the rider's location: the trip walks from or to the stops within the walk limit, labelled [name]. */
    data class Point(val lat: Double, val lon: Double, val name: String) : OfflineTripEnd
}

/** A page of offline journeys and where the next page starts. */
data class OfflineJourneys(val journeys: List<Journey>, val next: OfflineNextPage)

/** Passed back to [OfflineRoutingEngine.search], with the same ends and options, for the journeys after a page. */
data class OfflineNextPage(val date: Instant)

/**
 * The offline trip planner over the downloaded timetables: a port of the iOS one (OfflineRoutingEngine,
 * OfflineTimetableRouter and OfflineJourneyGrouper), which the server runs too. Keeps the stops, the footpaths of the
 * last walk limits and the timetables of the last service days of the open database in memory.
 */
@Singleton
class OfflineRoutingEngine @Inject constructor(private val database: TimetableDatabase) {
    val isReady: Boolean get() = database.isReady

    /** Whether the open timetables are the newest ones the server lists; see [TimetableDatabase.isLatest]. */
    val isLatest: Boolean get() = database.isLatest

    private val lock = Any()
    private var cache: TimetableCache? = null

    /** The first page of [search] between two stops; null when the database is not open or has no stop for one. */
    suspend fun plan(
        from: Stop,
        to: Stop,
        date: Instant,
        arrivalDeparture: ArrivalDeparture,
        maxTransfers: Int,
        maxWalkMinutes: Int,
        minChangeMinutes: Int = DEFAULT_MIN_CHANGE_MINUTES,
        stops: List<Stop> = emptyList(),
    ): List<Journey>? = search(
        OfflineTripEnd.Named(from), OfflineTripEnd.Named(to), date, arrivalDeparture, maxTransfers, maxWalkMinutes,
        minChangeMinutes, stops = stops,
    )?.journeys

    /**
     * Journeys from [from] to [to]: leaving from [date] on, soonest first; with [ArrivalDeparture.ARRIVAL] arriving by
     * it, in arrival order (see [sortedOfflineJourneys]). [page], a previous page's [OfflineJourneys.next], continues
     * the list after it instead ([date] is then unused): later departures, or later arrivals for arrive-by, as online
     * paging does. [stops], the stops list, links each leg's stops to it. Empty journeys when none runs; null when the
     * database is not open or closes meanwhile, or an end has no stop within reach, for the online planner to answer.
     */
    suspend fun search(
        from: OfflineTripEnd,
        to: OfflineTripEnd,
        date: Instant,
        arrivalDeparture: ArrivalDeparture,
        maxTransfers: Int,
        maxWalkMinutes: Int,
        minChangeMinutes: Int = DEFAULT_MIN_CHANGE_MINUTES,
        page: OfflineNextPage? = null,
        stops: List<Stop> = emptyList(),
    ): OfflineJourneys? {
        if (!database.isReady) {
            synchronized(lock) { cache = null }
            return null
        }
        val network = network(maxWalkMinutes.coerceAtLeast(0)) ?: return null
        return OfflinePlanner(network) { day -> timetable(day, network.stops) }
            .search(from, to, date, arrivalDeparture, maxTransfers, minChangeMinutes, page, stops)
    }

    /**
     * Whether the offline timetables still have trains on [date]'s Bratislava day: the operator publishes each year's
     * only around its start. True without any trains (they are then never missing) or an open database.
     */
    suspend fun coversTrains(date: Instant): Boolean =
        coversTrains(date, database.read { db -> synchronized(lock) { cacheFor(db).lastTrainsDay(db) } })

    private suspend fun network(maxWalkMinutes: Int): OfflineNetwork? = database.read { db ->
        synchronized(lock) {
            val cache = cacheFor(db)
            val stops = cache.stops ?: loadStops(db.query).also { cache.stops = it }
            val footpaths = cache.footpaths.getOrPut(maxWalkMinutes) { buildFootpaths(stops.stops, maxWalkMinutes) }
            cache.footpaths.trim(FOOTPATH_CACHE_LIMIT)
            OfflineNetwork(stops, footpaths)
        }
    }

    /** The day's timetable; null when the database closed or was replaced since [stops] were loaded. */
    private suspend fun timetable(day: LocalDate, stops: OfflineStops): OfflineDay? = database.read { db ->
        // Overlapping searches wait for one load of a day instead of each loading it.
        synchronized(lock) {
            val cache = cacheFor(db)
            if (cache.stops !== stops) return@read null
            cache.days.getOrPut(day) {
                val services = TIMETABLE_FEEDS.associateWith { db.activeServiceIds(it, day) }
                loadDay(db.query, stops, services, serviceDayStart(day))
            }.also { cache.days.trim(DAY_CACHE_LIMIT) }
        }
    }

    /** The cache of [db], a new one after the database was replaced. Under [lock]. */
    private fun cacheFor(db: SQLiteDatabase): TimetableCache =
        cache?.takeIf { it.db === db } ?: TimetableCache(db).also { cache = it }

    private class TimetableCache(val db: SQLiteDatabase) {
        var stops: OfflineStops? = null
        /** Least recently used first. */
        val days = LinkedHashMap<LocalDate, OfflineDay>(DAY_CACHE_LIMIT + 1, 0.75f, true)
        val footpaths = LinkedHashMap<Int, OfflineFootpaths>(FOOTPATH_CACHE_LIMIT + 1, 0.75f, true)
        private var lastTrainsDayLoaded = false
        private var lastTrainsDay: String? = null

        fun lastTrainsDay(db: SQLiteDatabase): String? {
            if (!lastTrainsDayLoaded) {
                lastTrainsDay = lastTrainsDay(db.query)
                lastTrainsDayLoaded = true
            }
            return lastTrainsDay
        }
    }
}

private val SQLiteDatabase.query: TimetableQuery get() = { sql, args -> select(sql, *args) }

/** yyyyMMdd of the last day of the trains feed's calendar; null without trains. */
internal fun lastTrainsDay(query: TimetableQuery): String? =
    query("SELECT MAX(end_date) FROM calendar WHERE feed = 'trains'", emptyArray())
        .use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }

/** Whether the trains feed, running until [lastTrainsDay] (none: never missing), covers [date]'s Bratislava day. */
internal fun coversTrains(date: Instant, lastTrainsDay: String?): Boolean =
    lastTrainsDay == null || date.atZone(BRATISLAVA).toLocalDate().serviceDate() <= lastTrainsDay

private fun <K, V> LinkedHashMap<K, V>.trim(limit: Int) {
    while (size > limit) remove(keys.first())
}

/**
 * Journeys sorted as the planner lists offline ones: soonest departure first; for arrive-by, whose pages are cut by
 * arrival, earliest arrival first and among those the latest departure, so a later page never lands above them.
 */
fun sortedOfflineJourneys(journeys: List<Journey>, arrivalDeparture: ArrivalDeparture): List<Journey> =
    if (arrivalDeparture == ArrivalDeparture.ARRIVAL) {
        journeys.sortedWith(compareBy<Journey> { it.parts.last().endArrival }.thenByDescending { it.parts.first().startDeparture })
    } else {
        journeys.sortedBy { it.parts.first().startDeparture }
    }

/** The stops and the footpaths of one walk limit. */
internal class OfflineNetwork(val stops: OfflineStops, val footpaths: OfflineFootpaths)

/** A place a trip starts or ends at, which is no stop. */
private class Place(val name: String, val lat: Double, val lon: Double) {
    val gps get() = StopGps(lon = lon, lat = lat)
}

/** A trip end resolved to the stops it starts or ends at: [named] ones, or those around [place]. */
private class ResolvedEnd(val endpoints: List<Endpoint>, val named: List<Int>, val place: Place?) {
    /** The walk between the place and its nearest stop; none at named stops. */
    val shortestWalk get() = if (place == null) 0 else endpoints.minOfOrNull { it.walk } ?: 0

    /**
     * Only the stops it walks to in less than [seconds]: around a place, or a named stop's footpaths (the named stops
     * themselves need no walk).
     */
    fun within(seconds: Int) = ResolvedEnd(endpoints.filter { it.walk == 0 || it.walk < seconds }, named, place)
}

/** Where the whole walk starts or ends. */
private class WalkEnd(val name: String, val code: String?, val gps: StopGps, val isPlace: Boolean = false)

/** The whole way on foot, which takes [seconds]. */
private class WholeWalk(val start: WalkEnd, val end: WalkEnd, val seconds: Int)

/** The engine's search over the timetables in memory, which [timetable] gives by service day (null when closed). */
internal class OfflinePlanner(
    private val network: OfflineNetwork,
    private val timetable: suspend (LocalDate) -> OfflineDay?,
) {
    private val stops = network.stops.stops

    suspend fun search(
        from: OfflineTripEnd,
        to: OfflineTripEnd,
        date: Instant,
        arrivalDeparture: ArrivalDeparture,
        maxTransfers: Int,
        minChangeMinutes: Int,
        page: OfflineNextPage?,
        imhdStops: List<Stop>,
    ): OfflineJourneys? = withContext(Dispatchers.Default) {
        val resolvedOrigin = resolve(from, POINT_ORIGIN) ?: return@withContext null
        val resolvedDestination = resolve(to, POINT_DESTINATION) ?: return@withContext null
        val wholeWalk = wholeWalk(resolvedOrigin, resolvedDestination)
        // A ride walks from and to a place end, at least to its nearest stop: when that alone takes as long as the whole
        // walk, no ride beats it. Nor does one from or to a stop that takes as long to walk to with the walk at the
        // other end, a place's or a named stop's footpath, so the router starts from and to only the stops close
        // enough (as the server does).
        val ridesCanBeatWalk =
            wholeWalk == null || resolvedOrigin.shortestWalk + resolvedDestination.shortestWalk < wholeWalk.seconds
        val origin = wholeWalk?.let { resolvedOrigin.within(it.seconds - resolvedDestination.shortestWalk) } ?: resolvedOrigin
        val destination =
            wholeWalk?.let { resolvedDestination.within(it.seconds - resolvedOrigin.shortestWalk) } ?: resolvedDestination
        val arrival = arrivalDeparture == ArrivalDeparture.ARRIVAL
        val searchDate = page?.date ?: date
        val arrivingAfter = if (arrival) page?.date else null
        var window = SEARCH_WINDOW_SECONDS
        var candidates = emptyList<OfflineCandidate>()
        while (ridesCanBeatWalk) {
            // An arrive-by page that continues a list keeps its lower bound and widens forward, so it never returns
            // journeys from before it, which the list already shows.
            val windowDate = arrivingAfter?.plusSeconds(window.toLong()) ?: searchDate
            candidates = searchWindow(
                origin, destination, windowDate, window, arrival, maxTransfers, minChangeMinutes, wholeWalk?.seconds,
            ) ?: return@withContext null
            // A ride that takes as long as walking the whole way is no help on any page, like one riding away and
            // walking back; left out before counting, so the window widens to the rides that are.
            if (wholeWalk != null) candidates = candidates.filter { it.durationSeconds < wholeWalk.seconds }
            if (candidates.size >= MIN_WINDOW_JOURNEYS || window >= MAX_SEARCH_WINDOW_SECONDS) break
            window *= 2
        }
        val rides = groupJourneys(candidates, arrivalDeparture)
        // The first page also walks the whole way when it can, unless a ride gets there sooner (or lets the rider leave
        // later when arriving by a time).
        val walk = if (page == null) wholeWalk?.let { walkJourney(it, date, arrival) } else null
        val beatsRides = walk != null && rides.all {
            if (arrival) walk.departureSeconds >= it.departureSeconds else walk.arrivalSeconds <= it.arrivalSeconds
        }
        val stopIds = ImhdStopIds(imhdStops)
        val journeys = (if (beatsRides) rides + walk!! else rides).sortedWith(displayOrder(arrivalDeparture)).map {
            Journey(OFFLINE_JOURNEY_PREFIX + UUID.randomUUID(), withStops(it, stopIds), it.zones.sorted())
        }
        val withRides = journeys.filter { journey -> journey.parts.any { !it.isWalk } }
        OfflineJourneys(sortedOfflineJourneys(journeys, arrivalDeparture), nextPage(searchDate, withRides, arrival, page != null))
    }

    /**
     * Where the next page starts: where this one's window ended, so no journey is skipped; a window widened for sparse
     * service ends after its last journey. Arrive-by pages move forward too, as online paging does: the next one's
     * arrivals come after this one's (the first page's reach the requested time).
     */
    private fun nextPage(searchDate: Instant, journeys: List<Journey>, arrival: Boolean, continuing: Boolean): OfflineNextPage {
        val window = searchDate.plusSeconds(SEARCH_WINDOW_SECONDS.toLong())
        val widest = searchDate.plusSeconds(MAX_SEARCH_WINDOW_SECONDS.toLong())
        val next = if (!arrival) {
            journeys.maxOfOrNull { it.parts.first().startDeparture }?.let { maxOf(window, it.plusSeconds(1)) } ?: widest
        } else {
            val latestArrival = journeys.maxOfOrNull { it.parts.last().endArrival }
            when {
                continuing -> latestArrival?.let { maxOf(window, it) } ?: widest
                else -> latestArrival?.takeIf { it > searchDate } ?: searchDate
            }
        }
        return OfflineNextPage(next)
    }

    private fun resolve(end: OfflineTripEnd, anchor: Int): ResolvedEnd? {
        val place = when (end) {
            is OfflineTripEnd.Point -> Place(end.name, end.lat, end.lon)
            is OfflineTripEnd.Named -> {
                val named = stopsNamed(end.stop.name, end.stop.lat, end.stop.lng)
                if (named.isNotEmpty()) return ResolvedEnd(namedEndpoints(named, network.footpaths), named, null)
                Place(end.stop.name, end.stop.lat, end.stop.lng)
            }
        }
        val endpoints = pointEndpoints(stops, place.lat, place.lon, network.footpaths.limitSeconds, anchor)
        return if (endpoints.isEmpty()) null else ResolvedEnd(endpoints, emptyList(), place)
    }

    /**
     * The stops named like [name] (also with "Bratislava, " and the aliases), as on iOS and the server; else, unlike
     * them, only those within [STATION_RADIUS_METERS] of where it was picked whose name contains it (iOS takes them
     * anywhere, like every town's "Cintorín"), without train stations.
     */
    private fun stopsNamed(name: String, lat: Double, lon: Double): List<Int> {
        if (name.isBlank()) return emptyList()
        val names = setOf(name, "Bratislava, $name") + STOP_ALIASES[name].orEmpty()
        return stops.indices.filter { stops[it].name in names }.ifEmpty {
            val bare = name.substringAfter(",").trim()
            stops.indices.filter {
                val stop = stops[it]
                stop.feed != "trains" && stop.name.contains(bare, ignoreCase = true) &&
                    haversineMeters(lat, lon, stop.lat, stop.lon) <= STATION_RADIUS_METERS
            }
        }
    }

    /**
     * Journeys leaving in `[date, date + window)`, or arriving in `(date - window, date]`, with seconds relative to the
     * requested service day. Trips of the previous service day run past midnight, and the next day's start inside a
     * window that crosses it. Null when the database closed.
     */
    private suspend fun searchWindow(
        origin: ResolvedEnd,
        destination: ResolvedEnd,
        date: Instant,
        window: Int,
        arrival: Boolean,
        maxTransfers: Int,
        minChangeMinutes: Int,
        maxDuration: Int?,
    ): List<OfflineCandidate>? {
        val day = date.atZone(BRATISLAVA).toLocalDate()
        val dayStart = serviceDayStart(day)
        val seconds = (date.epochSecond - dayStart.epochSecond).toInt()
        val first = if (arrival) seconds - window - MAX_ARRIVE_BY_JOURNEY_SECONDS else seconds
        val last = if (arrival) seconds else seconds + window - 1
        // The next day's trips can be boarded after a walk to them that starts before it; arriving by a time before
        // it, none can be.
        val longestWalkToBoard = when {
            arrival -> 0
            origin.place != null -> origin.endpoints.maxOfOrNull { it.walk } ?: 0
            else -> network.footpaths.limitSeconds
        }
        val candidates = ArrayList<OfflineCandidate>()
        for (offset in -1..1) {
            val serviceDate = day.plusDays(offset.toLong())
            // Converts to that day's seconds; a day around a clock change is not 24 hours long.
            val shift = (dayStart.epochSecond - serviceDayStart(serviceDate).epochSecond).toInt()
            if (offset == -1 && first >= EARLY_MORNING_SECONDS) continue
            if (offset == 1 && last + longestWalkToBoard < -shift) continue
            val timetable = timetable(serviceDate) ?: return null
            val router = OfflineTimetableRouter(stops.size, timetable, network.footpaths, minChangeMinutes.coerceAtLeast(0) * 60)
            val found = router.route(
                origin.endpoints, destination.endpoints, (first + shift)..(last + shift),
                if (arrival) seconds + shift else null, maxTransfers, maxDuration,
            )
            found.mapTo(candidates) { candidate(it, timetable, origin.place, destination.place, dayStart) }
        }
        // Earlier arrivals belong to the next page.
        return if (arrival) candidates.filter { it.arrivalSeconds > seconds - window } else candidates
    }

    private fun candidate(legs: List<Leg>, day: OfflineDay, origin: Place?, destination: Place?, dayStart: Instant): OfflineCandidate {
        val parts = ArrayList<Part>()
        val rides = ArrayList<OfflineRide>()
        val dayRides = ArrayList<DayRide>()
        val zones = HashSet<String>()
        var walkSeconds = 0
        fun time(seconds: Int) = day.dayStart.plusSeconds(seconds.toLong())
        fun place(at: Int) = when (at) {
            POINT_ORIGIN -> origin
            POINT_DESTINATION -> destination
            else -> null
        }
        for (leg in legs) {
            when (leg) {
                is Leg.Walk -> {
                    val fromPlace = place(leg.from)
                    val toPlace = place(leg.to)
                    // A place has no zone.
                    val fromStop = if (fromPlace == null) stops[leg.from].also { it.zone?.let(zones::add) } else null
                    val toStop = if (toPlace == null) stops[leg.to].also { it.zone?.let(zones::add) } else null
                    parts += Part(
                        startStopName = fromPlace?.name ?: fromStop?.name,
                        endStopName = toPlace?.name ?: toStop?.name,
                        startStopCode = fromStop?.platform,
                        endStopCode = toStop?.platform,
                        startDeparture = time(leg.start),
                        endArrival = time(leg.end),
                        routeType = ROUTE_TYPE_WALK,
                        tripHeadsign = null,
                        routeShortName = null,
                        startStopGps = fromPlace?.gps ?: fromStop?.gps,
                        endStopGps = toPlace?.gps ?: toStop?.gps,
                    )
                    walkSeconds += leg.end - leg.start
                }
                is Leg.OnTrip -> {
                    val ride = leg.ride
                    val route = day.routes[ride.route]
                    val trip = day.trips[route.trips[ride.trip]]
                    val row = ride.trip * route.stops.size
                    val board = stops[route.stops[ride.board]]
                    val alight = stops[route.stops[ride.alight]]
                    val boards = time(route.departures[row + ride.board])
                    val alights = time(route.arrivals[row + ride.alight])
                    parts += Part(
                        startStopName = board.name,
                        endStopName = alight.name,
                        startStopCode = board.platform,
                        endStopCode = alight.platform,
                        startDeparture = boards,
                        endArrival = alights,
                        routeType = trip.routeType,
                        tripHeadsign = trip.headsign,
                        routeShortName = trip.line,
                        startStopGps = board.gps,
                        endStopGps = alight.gps,
                    )
                    rides += OfflineRide(
                        trip.key, route.stops[ride.board], route.stops[ride.alight], boards.epochSecond, alights.epochSecond,
                    )
                    dayRides += DayRide(day, ride)
                    for (position in ride.board..ride.alight) stops[route.stops[position]].zone?.let(zones::add)
                }
            }
        }
        return OfflineCandidate(
            parts = parts,
            rides = rides,
            dayRides = dayRides,
            zones = zones,
            departureSeconds = (parts.first().startDeparture.epochSecond - dayStart.epochSecond).toInt(),
            arrivalSeconds = (parts.last().endArrival.epochSecond - dayStart.epochSecond).toInt(),
            walkSeconds = walkSeconds,
            startsAtPoint = (legs.first() as? Leg.Walk)?.from?.let { it < 0 } == true,
            endsAtPoint = (legs.last() as? Leg.Walk)?.to?.let { it < 0 } == true,
        )
    }

    /**
     * The whole way on foot from or to a place, when the walk limit allows it; from or to named stops, to the nearest
     * one. None between two named stops, as on iOS.
     */
    private fun wholeWalk(origin: ResolvedEnd, destination: ResolvedEnd): WholeWalk? {
        // Platforms within the minimum walk all take as long: the nearest by distance.
        fun nearest(end: ResolvedEnd, place: Place, named: List<Int>): Endpoint? = end.endpoints.filter { it.stop in named }
            .minWithOrNull(compareBy({ haversineMeters(place.lat, place.lon, stops[it.stop].lat, stops[it.stop].lon) }, { it.stop }))
        fun stopEnd(stop: Int) = stops[stop].let { WalkEnd(it.name, it.platform, it.gps) }
        fun placeEnd(place: Place) = WalkEnd(place.name, null, place.gps, isPlace = true)
        val walk = when {
            origin.place != null && destination.place != null -> WholeWalk(
                placeEnd(origin.place),
                placeEnd(destination.place),
                OfflineWalk.seconds(haversineMeters(origin.place.lat, origin.place.lon, destination.place.lat, destination.place.lon)),
            )
            origin.place != null -> nearest(origin, origin.place, destination.named)
                ?.let { WholeWalk(placeEnd(origin.place), stopEnd(it.stop), it.walk) }
            destination.place != null -> nearest(destination, destination.place, origin.named)
                ?.let { WholeWalk(stopEnd(it.stop), placeEnd(destination.place), it.walk) }
            else -> null
        }
        return walk?.takeIf { it.seconds <= network.footpaths.limitSeconds }
    }

    /** The whole walk as a journey, leaving at the requested time, or arriving by it. */
    private fun walkJourney(walk: WholeWalk, date: Instant, arrival: Boolean): OfflineCandidate {
        val seconds = walk.seconds
        val leaves = if (arrival) date.minusSeconds(seconds.toLong()) else date
        val dayStart = serviceDayStart(date.atZone(BRATISLAVA).toLocalDate())
        val part = Part(
            startStopName = walk.start.name,
            endStopName = walk.end.name,
            startStopCode = walk.start.code,
            endStopCode = walk.end.code,
            startDeparture = leaves,
            endArrival = leaves.plusSeconds(seconds.toLong()),
            routeType = ROUTE_TYPE_WALK,
            tripHeadsign = null,
            routeShortName = null,
            startStopGps = walk.start.gps,
            endStopGps = walk.end.gps,
        )
        val departure = (leaves.epochSecond - dayStart.epochSecond).toInt()
        return OfflineCandidate(
            listOf(part), emptyList(), emptyList(), emptySet(), departure, departure + seconds, seconds,
            startsAtPoint = walk.start.isPlace, endsAtPoint = walk.end.isPlace,
        )
    }

    /**
     * The candidate's parts, each ride's with its stops from boarding to alighting and its low-floor flag; a walk's ends
     * at stops with their station, so only a place or the rider's position counts as a point (see journeyEndPlace).
     */
    private fun withStops(candidate: OfflineCandidate, stopIds: ImhdStopIds): List<Part> {
        val rides = candidate.dayRides.iterator()
        val lastIndex = candidate.parts.lastIndex
        return candidate.parts.mapIndexed { index, part ->
            if (part.isWalk) {
                val startsAtPoint = index == 0 && candidate.startsAtPoint
                val endsAtPoint = index == lastIndex && candidate.endsAtPoint
                return@mapIndexed part.copy(
                    startStationId = if (startsAtPoint) null else part.startStopName?.let { stopIds.station(it, part.startStopCode) },
                    endStationId = if (endsAtPoint) null else part.endStopName?.let { stopIds.station(it, part.endStopCode) },
                )
            }
            if (!rides.hasNext()) return@mapIndexed part
            val dayRide = rides.next()
            val ride = dayRide.ride
            val route = dayRide.day.routes[ride.route]
            val row = ride.trip * route.stops.size
            part.copy(
                lowFloor = dayRide.day.trips[route.trips[ride.trip]].lowFloor,
                stops = (ride.board..ride.alight).map { position ->
                    val stop = stops[route.stops[position]]
                    // When the trip leaves each stop, and when it arrives at the last one.
                    val seconds = if (position == ride.alight) route.arrivals[row + position] else route.departures[row + position]
                    PartStop(
                        name = stop.name,
                        platform = stop.platform,
                        time = dayRide.day.dayStart.plusSeconds(seconds.toLong()),
                        gps = stop.gps,
                        zone = stop.zone,
                        isRequestStop = route.requestStops[row + position],
                        stopId = stopIds.of(stop.name, stop.platform),
                    )
                },
            )
        }
    }
}

/** The stops list's ids by name. */
private class ImhdStopIds(stops: List<Stop>) {
    private val byName = stops.filter { it.id > 0 }.groupBy { it.name }

    /** The stop with that name, preferring one with the platform; regional names carry a "Bratislava, " the list's lack. */
    fun of(name: String, platform: String?): Int? = stop(name, platform)?.id

    /** That stop's IDS BK station; null without one. */
    fun station(name: String, platform: String?): Int? = stop(name, platform)?.station_id?.takeIf { it > 0 }

    private fun stop(name: String, platform: String?): Stop? {
        val named = byName[name] ?: byName[name.replace("Bratislava, ", "")] ?: return null
        return named.firstOrNull { stop -> stop.platform_labels?.any { it.label == platform } == true } ?: named.first()
    }
}
