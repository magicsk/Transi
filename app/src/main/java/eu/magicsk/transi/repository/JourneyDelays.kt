package eu.magicsk.transi.repository

import eu.magicsk.transi.data.models.Journey
import eu.magicsk.transi.data.models.LiveBoardStop
import eu.magicsk.transi.data.models.Part
import eu.magicsk.transi.data.models.expected
import eu.magicsk.transi.data.models.liveBoardStop
import eu.magicsk.transi.data.models.liveConnection
import eu.magicsk.transi.data.models.liveDelaySeconds
import eu.magicsk.transi.data.remote.responses.Stop
import kotlinx.coroutines.CoroutineScope
import java.time.Instant

private const val MAX_BOARDS = 3
private const val DUE_SECONDS = 3600L

/**
 * The journeys' first rides that a live board shows now, soonest first: leaving within the hour and not gone yet, by the
 * delay [known] so far (seconds, by journey id).
 */
fun dueRides(journeys: List<Journey>, now: Instant, known: Map<String, Int?>): List<Pair<Journey, Part>> =
    journeys.mapNotNull { journey ->
        val ride = journey.parts.firstOrNull { !it.isWalk } ?: return@mapNotNull null
        val due = ride.startDeparture <= now.plusSeconds(DUE_SECONDS) && ride.startDeparture.expected(known[journey.id]) >= now
        if (due) journey to ride else null
    }.sortedBy { it.second.startDeparture }

/**
 * The live delays of the journeys' first vehicles leaving within the hour, from one departure board per boarding stop of
 * the soonest ones, at most [MAX_BOARDS] (iOS DepartureDelays). [onChange] gets them in seconds by journey id, null while
 * unknown; a journey stays once followed, so its row keeps the delay's place. Call [update] every minute while shown,
 * and [close] when not. Main thread only, like the boards in [scope].
 */
class JourneyDelays(
    private val repository: DataRepository,
    private val idsbk: IdsbkSession,
    private val scope: CoroutineScope,
    private val onChange: (Map<String, Int?>) -> Unit,
) {
    var seconds: Map<String, Int?> = emptyMap()
        private set
    private var journeys = emptyList<Journey>()
    private var stops = emptyList<Stop>()
    private val followed = mutableMapOf<String, Pair<Part, LiveBoardStop>>()
    private val boards = mutableMapOf<Int, LiveBoard>()

    /** Follows these journeys only, until the next call; none closes the boards. */
    fun follow(journeys: List<Journey>, stops: List<Stop>) {
        if (journeys == this.journeys && stops === this.stops) return
        this.journeys = journeys
        this.stops = stops
        update()
    }

    fun update(now: Instant = Instant.now()) {
        val ids = journeys.map { it.id }.toSet()
        followed.keys.retainAll(ids)
        val boardStops = mutableListOf<Stop>()
        for ((journey, ride) in dueRides(journeys, now, seconds)) {
            // Null while the stops list is still loading; the next update tries again.
            val target = followed[journey.id]?.second ?: ride.liveBoardStop(stops) ?: continue
            if (boardStops.none { it.id == target.stop.id }) {
                if (boardStops.size >= MAX_BOARDS) continue
                boardStops += target.stop
            }
            followed[journey.id] = ride to target
        }
        val stopIds = boardStops.map { it.id }.toSet()
        boards.keys.filter { it !in stopIds }.forEach { boards.remove(it)?.close() }
        boardStops.filter { it.id !in boards }.forEach { stop ->
            boards[stop.id] = LiveBoard(repository, idsbk, scope).apply {
                onDepartures = { read() }
                setStop(stop)
                connect()
            }
        }
        read()
    }

    fun close() {
        boards.values.forEach(LiveBoard::close)
        boards.clear()
        journeys = emptyList()
        read()
    }

    private fun read() {
        val next = seconds.filterKeys { it in followed }.toMutableMap()
        for ((id, followedRide) in followed) {
            val (ride, target) = followedRide
            val board = boards[target.stop.id]
            when {
                board == null -> next[id] = null
                // Keeps the last delay while the board loads again after a dropped connection.
                board.hasWholeBoard(target.platform ?: -1) ->
                    next[id] = ride.liveConnection(board.departures, target.platform, target.scheduled)?.liveDelaySeconds
                id !in next -> next[id] = null
            }
        }
        // Not on every board update, which would redraw the list.
        if (next != seconds) {
            seconds = next
            onChange(next)
        }
    }
}
