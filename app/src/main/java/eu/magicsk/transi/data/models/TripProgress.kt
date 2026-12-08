package eu.magicsk.transi.data.models

import android.content.Context
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import com.google.gson.Gson
import eu.magicsk.transi.R
import eu.magicsk.transi.data.remote.responses.Stop
import eu.magicsk.transi.data.remote.responses.idsbk.StopGps
import eu.magicsk.transi.util.clock
import eu.magicsk.transi.util.gps
import java.time.Duration
import java.time.Instant
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

// The followed trip's step by step guidance (iOS TripProgress.swift), pure so the JVM tests replay it.

/** A text from the string resources with its arguments (strings, numbers or texts), resolved on screen. */
sealed interface TripText {
    data class Res(@StringRes val id: Int, val args: List<Any> = emptyList()) : TripText
    data class Plural(@PluralsRes val id: Int, val count: Int) : TripText
    data class Raw(val text: String) : TripText
}

private fun text(@StringRes id: Int, vararg args: Any): TripText = TripText.Res(id, args.toList())

fun TripText.resolve(context: Context): String = when (this) {
    is TripText.Res -> if (args.isEmpty()) context.getString(id)
    else context.getString(id, *args.map { if (it is TripText) it.resolve(context) else it }.toTypedArray())
    is TripText.Plural -> context.resources.getQuantityString(id, count, count)
    is TripText.Raw -> text
}

/** Where the traveller is on a journey at a moment, from the leg stop times and the vehicles' delays. */
sealed interface TripPhase {
    /** Waiting for the first vehicle; its part index. */
    data class Board(val part: Int) : TripPhase

    /** On the vehicle of this part. */
    data class Ride(val part: Int) : TripPhase

    /** Between vehicles; the part index of the next one. */
    data class Change(val part: Int) : TripPhase

    /** Walking to the destination after the last vehicle; the part index of the walk. */
    data class Walk(val part: Int) : TripPhase

    data object Arrived : TripPhase

    /** Whether the trip has got past part [index]: on or waiting for a later vehicle, or done riding. */
    fun isPast(index: Int): Boolean = when (this) {
        is Board -> part > index
        is Ride -> part > index
        is Change -> part > index
        is Walk, Arrived -> true
    }
}

data class TripProgress(
    val phase: TripPhase,
    /** While riding, the index in [Part.legStops] of the next stop the vehicle reaches. */
    val nextStop: Int? = null,
    /** Stops left to the alighting stop; null when the leg's stop list did not load. */
    val stopsLeft: Int? = null,
    /** How far the ride has got, 0…1. */
    val fraction: Double? = null,
)

/** A leg stop whose live board the followed trip watches. */
data class TripTrackerTarget(val part: Int, val stop: Int)

/** A trip alert; [key] makes it fire once per step. */
data class TripAlert(val key: String, val title: TripText, val body: TripText)

/**
 * The traveller's location, good to within [accuracy] metres; [speed] in metres per second and [course] in degrees
 * clockwise from north, null when unknown. [time] is when it was measured: it updates every 50 m, so its age is how long
 * the traveller stayed within that; an unknown time counts as long ago.
 */
data class TripFix(
    val gps: StopGps,
    val accuracy: Double,
    val speed: Double? = null,
    val course: Double? = null,
    val time: Instant = Instant.EPOCH,
) {
    /**
     * Within 150 m of the stop at [stop] (a station's position may lie that far from its platform), give or take the
     * accuracy. A fix stays until the traveller moves 50 m, so an old one there still has them there.
     */
    fun isAt(stop: StopGps?): Boolean = stop?.let { gps.distance(it) <= 150 + accuracy } ?: false

    /**
     * Moving along [place]'s line its way, faster than anyone walks. At that speed a fix comes every 50 m, so one older
     * than 30 s means they stopped.
     */
    fun moves(place: RidePlacement, now: Instant): Boolean =
        place.onLine && seconds(time, now) <= 30 && (speed ?: 0.0) >= 3 && place.heads(course)

    /** Moving along [part]'s line from its boarding stop on, as on its vehicle. */
    fun moves(part: Part, now: Instant): Boolean = part.placement(this, 0.0)?.let { moves(it, now) } ?: false
}

/** Walking pace over the straight line to a stop, slower than on foot to cover the streets' detours. */
const val TRIP_WALK_METERS_PER_SECOND = 1.0

/** A ride the traveller is not on or may not be on, and the other connections found for it. */
data class TripMissed(
    val part: Int,
    /** They rode it for a while, so they got off or the vehicle left its route. */
    val boarded: Boolean,
    val kind: Kind = Kind.MISSED,
    /**
     * The ride arriving at the change to [part], whose alighting stop the other connections leave from at [at], its
     * expected arrival; null for from where the traveller is, now.
     */
    val arriving: Int? = null,
    val at: Instant? = null,
    /** Null while the search runs. */
    val alternatives: TripAlternatives? = null,
    /** Asked about because the change to it may not have worked out, not because of the location. */
    val byChange: Boolean = false,
) {
    /**
     * Whether the connections found for [earlier] answer this ride too: the same ride from the same change stop, its
     * arrival no earlier. A later arrival only rules out those leaving before it, which [alternatives] drops.
     */
    fun canReuse(earlier: TripMissed): Boolean =
        part == earlier.part && arriving == earlier.arriving && (at ?: Instant.MIN) >= (earlier.at ?: Instant.MIN)

    enum class Kind {
        /** Not on it, by their answer or the live data, so the trip offers the other connections instead of its steps. */
        MISSED,

        /** The location or a passed tight change suggests they are not on it, so the trip asks. */
        SUSPECTED,

        /**
         * Live delays make the change to it impossible, or it left while the traveller still rides to the change: the steps
         * stay, and the other connections come with them.
         */
        UNREACHABLE,
    }
}

/** Other connections to the destination after a missed ride. */
data class TripAlternatives(
    /** On the same lines as the rest of the trip: the next vehicles. */
    val sameRoute: List<Journey> = emptyList(),
    /** The rest, the earliest arrival first. */
    val others: List<Journey> = emptyList(),
) {
    val isEmpty get() = sameRoute.isEmpty() && others.isEmpty()

    /** Whether one rides: walking the whole way never leaves, so it alone is no reason to stop searching. */
    val hasRide get() = (sameRoute + others).any { journey -> journey.parts.any { !it.isWalk } }

    /** The earliest arrival. */
    val best get() = (sameRoute + others).minByOrNull { it.expectedArrival }
}

/** [MISSED]: the traveller is not on a ride, and the step offers the soonest other connection; [QUESTION]: the trip suspects so, and asks. */
enum class TripStep { BOARD, RIDE, CHANGE, WALK, ARRIVED, MISSED, QUESTION }

enum class TripWarning(@StringRes val text: Int) {
    TIGHT_CHANGE(R.string.trip_warning_tight),
    LIKELY_MISSED_CHANGE(R.string.trip_warning_missed),

    /** The walk to the next vehicle takes longer than it has left. */
    MAY_MISS(R.string.trip_warning_may_miss),
}

/** What the trip notification and the trip detail show for the current step (iOS TripActivityAttributes.ContentState). */
data class TripState(
    val step: TripStep,
    /** The line to board, ride or change to; null for walks and the arrival. */
    val line: String?,
    /** "Board at Hronská", "Get off in 3 stops", "Walk to platform D", "Arrived", "Missed 39", "Still on the 39?". */
    val title: TripText,
    /**
     * "Platform A · in 4 min", "Hlavná stanica, platform X", "350 m · 31 leaves in 6 min", "Take 83 at 14:49 from Hronská C",
     * "Or take 83 at 14:49 from Hronská C".
     */
    val detail: TripText,
    /** When that vehicle leaves or arrives, delay included; the arrival for walks. */
    val time: Instant,
    /** Minutes late, negative when early; null without delay data. */
    val delay: Int? = null,
    /** How far the ride has got, 0…1; null outside rides. */
    val progress: Double? = null,
    /** The status bar chip: "4 min", "3 stops", "D · 6m". */
    val compact: TripText,
    /** The next change's spare time is short or gone. */
    val warning: TripWarning? = null,
    /** While boarding or changing, the stop the vehicle to board is at or left last on its live board. */
    val lastStop: String? = null,
    /** The soonest other connection while live delays make the next change impossible: "Take 83 at 14:49 from Hronská C". */
    val alternative: TripText? = null,
    /** Alerts already shown, so each one fires once per step, also after the trip is restored. */
    val alerted: Set<String> = emptySet(),
)

/**
 * The trip notification's text lines, [resolve]d: [alert]'s body or else the detail, [time] (the step's time and delay),
 * where the vehicle to board is, the warning, and the soonest other connection unless the first line already names it, as
 * the likely missed change's alert does.
 */
fun TripState.notificationLines(alert: TripAlert?, time: String, resolve: (TripText) -> String): List<String> {
    val first = resolve(alert?.body ?: detail)
    return listOfNotNull(
        first,
        time,
        lastStop?.let { resolve(TripText.Res(R.string.live_updates_last_stop, listOf(it))) },
        warning?.let { resolve(TripText.Res(it.text)) },
        alternative?.let(resolve)?.takeIf { it != first },
    )
}

/** One recomputation of the followed trip. */
data class TripUpdate(
    val progress: TripProgress,
    /** Includes [alert]'s key in its alerted keys. */
    val state: TripState,
    val alert: TripAlert?,
)

/** The followed trip as the screens show it. */
data class FollowedTrip(
    val journey: Journey,
    val progress: TripProgress?,
    val state: TripState,
    /** Seconds late by part index on the live boards. */
    val liveDelays: Map<Int, Int>,
    val missed: TripMissed?,
)

/** The delay in seconds while the vehicle reports live; timetable-only rows have none. */
val MHDTableData.liveDelaySeconds: Int? get() = if (type == "online") delay * 60 else null

/**
 * The searches for other connections for the ride the trip offers them for. What they found stays for that ride and
 * change stop, also while the trip offers nothing as a change's delays flip it between possible and not, and a search
 * starts at most every 2 minutes. Kept in memory only, like the iOS one.
 */
class TripAlternativeSearch {
    /** The ride the latest search was for, without its other connections, and when it started. */
    var ride: TripMissed? = null
        private set
    var startedAt: Instant? = null
        private set

    /** What the searches for [ride]'s change stop found; null until one answered. */
    var found: List<Journey>? = null
        private set

    /** The ride offered with the connections found for it, and whether to search again. */
    data class Offer(val missed: TripMissed, val search: Boolean)

    /**
     * [missed] with the connections found from its stop that leave after its arrival there or now, and whether to search
     * again: when no search was from that arrival or an earlier one (the arrival moved earlier, which keeps what was
     * found meanwhile) or nothing found is left to catch, and the last search started 2 minutes ago.
     */
    fun offer(missed: TripMissed, journey: Journey, now: Instant): Offer {
        ride?.let {
            if (it.part != missed.part || it.arriving != missed.arriving) {
                // Another ride or change stop.
                ride = null
                startedAt = null
                found = null
            }
        }
        val offered = missed.copy(alternatives = found?.let { journey.alternatives(it, missed.part, maxOf(now, missed.at ?: now)) })
        val answers = ride?.let(missed::canReuse) ?: false
        val due = startedAt?.let { seconds(it, now) >= 120 } ?: true
        return Offer(offered, due && (!answers || offered.alternatives?.hasRide != true))
    }

    fun start(missed: TripMissed, now: Instant) {
        ride = missed
        startedAt = now
    }

    /**
     * Takes in what the search for [missed] found, unless a later search replaced it; returns whether it did. Finding
     * nothing (a failed search does too) keeps what an earlier search found from the same stop.
     */
    fun receive(journeys: List<Journey>, missed: TripMissed): Boolean {
        if (missed != ride) return false
        found = journeys.ifEmpty { found ?: emptyList() }
        return true
    }
}

/**
 * What the live boards showed of a followed journey's vehicles, by part index. Saved with the journey, so a restored
 * trip keeps following the same vehicles from where they got to. Its methods change it in place, like the iOS struct's
 * mutating ones; every collection is replaced, so a [copy] keeps the state it was taken at. Every property has a default,
 * so Gson builds it through the no-argument constructor and a trip saved before a property existed restores with it
 * empty.
 */
data class TripLiveData(
    /** Seconds late. */
    var delays: Map<Int, Int> = emptyMap(),
    var busIDs: Map<Int, String> = emptyMap(),
    /** The last leg stop each vehicle left; none while the boards do not show where it is. */
    var passedStops: Map<Int, Int> = emptyMap(),
    /** When the followed vehicle was due to leave each board that listed it. */
    var listed: Map<TripTrackerTarget, Instant> = emptyMap(),
    /**
     * The last leg stop each vehicle left by the traveller's location while they ride it. It never moves the vehicle the
     * location is checked against, which comes from the boards and the timetable.
     */
    var located: Map<Int, Int> = emptyMap(),
    /** Rides the location showed the traveller on, past their boarding stop. */
    var boarded: Set<Int> = emptySet(),
    /** Since when the location has not shown the traveller on each ride. */
    var offRide: Map<Int, Instant> = emptyMap(),
    /** The ride the traveller is not on, so the trip offers other connections instead of its steps. */
    var missed: Int? = null,
    /** Rides the traveller kept following after the trip found them off or asked, which it no longer checks. */
    var kept: Set<Int> = emptySet(),
    /**
     * The furthest leg stop whose board dropped each vehicle once due. The board watched stays past it, though a later
     * board may show the vehicle had not left it yet.
     */
    var dropped: Map<Int, Int> = emptyMap(),
    /** Where each vehicle to board is while its boarding stop's board lists it live: the stop it is at or left last. */
    var lastStops: Map<Int, String> = emptyMap(),
    /** When the location last showed the traveller moving along each ride at vehicle speed. */
    var movedAt: Map<Int, Instant> = emptyMap(),
    /** The ride the traveller may not be on, which the trip asks about until they answer or the location shows them on it. */
    var suspected: Int? = null,
    /** [missed] left before the ride arriving at its change could get there, so its other connections leave from that ride's alighting stop. */
    var missedChange: Boolean = false,
    /** [suspected] came from a change that may not have worked out, not from the location. */
    var suspectedByChange: Boolean = false,
) {
    /** The last leg stop each vehicle left: on the boards, or by the location when that is further on. */
    val positions: Map<Int, Int>
        get() = (passedStops.keys + located.keys).associateWith { max(passedStops[it] ?: Int.MIN_VALUE, located[it] ?: Int.MIN_VALUE) }

    /**
     * One refresh of the trip: takes in [fix] against where the boards and the timetable had the vehicles a minute ago
     * (their whole-minute times and delays may run up to that far ahead) and the change at hand, then the ride the trip
     * offers other connections for, without them yet. A question about a ride that has ended there is dropped: its answer
     * no longer changes the steps, which go on with their alerts, and the next ride's location check finds the traveller
     * off it if they are elsewhere. Nothing comes after the last ride, so its question stays, and the location goes on
     * checking it as at its alighting stop while that question is open or its checks may still ask. A question nobody
     * answered by 10 minutes after the arrival takes the ride as missed: nothing showed them on it, and ending with
     * "Arrived" would claim they made it, while the missed step keeps the soonest other connection.
     */
    fun locate(fix: TripFix?, journey: Journey, now: Instant): TripMissed? {
        val delays = journey.delays(this.delays)
        var progress = journey.progress(now.minusSeconds(60), delays, passedStops)
        val last = journey.lastRide
        suspected?.takeIf { it != last && progress.phase.isPast(it) }?.let { asked ->
            suspected = null
            offRide = offRide - asked
        }
        if (last != null && progress.phase.isPast(last) && (suspected == last || checksLastRide(journey, now))) {
            progress = TripProgress(TripPhase.Ride(last), fraction = 1.0)
        }
        if (fix != null) receive(fix, journey, progress, now)
        receiveChanges(journey, fix, now)
        suspected?.takeIf { journey.lapsed(delays, now) }?.let { asked ->
            missed = asked
            suspected = null
            missedChange = false
        }
        return missedRide(journey, now)
    }

    /**
     * Whether the last ride's checks may still ask about it, after the trip got past it on paper: nothing showed the
     * traveller on it, and its vehicle without a live delay was due less than 5 minutes and 45 s ago (the checks wait 5
     * minutes for one that may only be late, then the location's 45 s off it), or the location has them off it.
     */
    fun checksLastRide(journey: Journey, now: Instant): Boolean {
        if (missed != null || suspected != null) return false
        val last = journey.lastRide ?: return false
        if (last in kept) return false
        if (offRide[last] != null) return true
        val part = journey.parts[last]
        if (delays[last] != null || last in boarded || movedAt[last] != null || located[last] == part.legStops.size - 1) return false
        return now < part.startDeparture.plusSeconds((journey.delays(delays)[last] ?: 0) + 345L)
    }

    /**
     * Whether the trip, arrived on paper, ends: at once, or 10 minutes after its arrival while it offers other connections
     * for a missed ride, its last ride's checks may still ask, or after a restore until a live board answers, as the
     * saved delays may be stale. Never while it asks, which [locate] takes as missed by then.
     */
    fun canEnd(journey: Journey, now: Instant, awaitsLiveData: Boolean): Boolean {
        if (suspected != null) return false
        val waits = awaitsLiveData || missed != null || checksLastRide(journey, now)
        return !waits || journey.lapsed(journey.delays(delays), now)
    }

    /**
     * Whether the saved fields changed since [before]. When they last moved with a ride changes on nearly every fix while
     * riding, and losing it on a restart only costs its 4-minute grace, so it alone is no reason to save.
     */
    fun needsSaving(before: TripLiveData): Boolean = copy(movedAt = before.movedAt) != before

    /**
     * Takes in the traveller's location while [progress], from the boards and the timetable, has them riding. Moving along
     * the vehicle's line at vehicle speed, they ride it however far behind they are. Otherwise they ride it on its line and
     * not more than a stop (or 500 m, between far stops) behind it, and on a ride they boarded until 4 minutes after they
     * last moved with it, as it may dwell or be stuck with them. The stop they are at counts as reached; near the alighting
     * stop (or, on the last ride, the destination) they got off there, and at the next ride's boarding stop or moving
     * along its line (now, or since it left) they changed to it. Otherwise for 45 s they may have missed it, once the
     * vehicle is that far ahead or they are off its line, and the trip asks. Without a live delay the vehicle may only be
     * late: it is asked about only by staying at the boarding stop or leaving the line, and not before 5 minutes after it
     * was due. A ride other than the last is not asked about once it has ended, as its question would be dropped a minute
     * later. Moving with the ride asked about, riding it past its boarding stop, or reaching its alighting stop or the next
     * ride's boarding stop answers that they follow the trip.
     */
    fun receive(fix: TripFix, journey: Journey, progress: TripProgress, now: Instant) {
        if (missed != null) return
        val index = (progress.phase as? TripPhase.Ride)?.part ?: return
        if (suspected.let { it != null && it != index }) return
        val part = journey.parts.getOrNull(index) ?: return
        val stops = part.legStops
        if (index in kept || located[index] == stops.size - 1) return
        val vehicle = (progress.fraction ?: 0.0) * (stops.size - 1)
        val place = part.placement(fix, vehicle) ?: return
        val isLive = delays[index] != null
        val behind = place.stop < vehicle - 1 || place.meters(vehicle) - place.along > 500
        val moving = fix.moves(place, now)
        if (moving) movedAt = movedAt + (index to fix.time)
        val wasBoarded = index in boarded
        val movedLately = movedAt[index]?.let { seconds(it, now) < 240 } ?: false
        val rides = place.onLine && (moving || !behind || !isLive && place.along >= 150 || wasBoarded && movedLately)
        val nextIndex = journey.upcomingChange(progress.phase)
        val next = nextIndex?.let(journey.parts::getOrNull)
        val alighted = (stops.last().gps?.let { fix.gps.distance(it) <= 300 + fix.accuracy } ?: false) ||
            next == null && fix.isAt(journey.parts.last().endStopGps)
        // Where the vehicle got to stays the boards' and the timetable's, as the next stop may lie beside its line.
        val waits = (next?.let { fix.isAt(it.legStops.firstOrNull()?.gps) || fix.moves(it, now) } ?: false) ||
            nextIndex?.let(movedAt::get) != null
        if (rides || alighted || waits) {
            offRide = offRide - index
            if (rides && place.along >= 150) boarded = boarded + index
            // A ride boarded before goes on by itself for a while, so only moving with it answers for it.
            if (suspected == index && (alighted || waits || moving || rides && place.along >= 150 && !wasBoarded)) suspected = null
            if (rides || alighted) {
                val next = if (rides) place.stops.indexOfFirst { it > place.along + 40 }.takeIf { it >= 0 } ?: stops.size else stops.size
                located = located + (index to max(located[index] ?: 0, next - 1))
            }
            return
        }
        if (!isLive && now < part.startDeparture.plusSeconds((part.delaySeconds ?: 0) + 300L)) return
        val since = offRide[index] ?: now
        offRide = offRide + (index to since)
        val ended = index != journey.lastRide && journey.progress(now, journey.delays(delays), passedStops).phase.isPast(index)
        if (Duration.between(since, now).seconds >= 45 && suspected == null && !ended) {
            suspected = index
            suspectedByChange = false
        }
    }

    /**
     * Takes in the leg's departure on [target]'s board, which only reports the vehicle followed (from [busIDs], or the
     * first one live; a regional row standing in for it names none), null while the board does not list it. A stop's
     * board lists a vehicle with the stop it left last (not this one) until it leaves this stop, then drops it. Some
     * boards drop it by the clock while it is still on the way, so the stop a board lists it at wins over that.
     */
    fun receive(connection: MHDTableData?, target: TripTrackerTarget, journey: Journey, now: Instant) {
        val index = target.part
        val stops = journey.parts.getOrNull(index)?.legStops.orEmpty()
        val delay = connection?.liveDelaySeconds
        if (connection != null && delay != null) {
            delays = delays + (index to delay)
            if (connection.busID != REGIONAL_BUS_ID) busIDs = busIDs + (index to connection.busID)
            listed = listed + (target to Instant.ofEpochMilli(connection.departureTime))
            if (target.stop == 0) {
                val name = connection.lastStopName.replace("Bratislava, ", "")
                lastStops = if (name.isEmpty() || name == "none") lastStops - index else lastStops + (index to name)
            }
            // A loop line passes a stop twice, so take the one nearest before this stop.
            val left = stops.indices.lastOrNull { it < target.stop && sameStop(stops[it].name, connection.lastStopName) }
            if (left != null) passedStops = passedStops + (index to left)
            return
        }
        if (target.stop == 0) lastStops = lastStops - index
        if (target.stop <= 0 || target.stop >= stops.size) return
        val vehicleDelay = (journey.delays(delays)[index] ?: 0).toLong()
        val due = listed[target]
        if (due != null) {
            // Dropped from the board: it left this stop, unless the board only reconnected before it was due.
            if (now >= due) {
                passedStops = passedStops + (index to max(passedStops[index] ?: target.stop, target.stop))
                dropped = dropped + (index to max(dropped[index] ?: target.stop, target.stop))
            }
        } else if (now >= stops[target.stop].time.plusSeconds(vehicleDelay + 180)) {
            // Never listed here and long past due (the board-matching tolerance): the vehicle went by unseen or the
            // boards stopped listing it. Count by the delayed timetable until a board lists it again.
            passedStops = passedStops - index
        }
    }

    /**
     * Takes in the change at hand once its next vehicle's departure passed (or its board's time, if later). By live data on
     * both vehicles, the next one leaving before the arriving one got to the change stop is missed, unless [fix] has them
     * at its boarding stop or moving along its line, or the location had them off the arriving ride at its alighting stop:
     * then either vehicle's delay was off, or they got off early and walked, so it is asked about instead. A likely missed
     * change short of that (the walk may be shorter than planned), or a tight one whose next vehicle is not live, is asked
     * about once the trip has them on the next vehicle, or past it when that is the last one, as nothing after it would
     * ask: at once when it is live, else 5 minutes after it was due, as the location check waits for a vehicle that may
     * only be late; never while [fix] has them at its boarding stop, where they may be boarding, or moving along its line,
     * and not once the location showed them moving with it or getting off.
     */
    fun receiveChanges(journey: Journey, fix: TripFix?, now: Instant) {
        if (missed != null) return
        val parts = journey.parts
        val delays = journey.delays(this.delays)
        val phase = journey.progress(now, delays).phase
        val buffers = journey.transferBuffers(delays)
        for (index in buffers.keys.sorted()) {
            val buffer = buffers.getValue(index)
            val onNext = phase == TripPhase.Ride(index) || index == journey.lastRide && phase.isPast(index)
            // Riding to the change, or on paper already on the next vehicle; not while asking about another ride.
            if (!buffer.isTight || index in kept || index in boarded || movedAt[index] != null ||
                located[index] == parts[index].legStops.size - 1 || suspected.let { it != null && it != index }
            ) continue
            val arriving = parts.subList(0, index).indexOfLast { !it.isWalk }.takeIf { it >= 0 } ?: continue
            if (phase != TripPhase.Ride(arriving) && !onNext) continue
            val departure = maxOf(
                parts[index].startDeparture.plusSeconds((delays[index] ?: 0).toLong()),
                listed[TripTrackerTarget(index, 0)] ?: Instant.MIN,
            )
            if (now < departure) continue
            val moving = fix != null && fix.moves(parts[index], now)
            // Once on its way with it, this change is no longer in doubt, though a later fix may not show it.
            if (moving && fix != null) movedAt = movedAt + (index to fix.time)
            val onIt = moving || fix?.isAt(parts[index].legStops.firstOrNull()?.gps) == true
            val gotOff = located[arriving] == parts[arriving].legStops.size - 1
            val isLive = this.delays[index] != null
            val arrival = parts[arriving].endArrival.plusSeconds((delays[arriving] ?: 0).toLong())
            if (isLive && this.delays[arriving] != null && departure < arrival && !onIt && !gotOff) {
                missed = index
                missedChange = true
                suspected = null
                return
            }
            if (suspected == null && onNext && now >= departure.plusSeconds(if (isLive) 0 else 300) &&
                (!isLive || buffer.isLikelyMissed) && !onIt
            ) {
                suspected = index
                suspectedByChange = true
            }
        }
    }

    /**
     * The ride the trip offers other connections for, without them yet: the one missed, the one asked about, or the next
     * one while live delays make the change to it impossible and the traveller rides or waits for the one before. A change
     * missed while the traveller still rides to it keeps that ride's steps until it ends, as if unreachable.
     */
    fun missedRide(journey: Journey, now: Instant): TripMissed? {
        val delays = journey.delays(this.delays)
        val phase = journey.progress(now, delays).phase
        missed?.let { index ->
            val change = if (missedChange) journey.arrival(index, delays) else null
            val kind = if (change != null && phase == TripPhase.Ride(change.first)) TripMissed.Kind.UNREACHABLE else TripMissed.Kind.MISSED
            return TripMissed(index, index in boarded, kind, change?.first, change?.second)
        }
        suspected?.let { return TripMissed(it, it in boarded, TripMissed.Kind.SUSPECTED, byChange = suspectedByChange) }
        val index = journey.upcomingChange(phase) ?: return null
        if (index in kept || journey.transferBuffers(delays)[index]?.isLikelyMissed != true) return null
        val change = journey.arrival(index, delays) ?: return null
        return TripMissed(index, false, TripMissed.Kind.UNREACHABLE, change.first, change.second)
    }

    /**
     * The traveller keeps following the trip's steps for the ride missed or asked about, which the location then no longer
     * checks; null when there is none.
     */
    fun keepFollowing(): Int? {
        val index = missed ?: suspected ?: return null
        kept = kept + index
        missed = null
        suspected = null
        missedChange = false
        offRide = emptyMap()
        return index
    }

    /**
     * The traveller is not on the ride asked about, so the trip offers the other connections instead of its steps; null
     * when it asks about none.
     */
    fun confirmMissed(): Int? {
        val index = suspected ?: return null
        missed = index
        suspected = null
        return index
    }
}

/** A followed trip as saved, to restore it after the process ends. */
data class SavedTrip(val journey: Journey, val live: TripLiveData, val alerted: Set<String>) {
    /**
     * Over at [now]: arrived, and past when a restored trip would end without live data, its first refresh taking a
     * question left open as missed by then.
     */
    fun isOver(now: Instant): Boolean {
        if (journey.progress(now, journey.delays(live.delays), live.positions).phase != TripPhase.Arrived) return false
        val refreshed = live.copy()
        refreshed.locate(null, journey, now)
        return refreshed.canEnd(journey, now, awaitsLiveData = true)
    }
}

/** Gson for [SavedTrip]: [TripLiveData.listed] has object keys. */
val savedTripGson: Gson = plannerGson.newBuilder().enableComplexMapKeySerialization().create()

/** Seconds late by part index: the live delay, else the one from the B-API or the search. */
fun Journey.delays(live: Map<Int, Int>): Map<Int, Int> {
    val delays = live.toMutableMap()
    parts.forEachIndexed { index, part ->
        if (delays[index] == null) part.delaySeconds?.let { delays[index] = it }
    }
    return delays
}

/**
 * [delays] (seconds, by part index) shift each vehicle's stop times; [passedStops] is the leg stop index each vehicle left
 * last on the live boards and wins over the timetable when counting the stops left.
 */
fun Journey.progress(now: Instant, delays: Map<Int, Int>, passedStops: Map<Int, Int> = emptyMap()): TripProgress {
    val transit = parts.indices.filter { !parts[it].isWalk }
    fun delay(index: Int?): Long = (index?.let(delays::get) ?: 0).toLong()
    for (index in transit) {
        val part = parts[index]
        if (now < part.startDeparture.plusSeconds(delay(index))) {
            return TripProgress(if (index == transit.first()) TripPhase.Board(index) else TripPhase.Change(index))
        }
        if (now < part.endArrival.plusSeconds(delay(index))) return ride(index, part, now, delay(index), passedStops[index])
    }
    val walk = parts.lastIndex
    if (walk >= 0 && walk != transit.lastOrNull() && now < parts[walk].endArrival.plusSeconds(delay(transit.lastOrNull()))) {
        return TripProgress(TripPhase.Walk(walk))
    }
    return TripProgress(TripPhase.Arrived)
}

private fun ride(index: Int, part: Part, now: Instant, delay: Long, passed: Int?): TripProgress {
    val times = part.legStops.map { it.time.plusSeconds(delay) }
    if (times.size <= 1) return TripProgress(TripPhase.Ride(index))
    // The vehicle's own position wins.
    val next = passed?.let { min(it + 1, times.size) } ?: max(times.indexOfFirst { it > now }.takeIf { it >= 0 } ?: (times.size - 1), 1)
    val previous = times[next - 1]
    val gap = seconds(previous, times[min(next, times.size - 1)])
    val between = if (gap > 0) (seconds(previous, now) / gap).coerceIn(0.0, 1.0) else 1.0
    val fraction = min((next - 1 + between) / (times.size - 1), 1.0)
    return TripProgress(
        TripPhase.Ride(index),
        nextStop = next,
        stopsLeft = if (part.stops == null) null else times.size - next,
        // Whole percents, so the notification is not updated for invisible changes.
        fraction = (fraction * 100).roundToLong() / 100.0,
    )
}

private fun seconds(from: Instant, to: Instant) = Duration.between(from, to).toMillis() / 1000.0

/**
 * The live boards to watch: the boarding stop until the vehicle leaves, then the next stop it reaches (past the furthest
 * one in [dropped] that dropped it, by part index), plus the next vehicle's boarding stop while a change lies ahead.
 */
fun Journey.trackerTargets(progress: TripProgress, dropped: Map<Int, Int> = emptyMap()): List<TripTrackerTarget> = when (val phase = progress.phase) {
    is TripPhase.Board -> listOf(TripTrackerTarget(phase.part, 0))
    is TripPhase.Change -> listOf(TripTrackerTarget(phase.part, 0))
    is TripPhase.Ride -> {
        val part = parts[phase.part]
        val last = part.legStops.lastIndex
        // A board that dropped it by the clock keeps dropping it: the next one lists where it is.
        var stop = min(max(progress.nextStop ?: last, dropped[phase.part]?.let { it + 1 } ?: 0), last)
        // A vehicle ending its run is no departure, so the terminus board will not list it.
        val headsign = part.tripHeadsign
        if (stop == last && headsign != null && terminates(headsign, part.endStopName)) stop -= 1
        listOfNotNull(
            TripTrackerTarget(phase.part, stop).takeIf { stop > 0 },
            nextTransit(phase.part)?.let { TripTrackerTarget(it, 0) },
        )
    }
    is TripPhase.Walk, TripPhase.Arrived -> emptyList()
}

/**
 * The step at [now], and the alert due that is not in [alerted] yet. [fix] adds the walk to the next stop; [vehicleStops]
 * (by part index) shows where the vehicle to board is. A missed or suspected ride replaces the steps with the other
 * connections or the question; an unreachable one adds the soonest connection.
 */
fun Journey.update(
    now: Instant,
    delays: Map<Int, Int>,
    passedStops: Map<Int, Int> = emptyMap(),
    alerted: Set<String> = emptySet(),
    fix: TripFix? = null,
    missed: TripMissed? = null,
    vehicleStops: Map<Int, String> = emptyMap(),
): TripUpdate {
    val progress = progress(now, delays, passedStops)
    val state = if (missed != null && missed.kind != TripMissed.Kind.UNREACHABLE) missedState(missed, delays, alerted)
    else state(progress, now, delays, alerted, fix, vehicleStops).copy(alternative = missed?.alternatives?.best?.offer(asking = false))
    val alert = alert(progress, state, now, delays, missed)
    return TripUpdate(progress, if (alert == null) state else state.copy(alerted = state.alerted + alert.key), alert)
}

private fun Journey.state(
    progress: TripProgress, now: Instant, delays: Map<Int, Int>, alerted: Set<String>, fix: TripFix?, vehicleStops: Map<Int, String>,
): TripState {
    val lastTransit = parts.indexOfLast { !it.isWalk }.takeIf { it >= 0 }
    fun shifted(date: Instant, index: Int?) = date.expected(index?.let(delays::get))
    fun minutesLate(index: Int) = delays[index]?.let(::delayMinutes)
    val phase = progress.phase
    // A change starts at the arriving vehicle's whole-minute arrival, when it may still be a stop away, so the walk counts
    // from the location only a minute later.
    val arriving = (phase as? TripPhase.Change)?.let { change -> parts.subList(0, change.part).indexOfLast { !it.isWalk }.takeIf { it >= 0 } }
    val location = fix.takeUnless { arriving != null && now < shifted(parts[arriving].endArrival, arriving).plusSeconds(60) }

    /** Metres to [gps] while the traveller is further than the location tells apart from being there. */
    fun away(gps: StopGps?): Double? {
        if (location == null || gps == null) return null
        val meters = location.gps.distance(gps)
        return meters.takeIf { it > max(50.0, location.accuracy) }
    }

    val buffer = upcomingChange(phase)?.let { transferBuffers(delays)[it] }
    var warning = when {
        buffer == null -> null
        buffer.isLikelyMissed -> TripWarning.LIKELY_MISSED_CHANGE
        buffer.isTight -> TripWarning.TIGHT_CHANGE
        else -> null
    }
    // Searches and older trips may only know the station's position, up to ~150 m from the platform.
    val boarding = boarding(phase)
    if (warning != TripWarning.LIKELY_MISSED_CHANGE && boarding != null) {
        val meters = away(parts[boarding].legStops.first().gps)
        if (meters != null && (meters - 150) / TRIP_WALK_METERS_PER_SECOND > seconds(now, shifted(parts[boarding].startDeparture, boarding))) {
            warning = TripWarning.MAY_MISS
        }
    }

    // Where the vehicle to board is, while its board lists it live.
    val vehicleStop = boarding?.let(vehicleStops::get)

    fun content(
        step: TripStep, line: String?, title: TripText, detail: TripText, time: Instant, delay: Int? = null,
        fraction: Double? = null, compact: TripText,
    ) = TripState(step, line, title, detail, time, delay, fraction, compact, warning, vehicleStop, alerted = alerted)

    return when (phase) {
        is TripPhase.Board -> {
            val part = parts[phase.part]
            val time = shifted(part.startDeparture, phase.part)
            val countdown = Countdown(time, now)
            val stop: Any = part.startStopName ?: text(R.string.trip_the_stop)
            val meters = away(part.legStops.first().gps)
            val code = part.startStopCode
            val detail = if (meters != null) {
                val distance = code?.let { text(R.string.trip_distance_to_platform, distanceText(meters), it) } ?: distanceText(meters)
                text(R.string.trip_dot, distance, text(R.string.trip_leaves, countdown.phrase))
            } else {
                code?.let { text(R.string.trip_dot, text(R.string.trip_platform, it), countdown.phrase) } ?: countdown.phrase
            }
            content(
                TripStep.BOARD, part.routeShortName, text(if (meters == null) R.string.trip_board_at else R.string.trip_walk_to, stop),
                detail, time, minutesLate(phase.part), compact = countdown.short,
            )
        }
        is TripPhase.Ride -> {
            val part = parts[phase.part]
            val time = shifted(part.endArrival, phase.part)
            val countdown = Countdown(time, now)
            val stopsLeft = progress.stopsLeft
            val title = when (stopsLeft) {
                null -> text(R.string.trip_get_off_when, countdown.phrase)
                0 -> text(R.string.trip_get_off_now)
                1 -> text(R.string.trip_get_off_next)
                else -> TripText.Plural(R.plurals.trip_get_off_in, stopsLeft)
            }
            val name = part.endStopName
            val platform = part.endStopCode?.let { text(R.string.trip_platform_lowercase, it) }
            val detail = when {
                name != null && platform != null -> text(R.string.trip_comma, name, platform)
                else -> platform ?: TripText.Raw(name.orEmpty())
            }
            content(
                TripStep.RIDE, part.routeShortName, title, detail, time, minutesLate(phase.part), progress.fraction,
                compact = stopsLeft?.let { if (it == 0) text(R.string.trip_countdown_now) else TripText.Plural(R.plurals.trip_stops_left, it) }
                    ?: countdown.short,
            )
        }
        is TripPhase.Change -> {
            val part = parts[phase.part]
            val time = shifted(part.startDeparture, phase.part)
            val countdown = Countdown(time, now)
            val arrivingPart = arriving?.let(parts::get)
            val sameStop = arrivingPart?.endStopName == part.startStopName
            val platform = part.legStops.first().gps
            val meters = away(platform)
            // Where the location and the stop's position are known, waiting is being at the stop.
            val waits = if (location != null && platform != null) meters == null
            else sameStop && arrivingPart?.endStopCode == part.startStopCode
            val code = part.startStopCode
            val title = if (code != null) text(if (waits) R.string.trip_wait_at_platform else R.string.trip_walk_to_platform, code)
            else text(if (waits) R.string.trip_wait_at else R.string.trip_walk_to, part.startStopName ?: text(R.string.trip_the_next_stop))
            val leaves = text(R.string.trip_vehicle_leaves, part.routeShortName ?: text(R.string.trip_the_next_vehicle), countdown.phrase)
            val name = part.startStopName
            val walk = meters?.let { if (sameStop || name == null) distanceText(it) else text(R.string.trip_distance_to, distanceText(it), name) }
            val where: Any? = walk ?: name.takeUnless { sameStop }
            content(
                TripStep.CHANGE, part.routeShortName, title, where?.let { text(R.string.trip_dot, it, leaves) } ?: leaves,
                time, minutesLate(phase.part),
                compact = code?.let { text(R.string.trip_dot, it, countdown.minimal) } ?: countdown.short,
            )
        }
        is TripPhase.Walk -> {
            val walk = parts[phase.part]
            val time = shifted(walk.endArrival, lastTransit)
            val countdown = Countdown(time, now)
            content(
                TripStep.WALK, null, text(R.string.trip_walk_to, walk.endStopName ?: text(R.string.trip_your_destination)),
                away(walk.endStopGps)?.let { text(R.string.trip_dot, distanceText(it), text(R.string.trip_arrive_lowercase, countdown.phrase)) }
                    ?: text(R.string.trip_arrive, countdown.phrase),
                time, compact = countdown.short,
            )
        }
        TripPhase.Arrived -> content(
            TripStep.ARRIVED, null, text(R.string.trip_arrived), TripText.Raw(parts.lastOrNull()?.endStopName.orEmpty()),
            if (parts.isEmpty()) now else arrival(delays), compact = text(R.string.trip_arrived),
        )
    }
}

/** The other connections in place of the steps, the soonest arrival first; for a suspected ride, the question whether the traveller is on it. */
private fun Journey.missedState(missed: TripMissed, delays: Map<Int, Int>, alerted: Set<String>): TripState {
    val part = parts.getOrNull(missed.part)
    val line = part?.routeShortName
    val asks = missed.kind == TripMissed.Kind.SUSPECTED
    val best = missed.alternatives?.best
    val ride = best?.firstRide
    val leaves = ride?.let { it.startDeparture.expected(it.delaySeconds) }
    val title = when {
        asks -> text(
            if (missed.boarded) R.string.trip_still_on else R.string.trip_did_you_catch,
            line?.let { text(R.string.trip_the_line, it) } ?: text(R.string.trip_the_vehicle),
        )
        missed.boarded -> text(R.string.trip_off_route)
        else -> text(R.string.trip_missed, line ?: text(R.string.trip_the_vehicle))
    }
    val detail = best?.offer(asks) ?: text(if (missed.alternatives == null) R.string.trip_finding_connections else R.string.trip_no_connections)
    return TripState(
        if (asks) TripStep.QUESTION else TripStep.MISSED, if (asks) line else ride?.routeShortName ?: line, title, detail,
        // Until there is another one, when the missed vehicle left.
        leaves ?: part?.let { it.startDeparture.expected(delays[missed.part]) } ?: Instant.EPOCH,
        compact = text(if (asks) R.string.trip_question_compact else R.string.trip_missed_compact), alerted = alerted,
    )
}

/**
 * The most urgent alert due: a missed ride or the question whether the traveller is on one, a likely missed change, the
 * walk to a vehicle that may leave first, the platform at a change, then getting off.
 */
private fun Journey.alert(progress: TripProgress, state: TripState, now: Instant, delays: Map<Int, Int>, missed: TripMissed?): TripAlert? {
    if (missed != null && missed.kind != TripMissed.Kind.UNREACHABLE) {
        val alert = TripAlert((if (missed.kind == TripMissed.Kind.SUSPECTED) "ask-" else "lost-") + missed.part, state.title, state.detail)
        // Once the search answered, so the alert says what to take. Once a change alerted as likely missed, with the same
        // connection, its next vehicle leaving needs no second alert.
        val told = missed.arriving != null && "missed-${missed.part}" in state.alerted
        return alert.takeUnless { missed.alternatives == null || told || it.key in state.alerted }
    }
    val due = mutableListOf<TripAlert>()
    val phase = progress.phase
    if (state.warning == TripWarning.LIKELY_MISSED_CHANGE) {
        // With other connections searched, once the search answered, so it names the soonest one.
        upcomingChange(phase)?.takeIf { missed?.part != it || missed.alternatives != null }?.let { index ->
            val part = parts[index]
            due += TripAlert(
                "missed-$index", text(R.string.trip_alert_change_missed),
                state.alternative ?: text(
                    R.string.trip_alert_change_missed_body, part.routeShortName ?: text(R.string.trip_the_next_vehicle),
                    part.startStopName ?: text(R.string.trip_the_stop), clock(part.startDeparture.expected(delays[index])),
                ),
            )
        }
    }
    if (state.warning == TripWarning.MAY_MISS) {
        boarding(phase)?.let { index ->
            due += TripAlert(
                "hurry-$index", text(R.string.trip_alert_may_miss, parts[index].routeShortName ?: text(R.string.trip_the_next_vehicle_lowercase)),
                state.detail,
            )
        }
    }
    when (phase) {
        is TripPhase.Change -> due += TripAlert(
            "change-${phase.part}", parts[phase.part].startStopCode?.let { text(R.string.trip_alert_change_platform, it) } ?: state.title,
            state.detail,
        )
        is TripPhase.Ride -> if (progress.stopsLeft?.let { it <= 1 } ?: (seconds(now, state.time) <= 120)) {
            due += TripAlert("off-${phase.part}", state.title, state.detail)
        }
        else -> Unit
    }
    return due.firstOrNull { it.key !in state.alerted }
}

/** The change ahead: the vehicle after the current or awaited one. */
fun Journey.upcomingChange(phase: TripPhase): Int? = when (phase) {
    is TripPhase.Board -> nextTransit(phase.part)
    is TripPhase.Ride -> nextTransit(phase.part)
    is TripPhase.Change -> phase.part
    is TripPhase.Walk, TripPhase.Arrived -> null
}

/** The vehicle to walk to and board. */
private fun boarding(phase: TripPhase): Int? = when (phase) {
    is TripPhase.Board -> phase.part
    is TripPhase.Change -> phase.part
    else -> null
}

private fun Journey.nextTransit(index: Int): Int? = parts.indices.firstOrNull { it > index && !parts[it].isWalk }

private val Journey.firstRide get() = parts.firstOrNull { !it.isWalk }

/** The ride arriving at the change to part [index], and when it gets there, [delays] (seconds, by part index) included. */
fun Journey.arrival(index: Int, delays: Map<Int, Int>): Pair<Int, Instant>? {
    val arriving = parts.subList(0, index).indexOfLast { !it.isWalk }.takeIf { it >= 0 } ?: return null
    return arriving to parts[arriving].endArrival.expected(delays[arriving])
}

/**
 * "Take 83 at 14:49 from Hronská C", or "Or take …" [asking] whether the traveller is on the trip's ride: its first ride,
 * the search's delay included.
 */
fun Journey.offer(asking: Boolean): TripText? {
    val ride = firstRide ?: return walkOffer(asking)
    val stop: Any = ride.startStopName ?: text(R.string.trip_the_stop)
    return text(
        if (asking) R.string.trip_or_take else R.string.trip_take, ride.routeShortName ?: text(R.string.trip_the_next_vehicle_lowercase),
        clock(ride.startDeparture.expected(ride.delaySeconds)), ride.startStopCode?.let { text(R.string.trip_stop_platform, stop, it) } ?: stop,
    )
}

/** "Walk 12 min to Pribinova 8": walking the whole way, at least a minute; null for another journey without a ride. */
private fun Journey.walkOffer(asking: Boolean): TripText? {
    val walk = wholeWalk ?: return null
    return text(
        if (asking) R.string.trip_or_walk_instead else R.string.trip_walk_instead,
        walk.shownMinutes, walk.endStopName ?: text(R.string.trip_the_stop),
    )
}

/** The whole way on foot: a single walk. */
val Journey.wholeWalk: Part? get() = parts.singleOrNull()?.takeIf { it.isWalk }

/** The whole minutes a walk is shown as, at least one. */
val Part.shownMinutes get() = maxOf(1, minutesBetween(startDeparture, endArrival))

/**
 * Walking the whole way, leaving at the next whole minute from [now], or at [now] when it is one (it never leaves without
 * the traveler): steady within a minute, and never arriving sooner than it can, so it can't rank above a bus that gets
 * there first. Null for any other journey.
 */
fun Journey.walkingFrom(now: Instant): Journey? {
    val walk = wholeWalk ?: return null
    val seconds = now.epochSecond + if (now.nano > 0) 1 else 0
    val minute = Instant.ofEpochSecond(Math.floorDiv(seconds + 59, 60L) * 60)
    return copy(parts = listOf(walk.copy(startDeparture = minute, endArrival = minute.plus(Duration.between(walk.startDeparture, walk.endArrival)))))
}

/**
 * Near a step the alerts and missed rides are timed by, when the service keeps the device awake for its refreshes:
 * 3 minutes before a vehicle leaves or arrives, and the first 7 minutes of a ride, from its departure shifted by
 * [delays] (seconds by part index) like the ride: a missed boarding shows within 5 minutes without a live delay, 45 s
 * off the ride and a refresh.
 */
fun Journey.isNearAlert(progress: TripProgress, state: TripState, delays: Map<Int, Int>, now: Instant): Boolean {
    if (state.step == TripStep.MISSED || state.step == TripStep.QUESTION) return false
    val untilStep = seconds(now, state.time)
    return when (val phase = progress.phase) {
        is TripPhase.Board, is TripPhase.Change -> untilStep <= 180
        is TripPhase.Ride -> {
            val departed = parts[phase.part].startDeparture.plusSeconds((delays[phase.part] ?: 0).toLong())
            untilStep <= 180 || seconds(departed, now) <= 420
        }
        else -> false
    }
}

/** The step row the traveller is at: the walk or change to the next vehicle until it leaves, the ride, then the final walk. */
fun TripProgress.step(journey: Journey): JourneyStep? {
    val steps = journey.steps
    return when (phase) {
        is TripPhase.Board, is TripPhase.Change -> {
            val ride = steps.indexOf(JourneyStep.Ride(boarding(phase) ?: return null))
            if (ride < 0) null else steps[max(ride - 1, 0)]
        }
        is TripPhase.Ride -> JourneyStep.Ride(phase.part)
        is TripPhase.Walk -> steps.lastOrNull()
        TripPhase.Arrived -> null
    }
}

/** The part index of the last vehicle. */
val Journey.lastRide: Int? get() = parts.indexOfLast { !it.isWalk }.takeIf { it >= 0 }

/** When the trip arrives, the last vehicle's delay (seconds, by part index) in whole minutes included. */
fun Journey.arrival(delays: Map<Int, Int>): Instant =
    parts.lastOrNull()?.endArrival?.expected(lastRide?.let(delays::get)) ?: Instant.MAX

/**
 * 10 minutes past the arrival, [delays] (seconds, by part index) included. Counted in whole seconds, which cannot overflow
 * for a journey without parts, arriving at [Instant.MAX].
 */
private fun Journey.lapsed(delays: Map<Int, Int>, now: Instant) = Duration.between(arrival(delays), now).seconds >= 600

/** The last arrival, the last vehicle's search-time delay included. */
val Journey.expectedArrival: Instant
    get() = parts.lastOrNull()?.endArrival?.expected(parts.lastOrNull { !it.isWalk }?.delaySeconds) ?: Instant.MAX

/** The lines of the rides from part [index] on. */
fun Journey.lines(index: Int = 0): List<String?> = parts.drop(index).filter { !it.isWalk }.map { it.routeShortName }

/**
 * [found] (from where the traveller is, soonest first) whose first vehicle has not left, sorted out against this trip's
 * rides from the missed [index] on: the next two on its lines, then three others.
 */
fun Journey.alternatives(found: List<Journey>, index: Int, now: Instant): TripAlternatives {
    val upcoming = found.mapNotNull { journey ->
        val ride = journey.parts.firstOrNull { !it.isWalk } ?: return@mapNotNull journey.walkingFrom(now)
        journey.takeIf { ride.startDeparture.expected(ride.delaySeconds) >= now }
    }
    val lines = lines(index)
    return TripAlternatives(
        sameRoute = upcoming.filter { it.lines() == lines }.take(2),
        others = upcoming.filter { it.lines() != lines }.sortedBy { it.expectedArrival }.take(3),
    )
}

/** With the stations' positions where it has none: offline results and trips saved by older versions. */
fun Journey.positioned(stops: List<Stop>): Journey = copy(
    parts = parts.map { part ->
        part.copy(
            startStopGps = part.startStopGps ?: stops.stop(part.startStationId, part.startStopName, part.startStopCode)?.gps,
            endStopGps = part.endStopGps ?: stops.stop(part.endStationId, part.endStopName, part.endStopCode)?.gps,
        )
    }
)

/** Where a location lies along a ride's stops. */
data class RidePlacement(
    /** Each stop's metres along the straight lines between the stops. */
    val stops: List<Double>,
    /** Metres along them to their point nearest the location. */
    val along: Double,
    /** That point as a stop index with the fraction on to the next stop. */
    val stop: Double,
    /** Within 250 m of the line (a quarter of the gap between far stops) plus the location's accuracy: the streets curve between stops. */
    val onLine: Boolean,
    /** The line's direction there, degrees clockwise from north. */
    val heading: Double,
) {
    /**
     * Whether [course] (degrees clockwise from north; null when unknown) goes along the line rather than back: within 90°
     * of its direction, as the streets curve away from the straight line between stops.
     */
    fun heads(course: Double?): Boolean {
        course ?: return true
        val turn = abs((course - heading) % 360)
        return turn <= 90 || turn >= 270
    }

    /** Metres along to [stop], a stop index with the fraction on to the next stop. */
    fun meters(stop: Double): Double {
        val lower = min(max(stop.toInt(), 0), stops.size - 2)
        return stops[lower] + (stop - lower) * (stops[lower + 1] - stops[lower])
    }
}

/**
 * Where [fix] lies along the leg's stops; where the line passes it more than once, nearest [stop] (a stop index with the
 * fraction on to the next). Null while a stop's position is unknown.
 */
fun Part.placement(fix: TripFix, stop: Double): RidePlacement? {
    // The location is the origin.
    val points = legStops.mapNotNull { it.gps?.meters(fix.gps) }
    if (points.size != legStops.size || points.size <= 1) return null
    val stops = mutableListOf(0.0)
    var bestOnLine = false
    var bestRank = Double.MAX_VALUE
    var bestAlong = 0.0
    var bestStop = 0.0
    var bestHeading = 0.0
    for (index in 1 until points.size) {
        val (ax, ay) = points[index - 1]
        val (bx, by) = points[index]
        val dx = bx - ax
        val dy = by - ay
        val length = hypot(dx, dy)
        val t = if (length > 0) (-(ax * dx + ay * dy) / (length * length)).coerceIn(0.0, 1.0) else 0.0
        val off = hypot(ax + t * dx, ay + t * dy)
        val tolerance = max(250.0, length / 4) + fix.accuracy
        val at = index - 1 + t
        val onLine = off <= tolerance
        // On the line, the point nearest the vehicle; else the one nearest the line.
        val rank = if (onLine) abs(at - stop) else off - tolerance
        if (index == 1 || onLine && !bestOnLine || onLine == bestOnLine && rank < bestRank) {
            bestOnLine = onLine
            bestRank = rank
            bestAlong = stops[index - 1] + t * length
            bestStop = at
            val heading = atan2(dx, dy) * 180 / PI
            bestHeading = if (heading < 0) heading + 360 else heading
        }
        stops += stops[index - 1] + length
    }
    return RidePlacement(stops, bestAlong, bestStop, bestOnLine, bestHeading)
}

/** Metres east and north of [origin] on a plane, true to well under 1% across a city. */
fun StopGps.meters(origin: StopGps): Pair<Double, Double> {
    val perDegree = 111_195.0
    return (lon - origin.lon) * perDegree * cos(origin.lat * Math.PI / 180) to (lat - origin.lat) * perDegree
}

fun StopGps.distance(other: StopGps): Double {
    val (x, y) = meters(other)
    return hypot(x, y)
}

/** "80 m", "350 m", "1.2 km". */
private fun distanceText(meters: Double): TripText =
    if (meters < 950) text(R.string.trip_meters, (meters / 10).roundToInt() * 10)
    else text(R.string.trip_kilometers, String.format(Locale.ROOT, "%.1f", meters / 1000))

/** Live feeds drop the "Bratislava, " prefix of regional stop names. */
private fun sameStop(a: String, b: String) = a.replace("Bratislava, ", "") == b.replace("Bratislava, ", "")

/** The countdown from [now] as the board shows it: "4 min", "<1 min", "now", or the clock time from an hour ahead. */
private class Countdown(date: Instant, now: Instant) {
    val short: TripText
    val minimal: TripText
    val phrase: TripText

    init {
        val seconds = (Duration.between(now, date).toMillis() / 1000).toInt()
        when {
            seconds >= 3600 -> {
                short = TripText.Raw(clock(date))
                minimal = text(R.string.trip_countdown_hours_minimal, seconds / 3600)
                phrase = text(R.string.trip_countdown_at, short)
            }
            seconds >= 60 -> {
                short = text(R.string.trip_countdown_minutes, seconds / 60)
                minimal = text(R.string.trip_countdown_minutes_minimal, seconds / 60)
                phrase = text(R.string.trip_countdown_in, short)
            }
            seconds > 0 -> {
                short = text(R.string.trip_countdown_under_minute)
                minimal = text(R.string.trip_countdown_under_minute_minimal)
                phrase = text(R.string.trip_countdown_in, short)
            }
            else -> {
                short = text(R.string.trip_countdown_now)
                minimal = short
                phrase = short
            }
        }
    }
}
