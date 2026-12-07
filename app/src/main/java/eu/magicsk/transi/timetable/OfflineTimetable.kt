package eu.magicsk.transi.timetable

import android.database.Cursor
import eu.magicsk.transi.data.remote.responses.idsbk.StopGps
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

// The offline timetables in memory, as the iOS OfflineRoutingContext and OfflineRoutingTypes and the server's port of
// them (src/lib/planner/context.ts) hold them: stops and trips are referred to by their list index.

/** A query on the timetable database (schedule.db with base.db attached as `base`), as [select] runs it. */
internal typealias TimetableQuery = (sql: String, args: Array<out Any>) -> Cursor

/** The feeds of the timetables, in the order iOS and the server load them. */
internal val TIMETABLE_FEEDS = listOf("city", "regional", "trains")

/** Trips (19 calls on average, 40 at most) whose calls fit one 2 MB cursor window, at about 100 bytes a call. */
private const val TRIPS_PER_QUERY = 400

/** Walking between stops and to or from a place: straight-line distance at a slow pace. */
internal object OfflineWalk {
    /** Real paths detour around blocks and climb hills, so this is slower than an actual pace on a routed path. */
    const val METERS_PER_SECOND = 1.0
    const val MINIMUM_SECONDS = 60

    fun seconds(meters: Double): Int = max(MINIMUM_SECONDS, (meters / METERS_PER_SECOND).toInt())
}

internal fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val phi1 = Math.toRadians(lat1)
    val phi2 = Math.toRadians(lat2)
    val dPhi = Math.toRadians(lat2 - lat1)
    val dLambda = Math.toRadians(lon2 - lon1)
    val a = sin(dPhi / 2) * sin(dPhi / 2) + cos(phi1) * cos(phi2) * sin(dLambda / 2) * sin(dLambda / 2)
    return 6371e3 * 2 * atan2(sqrt(a), sqrt(1 - a))
}

/**
 * GTFS times count from noon minus 12 hours of the service day: midnight, except on the days the clocks change, which
 * have 23 or 25 hours.
 */
internal fun serviceDayStart(day: LocalDate): Instant =
    day.atTime(LocalTime.NOON).atZone(BRATISLAVA).toInstant().minusSeconds(12 * 3600L)

internal class OfflineStop(
    val id: String,
    val feed: String,
    val name: String,
    val lat: Double,
    val lon: Double,
    /** Platform letter, null when none. */
    val platform: String?,
    /** Fare zone, null when none (the feed writes "-"). */
    val zone: String?,
) {
    val gps get() = StopGps(lon = lon, lat = lat)
}

/** Every stop, the same every day; [indexByRowid] maps a `base.stops` rowid to its index (-1 for none). */
internal class OfflineStops(val stops: List<OfflineStop>, val indexByRowid: IntArray = IntArray(0))

internal class OfflineTrip(
    val feed: String,
    val tripId: String,
    val line: String,
    val routeType: Int,
    val headsign: String,
    /** GTFS wheelchair_accessible: true for 1, false for 2, else unknown. */
    val lowFloor: Boolean? = null,
) {
    val key get() = "$feed:$tripId"
}

/** A trip's calls in stop order: stop indexes, service-day seconds, and whether the stop is on request. */
internal class OfflineTripTimes(
    val stops: IntArray,
    val departures: IntArray,
    val arrivals: IntArray = departures,
    val requestStops: BooleanArray = BooleanArray(stops.size),
)

/**
 * Trips that serve the same stop sequence, earliest first, none overtaking another, so a route scan can board the first
 * catchable trip and ride it to every later stop. Times are one row of [stops] size per trip.
 */
internal class OfflineRoute(
    val stops: IntArray,
    /** Trip indexes, earliest first. */
    val trips: IntArray,
    val departures: IntArray,
    val arrivals: IntArray,
    val requestStops: BooleanArray,
)

/** One service day's trips, indexed for [OfflineTimetableRouter]; times are seconds from [dayStart]. */
internal class OfflineDay(
    val dayStart: Instant,
    val trips: List<OfflineTrip>,
    val routes: List<OfflineRoute>,
    /** The routes serving each stop, as pairs of route index and the stop's position on it. */
    val routesAtStop: Array<IntArray>,
)

/** The stops within the walk limit of each stop, nearest first (then by index). */
internal class OfflineFootpaths(val limitSeconds: Int, val stops: Array<IntArray>, val seconds: Array<IntArray>)

/** Groups [times] (of [trips], by index) into routes, as iOS: by stop sequence, split so that none overtakes another. */
internal fun buildDay(dayStart: Instant, stopCount: Int, trips: List<OfflineTrip>, times: List<OfflineTripTimes>): OfflineDay {
    // Grouped by stop sequence, in trip order so route indexes do not depend on hashing.
    val patternIndex = HashMap<List<Int>, Int>()
    val patterns = ArrayList<Pair<IntArray, MutableList<Int>>>()
    times.forEachIndexed { trip, timetable ->
        if (timetable.stops.size < 2) return@forEachIndexed
        val index = patternIndex.getOrPut(timetable.stops.asList()) {
            patterns += timetable.stops to ArrayList()
            patterns.lastIndex
        }
        patterns[index].second += trip
    }
    val routes = ArrayList<OfflineRoute>()
    for ((stops, patternTrips) in patterns) {
        val sorted = patternTrips.sortedWith(compareBy({ times[it].departures[0] }, { it }))
        val groups = ArrayList<MutableList<Int>>()
        for (trip in sorted) {
            val group = groups.firstOrNull { group ->
                val last = times[group.last()]
                val next = times[trip]
                last.departures.indices.all { last.departures[it] <= next.departures[it] && last.arrivals[it] <= next.arrivals[it] }
            }
            if (group != null) group += trip else groups += mutableListOf(trip)
        }
        for (group in groups) {
            val departures = IntArray(group.size * stops.size)
            val arrivals = IntArray(departures.size)
            val requestStops = BooleanArray(departures.size)
            group.forEachIndexed { row, trip ->
                times[trip].departures.copyInto(departures, row * stops.size)
                times[trip].arrivals.copyInto(arrivals, row * stops.size)
                times[trip].requestStops.copyInto(requestStops, row * stops.size)
            }
            routes += OfflineRoute(stops, group.toIntArray(), departures, arrivals, requestStops)
        }
    }
    val routesAtStop = Array(stopCount) { IntArrayList() }
    routes.forEachIndexed { route, it ->
        it.stops.forEachIndexed { position, stop ->
            routesAtStop[stop].add(route)
            routesAtStop[stop].add(position)
        }
    }
    return OfflineDay(dayStart, trips, routes, Array(stopCount) { routesAtStop[it].toArray() })
}

/** The stops within [maxWalkMinutes] of each other by [OfflineWalk], found through a grid of cells the walk limit wide. */
internal fun buildFootpaths(stops: List<OfflineStop>, maxWalkMinutes: Int): OfflineFootpaths {
    val limit = max(0, maxWalkMinutes) * 60
    val neighbors = Array(stops.size) { IntArray(0) }
    val seconds = Array(stops.size) { IntArray(0) }
    if (limit == 0) return OfflineFootpaths(0, neighbors, seconds)
    val maxMeters = limit * OfflineWalk.METERS_PER_SECOND
    val cellSize = maxMeters / 111_000.0
    fun cell(value: Double) = floor(value / cellSize).toInt()
    fun key(lat: Int, lon: Int) = (lat.toLong() shl 32) or (lon.toLong() and 0xffffffffL)
    val buckets = HashMap<Long, IntArrayList>()
    stops.forEachIndexed { index, stop -> buckets.getOrPut(key(cell(stop.lat), cell(stop.lon))) { IntArrayList() }.add(index) }
    stops.forEachIndexed { index, stop ->
        val latDelta = maxMeters / 111_000.0
        val lonDelta = maxMeters / max(1.0, 111_000.0 * cos(Math.toRadians(stop.lat)))
        val found = ArrayList<Long>()
        for (latCell in cell(stop.lat - latDelta)..cell(stop.lat + latDelta)) {
            for (lonCell in cell(stop.lon - lonDelta)..cell(stop.lon + lonDelta)) {
                val bucket = buckets[key(latCell, lonCell)] ?: continue
                for (i in 0 until bucket.size) {
                    val other = bucket[i]
                    val near = stops[other]
                    if (other == index || abs(near.lat - stop.lat) >= latDelta || abs(near.lon - stop.lon) >= lonDelta) continue
                    val walk = OfflineWalk.seconds(haversineMeters(stop.lat, stop.lon, near.lat, near.lon))
                    // Seconds, then the stop: sorting the packed values sorts by both.
                    if (walk <= limit) found += (walk.toLong() shl 32) or other.toLong()
                }
            }
        }
        found.sort()
        neighbors[index] = IntArray(found.size) { found[it].toInt() }
        seconds[index] = IntArray(found.size) { (found[it] shr 32).toInt() }
    }
    return OfflineFootpaths(limit, neighbors, seconds)
}

/** The `stop_times` arrival expression: databases built before arrival times were kept have none, like a NULL one. */
internal fun arrivalTimeColumn(query: TimetableQuery): String {
    val hasArrivals = query("PRAGMA table_info(stop_times)", emptyArray()).use { c ->
        val name = c.getColumnIndexOrThrow("name")
        generateSequence { if (c.moveToNext()) c.getString(name) else null }.any { it == "arrival_time" }
    }
    return if (hasArrivals) "COALESCE(st.arrival_time, st.departure_time)" else "st.departure_time"
}

/** Every stop, ordered as on iOS and the server so ties between equal journeys break the same way. */
internal fun loadStops(query: TimetableQuery): OfflineStops {
    val rowids = IntArrayList()
    val stops = ArrayList<OfflineStop>()
    query(
        "SELECT rowid, stop_id, feed, stop_name, stop_lat, stop_lon, platform_code, zone_id FROM base.stops ORDER BY stop_id, feed",
        emptyArray(),
    ).use { c ->
        while (c.moveToNext()) {
            if (c.isNull(1) || c.isNull(2) || c.isNull(3)) continue
            rowids.add(c.getInt(0))
            stops += OfflineStop(
                id = c.getString(1),
                feed = c.getString(2),
                name = c.getString(3),
                lat = c.getDouble(4),
                lon = c.getDouble(5),
                platform = if (c.isNull(6)) null else c.getString(6).takeIf { it.isNotBlank() },
                zone = if (c.isNull(7)) null else c.getString(7).takeIf { it.isNotBlank() && it != "-" },
            )
        }
    }
    val index = IntArray((0 until rowids.size).maxOfOrNull { rowids[it] }?.plus(1) ?: 0) { -1 }
    for (stop in 0 until rowids.size) index[rowids[stop]] = stop
    return OfflineStops(stops, index)
}

/**
 * The trips of [services] (service ids by feed) with their calls, as one service day starting at [dayStart]. Rows come
 * trip by trip in stop order (the `stop_times` primary key), so no ORDER BY sorts them; a trip that is not is sorted.
 */
internal fun loadDay(query: TimetableQuery, stops: OfflineStops, services: Map<String, Set<String>>, dayStart: Instant): OfflineDay {
    val arrival = arrivalTimeColumn(query)
    val trips = ArrayList<OfflineTrip>()
    val times = ArrayList<OfflineTripTimes>()
    // ponytail: one query per service id (a few dozen a day), not `IN (?, …)`, which SQLite before Android 11 caps at
    // 999 parameters.
    for (feed in TIMETABLE_FEEDS) {
        for (service in services[feed].orEmpty().sorted()) {
            val tripIndex = HashMap<Int, OfflineTrip>()
            query(
                """
                SELECT t.rowid, t.trip_id, t.trip_headsign, t.wheelchair_accessible, r.route_short_name, r.route_type
                FROM trips t JOIN base.routes r ON r.route_id = t.route_id AND r.feed = t.feed
                WHERE t.feed = ? AND t.service_id = ?
                """,
                arrayOf(feed, service),
            ).use { c ->
                while (c.moveToNext()) {
                    if (c.isNull(2) || c.isNull(4)) continue
                    tripIndex[c.getInt(0)] = OfflineTrip(
                        feed = feed,
                        tripId = c.getString(1),
                        line = c.getString(4),
                        routeType = c.getInt(5),
                        headsign = c.getString(2),
                        lowFloor = when (if (c.isNull(3)) null else c.getInt(3)) {
                            1 -> true
                            2 -> false
                            else -> null
                        },
                    )
                }
            }
            // A few hundred trips at a time: Android reads a result in 2 MB windows and runs the query again from its
            // start for each further one, which made a weekday's 216k calls of one service take seconds longer.
            for (chunk in tripIndex.keys.sorted().chunked(TRIPS_PER_QUERY)) query(
                """
                SELECT t.rowid, s.rowid, st.departure_time, $arrival, st.stop_sequence,
                    st.pickup_type = 3 OR st.drop_off_type = 3
                FROM trips t
                JOIN stop_times st ON st.trip_id = t.trip_id AND st.feed = t.feed
                JOIN base.stops s ON s.stop_id = st.stop_id AND s.feed = st.feed
                WHERE t.feed = ? AND t.service_id = ? AND t.rowid BETWEEN ? AND ?
                """,
                arrayOf<Any>(feed, service, chunk.first(), chunk.last()),
            ).use { c ->
                var current = -1
                val calls = TripCalls()
                fun flush() {
                    val trip = tripIndex[current] ?: return
                    if (calls.size == 0) return
                    trips += trip
                    times += calls.toTimes()
                }
                while (c.moveToNext()) {
                    val trip = c.getInt(0)
                    if (trip != current) {
                        flush()
                        calls.clear()
                        current = trip
                    }
                    val stop = c.getInt(1).let { if (it < stops.indexByRowid.size) stops.indexByRowid[it] else -1 }
                    if (stop < 0) continue
                    calls.add(stop, c.getInt(2), c.getInt(3), c.getInt(4), c.getInt(5) == 1)
                }
                flush()
            }
        }
    }
    return buildDay(dayStart, stops.stops.size, trips, times)
}

/** The calls of the trip being read. */
private class TripCalls {
    private val stops = IntArrayList()
    private val departures = IntArrayList()
    private val arrivals = IntArrayList()
    private val sequences = IntArrayList()
    private val requests = IntArrayList()
    val size get() = stops.size

    fun add(stop: Int, departure: Int, arrival: Int, sequence: Int, request: Boolean) {
        stops.add(stop)
        departures.add(departure)
        arrivals.add(arrival)
        sequences.add(sequence)
        requests.add(if (request) 1 else 0)
    }

    fun clear() {
        stops.clear()
        departures.clear()
        arrivals.clear()
        sequences.clear()
        requests.clear()
    }

    fun toTimes(): OfflineTripTimes {
        val inOrder = (1 until size).all { sequences[it - 1] < sequences[it] }
        val order = if (inOrder) IntArray(size) { it } else (0 until size).sortedBy { sequences[it] }.toIntArray()
        return OfflineTripTimes(
            IntArray(size) { stops[order[it]] },
            IntArray(size) { departures[order[it]] },
            IntArray(size) { arrivals[order[it]] },
            BooleanArray(size) { requests[order[it]] == 1 },
        )
    }
}

/** A growable list of ints without boxing. */
internal class IntArrayList {
    private var values = IntArray(8)
    var size = 0
        private set

    operator fun get(index: Int) = values[index]

    fun add(value: Int) {
        if (size == values.size) values = values.copyOf(size * 2)
        values[size++] = value
    }

    fun clear() {
        size = 0
    }

    fun isEmpty() = size == 0

    fun toArray(): IntArray = values.copyOf(size)
}
