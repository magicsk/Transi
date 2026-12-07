package eu.magicsk.transi.timetable

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/** The anchor of an endpoint at the trip's start or end place rather than at a stop. */
internal const val POINT_ORIGIN = -1
internal const val POINT_DESTINATION = -2

/** A stop a journey can start or end at, [walk] seconds from [anchor]: the stop it is named after, or a POINT_*. */
internal data class Endpoint(val stop: Int, val walk: Int, val anchor: Int)

/** A ride on one trip of a route: its [trip] row, from its [board]th to its [alight]th stop. */
internal data class Ride(val route: Int, val trip: Int, val board: Int, val alight: Int)

internal sealed interface Leg {
    /** From [from] to [to] (stop indexes or POINT_*), in service-day seconds. */
    data class Walk(val from: Int, val to: Int, val start: Int, val end: Int) : Leg

    data class OnTrip(val ride: Ride) : Leg
}

/** The named stops (no walk) and every stop within walking distance of one, with its shortest walk; by stop. */
internal fun namedEndpoints(named: Collection<Int>, footpaths: OfflineFootpaths): List<Endpoint> {
    val byStop = HashMap<Int, Endpoint>()
    val sorted = named.sorted()
    for (stop in sorted) byStop[stop] = Endpoint(stop, 0, stop)
    for (anchor in sorted) {
        val stops = footpaths.stops[anchor]
        for (i in stops.indices) {
            val seconds = footpaths.seconds[anchor][i]
            if (seconds < (byStop[stops[i]]?.walk ?: Int.MAX_VALUE)) byStop[stops[i]] = Endpoint(stops[i], seconds, anchor)
        }
    }
    return byStop.values.sortedBy { it.stop }
}

/** The stops within [limitSeconds]' walk of a place, by [OfflineWalk], with [anchor] (a POINT_*); by stop. */
internal fun pointEndpoints(stops: List<OfflineStop>, lat: Double, lon: Double, limitSeconds: Int, anchor: Int): List<Endpoint> {
    if (limitSeconds <= 0) return emptyList()
    // A box a little wider than the walk, so the walk time decides: seconds round down, and a degree of latitude is
    // over 111 km.
    val maxMeters = (limitSeconds + 1) * OfflineWalk.METERS_PER_SECOND
    val latDelta = maxMeters / 110_000.0
    val lonDelta = maxMeters / max(1.0, 110_000.0 * cos(Math.toRadians(lat)))
    // ponytail: checks every stop (2.6k); a grid like buildFootpaths' if the stops grow by orders of magnitude.
    return stops.indices.mapNotNull { index ->
        val stop = stops[index]
        if (abs(stop.lat - lat) > latDelta || abs(stop.lon - lon) > lonDelta) return@mapNotNull null
        val seconds = OfflineWalk.seconds(haversineMeters(lat, lon, stop.lat, stop.lon))
        if (seconds <= limitSeconds) Endpoint(index, seconds, anchor) else null
    }
}

/**
 * Range RAPTOR (Delling, Pajor, Werneck: "Round-Based Public Transit Routing", 2012) over one service day, a port of
 * the iOS OfflineTimetableRouter. Every departure from the origin inside the requested range is searched, latest
 * first, reusing the labels of the later departures, so each run only explores what leaving earlier improves. Round k
 * holds the earliest arrival at each stop with at most k rides; the result is the Pareto set over later departure,
 * earlier arrival and fewer rides. [minChangeSeconds] are spared at every change, after the walk when there is one.
 */
internal class OfflineTimetableRouter(
    private val stopCount: Int,
    private val day: OfflineDay,
    private val footpaths: OfflineFootpaths,
    private val minChangeSeconds: Int,
) {
    /**
     * Journeys from [origins] to [destinations] that leave inside [departures] and, when given, arrive by
     * [latestArrival] (service-day seconds) and take less than [maxDuration] seconds. A journey leaves as late as it
     * can: its departure is the first boarding minus the walk to it.
     */
    suspend fun route(
        origins: List<Endpoint>,
        destinations: List<Endpoint>,
        departures: IntRange,
        latestArrival: Int?,
        maxTransfers: Int,
        maxDuration: Int? = null,
    ): List<List<Leg>> {
        if (origins.isEmpty() || destinations.isEmpty()) return emptyList()
        val search = Search(
            origins, destinations, max(0, maxTransfers) + 1, latestArrival ?: (UNREACHED - 1), maxDuration ?: UNREACHED,
        )
        val context = currentCoroutineContext()
        val journeys = ArrayList<List<Leg>>()
        for (departure in departureTimes(origins, departures)) {
            context.ensureActive()
            // A journey that boards later than this run's departure leaves after the range: it is the next page's.
            for (legs in search.run(departure)) if (departure(legs) <= departures.last) journeys += legs
        }
        return journeys
    }

    /** When the journey leaves: its first walk, or its first boarding. */
    fun departure(legs: List<Leg>): Int = when (val first = legs.first()) {
        is Leg.Walk -> first.start
        is Leg.OnTrip -> day.routes[first.ride.route].let { it.departures[first.ride.trip * it.stops.size + first.ride.board] }
    }

    /** Every time a rider can leave to board some trip at an origin, inside the range, latest first. */
    private fun departureTimes(origins: List<Endpoint>, range: IntRange): IntArray {
        val times = HashSet<Int>()
        for (origin in origins) {
            val earliest = range.first + origin.walk
            val latest = range.last + origin.walk
            val at = day.routesAtStop[origin.stop]
            for (i in at.indices step 2) {
                val route = day.routes[at[i]]
                val position = at[i + 1]
                val stopCount = route.stops.size
                if (position >= stopCount - 1) continue
                var row = firstTrip(route, position, earliest, route.trips.size)
                while (row < route.trips.size && route.departures[row * stopCount + position] <= latest) {
                    times += route.departures[row * stopCount + position] - origin.walk
                    row++
                }
            }
        }
        return times.toIntArray().apply { sort() }.reversedArray()
    }

    /** The rRAPTOR labels of one query; [run] is called with ever earlier departures. */
    private inner class Search(
        private val origins: List<Endpoint>,
        private val destinations: List<Endpoint>,
        private val rounds: Int,
        latestArrival: Int,
        /** A journey must arrive less than this long after the run's departure, which is no later than its own. */
        private val maxDuration: Int,
    ) {
        private val routes = day.routes
        /** Arrivals at the destination must be earlier than this. */
        private val arrivalBound = latestArrival + 1
        private val originIndex = IntArray(stopCount) { -1 }.also { index -> origins.forEachIndexed { i, it -> index[it.stop] = i } }
        /** Walk from each stop to the destination, or -1. */
        private val egress = IntArray(stopCount) { -1 }
        /** Index into [destinations] of each stop, or -1. */
        private val destinationIndex = IntArray(stopCount) { -1 }

        init {
            destinations.forEachIndexed { index, destination ->
                egress[destination.stop] = destination.walk
                destinationIndex[destination.stop] = index
            }
        }

        // Indexed `round * stopCount + stop`; round k never arrives later than round k - 1.
        private val arrival = IntArray((rounds + 1) * stopCount) { UNREACHED }
        private val kind = ByteArray(arrival.size)
        /** The ride of a RIDE label, or the ride before the walk of a WALK label, which keeps the path intact. */
        private val labelRoute = IntArray(arrival.size)
        private val labelTrip = IntArray(arrival.size)
        private val labelBoard = IntArray(arrival.size)
        private val labelAlight = IntArray(arrival.size)
        /** Where a WALK label's walk started. */
        private val labelFrom = IntArray(arrival.size)

        /**
         * The earliest ride arrival at each destination stop by round, indexed `round * destinations.size + destination`.
         * Kept apart from the labels, which a walk to the stop can replace although the ride still ends with the final walk.
         */
        private val finalArrival = IntArray((rounds + 1) * destinations.size) { UNREACHED }
        private val finalRide = arrayOfNulls<Ride>(finalArrival.size)
        /** Best arrival at the destination with at most k rides after the previous run, by round. */
        private val bestByRound = IntArray(rounds + 1) { latestArrival + 1 }
        private val isMarked = BooleanArray(stopCount)
        private val wasMarked = BooleanArray(stopCount)
        /** Earliest marked position per route, -1 when the route is not queued. */
        private val routeStart = IntArray(routes.size) { -1 }

        private var bestArrival = UNREACHED
        private var bestDestination = -1
        private var bestByRide = false

        /** One RAPTOR run leaving at [departure]: every journey improving the arrival for its rides over later departures. */
        fun run(departure: Int): List<List<Leg>> {
            var marked = IntArrayList()
            for (origin in origins) {
                val index = origin.stop
                if (improve(index, departure + origin.walk)) {
                    kind[index] = ORIGIN
                    mark(origin.stop, marked)
                }
            }
            val runBound = min(arrivalBound, departure + maxDuration)
            var bound = runBound
            for (round in 1..rounds) {
                if (marked.isEmpty()) break
                findBest(round)
                bound = min(bound, bestArrival)
                for (i in 0 until marked.size) {
                    val stop = marked[i]
                    isMarked[stop] = false
                    wasMarked[stop] = true
                    val at = day.routesAtStop[stop]
                    for (j in at.indices step 2) {
                        if (routeStart[at[j]] < 0 || at[j + 1] < routeStart[at[j]]) routeStart[at[j]] = at[j + 1]
                    }
                }
                val boardable = marked
                marked = IntArrayList()
                for (i in 0 until boardable.size) {
                    val at = day.routesAtStop[boardable[i]]
                    for (j in at.indices step 2) if (routeStart[at[j]] >= 0) bound = scan(at[j], round, bound, marked)
                }
                for (i in 0 until boardable.size) wasMarked[boardable[i]] = false
                bound = walk(round, bound, marked)
            }
            for (i in 0 until marked.size) isMarked[marked[i]] = false

            val journeys = ArrayList<List<Leg>>()
            var fewerRides = runBound
            for (round in 1..rounds) {
                findBest(round)
                if (bestArrival < fewerRides && bestArrival < bestByRound[round]) {
                    journeys += legs(round, bestDestination, bestByRide)
                }
                fewerRides = min(fewerRides, bestArrival)
                bestByRound[round] = fewerRides
            }
            return journeys
        }

        /** Rides the route from its earliest marked stop; returns the new bound. */
        private fun scan(routeIndex: Int, round: Int, currentBound: Int, marked: IntArrayList): Int {
            var bound = currentBound
            val route = routes[routeIndex]
            val stops = route.stops
            val count = stops.size
            val start = routeStart[routeIndex]
            routeStart[routeIndex] = -1
            var trip = -1
            var board = 0
            for (position in start until count) {
                val stop = stops[position]
                if (trip >= 0) {
                    val time = route.arrivals[trip * count + position]
                    if (time < bound) {
                        val index = round * stopCount + stop
                        if (improve(index, time)) {
                            setRide(index, RIDE, routeIndex, trip, board, position)
                            mark(stop, marked)
                        }
                        // A ride to a stop the rider could walk to from the origin by then is no journey.
                        val destination = destinationIndex[stop]
                        if (destination >= 0) {
                            val final = round * destinations.size + destination
                            if (time < arrival[stop] && time < finalArrival[final]) {
                                finalArrival[final] = time
                                finalRide[final] = Ride(routeIndex, trip, board, position)
                                bound = min(bound, time + egress[stop])
                            }
                        }
                    }
                }
                if (position >= count - 1 || !wasMarked[stop]) continue
                val ready = readyTime(round - 1, stop)
                if (trip >= 0 && route.departures[trip * count + position] < ready) continue
                val end = if (trip >= 0) trip else route.trips.size
                val earlier = firstTrip(route, position, ready, end)
                if (earlier < end) {
                    trip = earlier
                    board = position
                }
            }
            return bound
        }

        /**
         * One walk from every stop a ride reached this round. Walks only follow rides, so a journey never walks twice in
         * a row and the walk to the destination comes from the ride too. Returns the new bound.
         */
        private fun walk(round: Int, currentBound: Int, marked: IntArrayList): Int {
            var bound = currentBound
            // The sources first: walks below change the labels and add to `marked`.
            val sources = IntArrayList()
            for (i in 0 until marked.size) if (kind[round * stopCount + marked[i]] == RIDE) sources.add(marked[i])
            val sourceLabels = IntArray(sources.size * 5)
            for (i in 0 until sources.size) {
                val index = round * stopCount + sources[i]
                sourceLabels[i * 5] = arrival[index]
                sourceLabels[i * 5 + 1] = labelRoute[index]
                sourceLabels[i * 5 + 2] = labelTrip[index]
                sourceLabels[i * 5 + 3] = labelBoard[index]
                sourceLabels[i * 5 + 4] = labelAlight[index]
            }
            for (i in 0 until sources.size) {
                val source = sources[i]
                val neighbors = footpaths.stops[source]
                val seconds = footpaths.seconds[source]
                for (j in neighbors.indices) {
                    val time = sourceLabels[i * 5] + seconds[j]
                    if (time >= bound) break
                    val stop = neighbors[j]
                    val index = round * stopCount + stop
                    if (improve(index, time)) {
                        setRide(
                            index, WALK, sourceLabels[i * 5 + 1], sourceLabels[i * 5 + 2], sourceLabels[i * 5 + 3],
                            sourceLabels[i * 5 + 4],
                        )
                        labelFrom[index] = source
                        mark(stop, marked)
                        if (egress[stop] == 0) bound = min(bound, time)
                    }
                }
            }
            return bound
        }

        /** Sets the arrival if it is earlier, and carries it to the rounds above that arrive later. */
        private fun improve(index: Int, time: Int): Boolean {
            if (time >= arrival[index]) return false
            arrival[index] = time
            var above = index + stopCount
            while (above < arrival.size && time < arrival[above]) {
                arrival[above] = time
                kind[above] = INHERITED
                above += stopCount
            }
            return true
        }

        private fun setRide(index: Int, label: Byte, route: Int, trip: Int, board: Int, alight: Int) {
            kind[index] = label
            labelRoute[index] = route
            labelTrip[index] = trip
            labelBoard[index] = board
            labelAlight[index] = alight
        }

        private fun rideAt(index: Int) = Ride(labelRoute[index], labelTrip[index], labelBoard[index], labelAlight[index])

        private fun mark(stop: Int, marked: IntArrayList) {
            if (!isMarked[stop]) {
                isMarked[stop] = true
                marked.add(stop)
            }
        }

        /** The kind of label that set this round's arrival, looking through inherited ones. */
        private fun source(round: Int, stop: Int): Byte {
            var r = round
            while (r > 0 && kind[r * stopCount + stop] == INHERITED) r--
            return kind[r * stopCount + stop]
        }

        /** When a rider at the stop can board: after the time to change, unless they start there. */
        private fun readyTime(round: Int, stop: Int): Int {
            val time = arrival[round * stopCount + stop]
            return if (source(round, stop) == ORIGIN) time else time + minChangeSeconds
        }

        /**
         * The earliest arrival at the destination in this round: a ride to a destination stop and its walk to the
         * destination, or a walk that ends at a named stop. Arrivals without a ride do not count, nor a walk that would
         * need a second walk to reach the destination.
         */
        private fun findBest(round: Int) {
            bestArrival = UNREACHED
            bestDestination = -1
            bestByRide = false
            destinations.forEachIndexed { index, destination ->
                val byRide = finalArrival[round * destinations.size + index] + destination.walk
                if (byRide < bestArrival) {
                    bestArrival = byRide
                    bestDestination = index
                    bestByRide = true
                }
                val time = arrival[round * stopCount + destination.stop]
                if (destination.walk == 0 && time < bestArrival && source(round, destination.stop) == WALK) {
                    bestArrival = time
                    bestDestination = index
                    bestByRide = false
                }
            }
        }

        private fun legs(fromRound: Int, destinationIndex: Int, byRide: Boolean): List<Leg> {
            val reversed = ArrayList<Leg>()
            var round = fromRound
            val destination = destinations[destinationIndex]
            var stop = destination.stop
            val final = round * destinations.size + destinationIndex
            val ride = if (byRide) finalRide[final] else null
            if (ride != null) {
                val time = finalArrival[final]
                if (destination.walk > 0) reversed += Leg.Walk(stop, destination.anchor, time, time + destination.walk)
                reversed += Leg.OnTrip(ride)
                stop = routes[ride.route].stops[ride.board]
                round--
            }
            while (round >= 0) {
                val index = round * stopCount + stop
                when (kind[index]) {
                    INHERITED -> round--
                    RIDE -> {
                        val onTrip = rideAt(index)
                        reversed += Leg.OnTrip(onTrip)
                        stop = routes[onTrip.route].stops[onTrip.board]
                        round--
                    }
                    WALK -> {
                        val before = rideAt(index)
                        val route = routes[before.route]
                        val alighted = route.arrivals[before.trip * route.stops.size + before.alight]
                        reversed += Leg.Walk(labelFrom[index], stop, alighted, arrival[index])
                        reversed += Leg.OnTrip(before)
                        stop = route.stops[before.board]
                        round--
                    }
                    ORIGIN -> {
                        // Leave as late as possible: walk so as to reach the first trip as it departs.
                        val origin = origins[originIndex[stop]]
                        val first = reversed.lastOrNull()
                        if (origin.walk > 0 && first is Leg.OnTrip) {
                            val route = routes[first.ride.route]
                            val boards = route.departures[first.ride.trip * route.stops.size + first.ride.board]
                            reversed += Leg.Walk(origin.anchor, stop, boards - origin.walk, boards)
                        }
                        return reversed.asReversed()
                    }
                    else -> return reversed.asReversed()
                }
            }
            return reversed.asReversed()
        }
    }

    private companion object {
        const val UNREACHED = Int.MAX_VALUE / 2

        // Label kinds: how a stop's arrival in one round was reached; 0 is unreached.
        const val ORIGIN: Byte = 1
        /** The same arrival as with one ride fewer. */
        const val INHERITED: Byte = 2
        const val RIDE: Byte = 3
        /** Walked from where the ride alighted. */
        const val WALK: Byte = 4
    }
}

/** The first trip row below [end] that leaves [position] at or after [time], or [end] when none does. */
private fun firstTrip(route: OfflineRoute, position: Int, time: Int, end: Int): Int {
    val count = route.stops.size
    var low = 0
    var high = end
    while (low < high) {
        val mid = (low + high) ushr 1
        if (route.departures[mid * count + position] < time) low = mid + 1 else high = mid
    }
    return low
}
