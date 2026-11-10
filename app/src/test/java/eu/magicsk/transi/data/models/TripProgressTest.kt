package eu.magicsk.transi.data.models

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import eu.magicsk.transi.R
import eu.magicsk.transi.data.remote.responses.Stop
import eu.magicsk.transi.data.remote.responses.idsbk.RaptorResponse
import eu.magicsk.transi.data.remote.responses.idsbk.StopGps
import eu.magicsk.transi.util.mapCepoJourneys
import eu.magicsk.transi.util.mapRaptorJourneys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The followed trip's port of iOS scripts/check-trip-live-activity.sh, against the iOS fixture: the real legs of an R-API
 * journey (72 Hronská → Rajská with its 18 stops, a 10-minute walk, 31 Kollárovo nám. D → Zochova without its stops)
 * and an I-API one (72, 42 and 80 with same-platform changes). Texts resolve from strings_start_trip.xml.
 */
class TripProgressTest {
    private val fixture: JsonObject = JsonParser.parseString(
        requireNotNull(javaClass.classLoader?.getResource("trip-detail.json")).readText()
    ).asJsonObject
    // The iOS fixture leaves out fields the Android stops list always has.
    private val stops: List<Stop> = Gson().fromJson(
        fixture.getAsJsonArray("stops").onEach { it.asJsonObject.addProperty("city", ""); it.asJsonObject.addProperty("type", "bus") },
        Array<Stop>::class.java,
    ).toList()
    private val trip: BApiTrip = plannerGson.fromJson(fixture.get("trip"), BApiTrip::class.java)
    private val rJourneys = mapRaptorJourneys(plannerGson.fromJson(fixture.get("raptor"), RaptorResponse::class.java).journey.orEmpty())
    private val walkChange = rJourneys[0].withParts { index, part -> if (index == 0) part.copy(stops = trip.partStops(part, stops)) else part }
    private val sameStopChanges = requireNotNull(mapCepoJourneys(fixture.get("cepo").toString(), stops)).single()
    private val finalWalk = walkChange.copy(parts = walkChange.parts.subList(0, 2))
    private val leg72 = walkChange.parts[0].legStops
    private val hronska = gps(leg72[0])
    private val rajska = gps(leg72[17])
    private val kollarovo = requireNotNull(walkChange.parts[2].startStopGps)
    private val leg31 = walkChange.parts[2].legStops
    /** The 31 arriving at Zochova at 08:45 instead of 08:33. */
    private val longLeg = walkChange.withParts { index, part -> if (index == 2) part.copy(endArrival = local("08:45")) else part }

    private fun Journey.withParts(change: (Int, Part) -> Part) = copy(parts = parts.mapIndexed(change))

    private fun gps(stop: PartStop) = requireNotNull(stop.gps)

    private fun local(time: String): Instant =
        LocalDateTime.parse("2026-10-05T" + if (time.length == 5) "$time:00" else time).atZone(BRATISLAVA).toInstant()

    private fun at(
        time: String,
        journey: Journey = walkChange,
        live: Map<Int, Int> = emptyMap(),
        passedStops: Map<Int, Int> = emptyMap(),
        alerted: Set<String> = emptySet(),
        fix: TripFix? = null,
        missed: TripMissed? = null,
        vehicleStops: Map<Int, String> = emptyMap(),
    ) = journey.update(local(time), journey.delays(live), passedStops, alerted, fix, missed, vehicleStops)

    // Texts

    private val names: Map<Int, String> = (R.string::class.java.fields + R.plurals::class.java.fields).associate { it.getInt(null) to it.name }
    private val strings = mutableMapOf<String, String>()
    private val plurals = mutableMapOf<String, Map<String, String>>()

    init {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/values/strings_start_trip.xml"))
        fun Element.value() = textContent.replace("\\'", "'")
        val stringNodes = document.getElementsByTagName("string")
        for (index in 0 until stringNodes.length) (stringNodes.item(index) as Element).let { strings[it.getAttribute("name")] = it.value() }
        val pluralNodes = document.getElementsByTagName("plurals")
        for (index in 0 until pluralNodes.length) {
            val plural = pluralNodes.item(index) as Element
            val items = plural.getElementsByTagName("item")
            plurals[plural.getAttribute("name")] = (0 until items.length).map { items.item(it) as Element }
                .associate { it.getAttribute("quantity") to it.value() }
        }
    }

    /** As on screen in English. */
    private fun shown(text: TripText): String = when (text) {
        is TripText.Res -> String.format(Locale.ROOT, strings.getValue(names.getValue(text.id)), *text.args.map { if (it is TripText) shown(it) else it }.toTypedArray())
        is TripText.Plural -> String.format(Locale.ROOT, plurals.getValue(names.getValue(text.id)).getValue(if (text.count == 1) "one" else "other"), text.count)
        is TripText.Raw -> text.text
    }

    private val TripState.titleText get() = shown(title)
    private val TripState.detailText get() = shown(detail)
    private val TripState.compactText get() = shown(compact)

    private fun alertOf(update: TripUpdate) = update.alert?.let { Triple(it.key, shown(it.title), shown(it.body)) }

    // Live boards

    /** The followed vehicle on a board: [late] seconds late, having left [lastStop] last, leaving at [leaves]. */
    private fun row(part: Part, busID: String = "1:2552", lastStop: String, leaves: Instant, late: Int = 0) = MHDTableData(
        "x", 0, part.routeShortName.orEmpty(), 0, 0, busID, "", leaves.epochSecond - late, leaves.toEpochMilli(), late / 60,
        "online", -1, -1, lastStop, false,
    )

    private class Replay(val steps: List<TripUpdate>, val alerts: List<TripAlert>, val live: TripLiveData)

    /**
     * Replays the trip against live boards: a board's first update comes before it loaded, then a stop's board lists the
     * vehicle [late] seconds late with the stop it left last until it leaves that stop, and the line's next vehicle 2
     * minutes behind it. From [unlistedFrom] no board lists the vehicle any more. Boards match like the service's: start
     * from the vehicle followed so far, else lock onto the first one live. Starts from [live] and [alerted], as restored.
     * [laterThanListed]: the boards drop the vehicle at its listed time, while it really leaves that much later.
     * [positions] sees the live data after each round of boards.
     */
    private fun replayBoards(
        journey: Journey, late: Int, from: String, to: String, unlistedFrom: String? = null,
        live: TripLiveData = TripLiveData(), alerted: Set<String> = emptySet(), laterThanListed: Long = 0,
        positions: ((TripLiveData, Instant) -> Unit)? = null,
    ): Replay {
        val data = live.copy()
        var shownAlerts = alerted
        val loaded = mutableSetOf<TripTrackerTarget>()
        val locked = mutableMapOf<TripTrackerTarget, String?>()
        val steps = mutableListOf<TripUpdate>()
        val alerts = mutableListOf<TripAlert>()
        var now = local(from)
        while (now <= local(to)) {
            val progress = journey.progress(now, journey.delays(data.delays), data.passedStops)
            for (target in journey.trackerTargets(progress, data.dropped)) {
                val part = journey.parts[target.part]
                val legStops = part.legStops
                fun leaves(stop: Int) = legStops[stop].time.plusSeconds(late.toLong())
                var board: MHDTableData? = null
                if (loaded.add(target)) {
                    locked[target] = data.busIDs[target.part]
                } else {
                    val lastStop = legStops.indices.lastOrNull { leaves(it).plusSeconds(laterThanListed) <= now }?.let { legStops[it].name } ?: "none"
                    val next = row(part, "1:99", lastStop, leaves(target.stop).plusSeconds(120), late)
                    val ours = row(part, "1:${target.part}", lastStop, leaves(target.stop), late)
                    val listsOurs = now < leaves(target.stop) && (unlistedFrom?.let { now < local(it) } ?: true)
                    board = part.liveConnection(if (listsOurs) listOf(ours, next) else listOf(next), null, legStops[target.stop].time, locked[target])
                    if (locked[target] == null && board?.type == "online") locked[target] = board.busID
                }
                data.receive(board, target, journey, now)
            }
            positions?.invoke(data, now)
            val update = journey.update(now, journey.delays(data.delays), data.passedStops, shownAlerts)
            update.alert?.let { alerts += it }
            shownAlerts = update.state.alerted
            steps += update
            now = now.plusSeconds(10)
        }
        return Replay(steps, alerts, data)
    }

    private fun assertCountsDown(replay: Replay, first: Int, alighting: Int, then: TripPhase, name: String) {
        val rides = replay.steps.filter { it.progress.phase == TripPhase.Ride(0) }
        val counts = rides.mapNotNull { it.progress.stopsLeft }
        assertTrue(
            "$name counts down every stop: $counts",
            counts.first() == first && counts.last() == 1 && counts.toSet() == (1..first).toSet() && counts.zipWithNext().all { (a, b) -> a >= b },
        )
        assertEquals("$name ends its ride at the alighting stop", alighting, rides.last().progress.nextStop)
        assertEquals(then, replay.steps.last().progress.phase)
        val offAlerts = replay.alerts.filter { it.key == "off-0" }
        assertEquals("$name alerts to get off once: ${replay.alerts.map { it.key }}", 1, offAlerts.size)
        assertEquals("Get off at the next stop", shown(offAlerts[0].title))
    }

    // The traveller's location

    /** [gps] moved [east] and [north] metres. */
    private fun moved(gps: StopGps, east: Double = 0.0, north: Double = 0.0) =
        StopGps(lon = gps.lon + east / (111_195 * cos(gps.lat * PI / 180)), lat = gps.lat + north / 111_195)

    /** [fraction] of the way from [leg]'s stop [stop] to the next one (past it above 1), [left] metres left of that line. */
    private fun onLine(stop: Int, fraction: Double = 0.0, left: Double = 0.0, leg: List<PartStop> = leg72): StopGps {
        val a = gps(leg[stop])
        val (x, y) = gps(leg[stop + 1]).meters(a)
        val length = hypot(x, y)
        return moved(a, east = fraction * x - left * y / length, north = fraction * y + left * x / length)
    }

    private fun fix(gps: StopGps, accuracy: Double = 10.0) = TripFix(gps, accuracy)

    private fun seconds(from: Instant, to: Instant) = java.time.Duration.between(from, to).toMillis() / 1000.0

    /** One 15 s refresh of the service: the location against where the boards and the timetable have the vehicle. */
    private fun tick(journey: Journey, live: TripLiveData, fix: TripFix, now: Instant, alerted: Set<String> = emptySet(), found: List<Journey>? = null): TripUpdate {
        val missed = live.locate(fix, journey, now)?.let { ride ->
            ride.copy(alternatives = found?.let { journey.alternatives(it, ride.part, maxOf(now, ride.at ?: now)) })
        }
        return journey.update(now, journey.delays(live.delays), live.positions, alerted, fix, missed, live.lastStops)
    }

    private class Followed(val steps: List<TripUpdate>, val alerts: List<String>, val live: TripLiveData, val askedAt: Instant?)

    /**
     * Replays the traveller at [place] every 15 s; askedAt is when the trip first asked whether they are on the ride, or
     * found it missed. [filtered] fixes come like a 50 m location filter's, with the speed since the last one (none for
     * the first), else the fixes carry no speed or time.
     */
    private fun follow(
        journey: Journey = walkChange, from: String, to: String, live: TripLiveData = TripLiveData(), filtered: Boolean = false,
        place: (Instant) -> StopGps,
    ): Followed {
        val data = live.copy()
        var alerted = emptySet<String>()
        val steps = mutableListOf<TripUpdate>()
        val alerts = mutableListOf<String>()
        var askedAt: Instant? = null
        var last: TripFix? = null
        var now = local(from)
        while (now <= local(to)) {
            var current = fix(place(now))
            if (filtered) {
                val previous = last
                current = if (previous != null && previous.gps.distance(current.gps) < 50) previous
                else current.copy(speed = previous?.let { it.gps.distance(current.gps) / seconds(it.time, now) }, time = now)
                last = current
            }
            val update = tick(journey, data, current, now, alerted)
            update.alert?.let { alerts += it.key }
            alerted = update.state.alerted
            if (askedAt == null && (data.suspected ?: data.missed) != null) askedAt = now
            steps += update
            now = now.plusSeconds(15)
        }
        return Followed(steps, alerts, data, askedAt)
    }

    private class Refresh(val at: Instant, val update: TripUpdate, val live: TripLiveData)

    private class Refreshes(val steps: List<Refresh>, val ended: Refresh?)

    /**
     * One follower refresh after another, every 15 s from [from] through [to], the traveller at [place] (null without a
     * location) and [answers] given at their times, until the arrived trip ends. [Refreshes.ended] is the refresh that
     * ended it, whose step the notification ends with.
     */
    private fun refreshes(
        journey: Journey, live: TripLiveData, from: String, to: String, awaitsLiveData: Boolean = false,
        answers: Map<Instant, (TripLiveData) -> Unit> = emptyMap(), place: (Instant) -> TripFix?,
    ): Refreshes {
        val data = live.copy()
        val steps = mutableListOf<Refresh>()
        var now = local(from)
        while (now <= local(to)) {
            answers[now]?.invoke(data)
            val fix = place(now)
            val missed = data.locate(fix, journey, now)
            val update = journey.update(now, journey.delays(data.delays), data.positions, fix = fix, missed = missed, vehicleStops = data.lastStops)
            val step = Refresh(now, update, data.copy())
            steps += step
            if (update.progress.phase == TripPhase.Arrived && data.canEnd(journey, now, awaitsLiveData)) return Refreshes(steps, step)
            now = now.plusSeconds(15)
        }
        return Refreshes(steps, null)
    }

    private fun Refreshes.states(from: String, to: String) =
        steps.filter { it.at >= local(from) && it.at <= local(to) }.map { it.update.state.step }

    private fun Refreshes.describe() = steps.joinToString { "${it.at}: ${it.update.state.step} ${it.live.suspected}/${it.live.missed}" }

    private val Refresh?.summary get() = this?.let { "${it.at} ${it.update.state.step} ${it.update.state.titleText}" }

    private fun vehicleStop(time: String, live: Map<Int, Int>) = requireNotNull(walkChange.progress(local(time), walkChange.delays(live)).fraction) * 17

    /** Where the 72 is [lag] seconds behind its timetable at [now]. */
    private fun onTimetable(now: Instant, lag: Long): StopGps {
        val stop = requireNotNull(walkChange.progress(now.minusSeconds(lag), emptyMap()).fraction) * 17
        return onLine(stop.toInt(), stop - stop.toInt())
    }

    /** This trip [minutes] later, on [line] instead of the 72, which leaves [delay] seconds late at the search. */
    private fun later(minutes: Long, line: String = "72", delay: Int? = null): Journey {
        val shifted = walkChange.withParts { _, part ->
            part.copy(
                startDeparture = part.startDeparture.plusSeconds(minutes * 60),
                endArrival = part.endArrival.plusSeconds(minutes * 60),
                stops = part.stops?.map { it.copy(time = it.time.plusSeconds(minutes * 60)) },
            )
        }
        return shifted.copy(
            id = "$line $minutes" + (delay?.let { " +$it s" } ?: ""),
            parts = shifted.parts.mapIndexed { index, part -> if (index == 0) part.copy(routeShortName = line, delaySeconds = delay) else part },
        )
    }

    /** What a search finds after the 72 at 08:00. */
    private val found by lazy {
        listOf(
            later(-5), later(10), later(20), later(30), later(15, "83"), later(5, "83"), later(25, "83"), later(20, "83"),
            later(-1, "83", 240), later(-1, "83", 0),
        )
    }

    /** The 72 a minute late, the traveller staying at Hronská until the trip asks whether they caught it. */
    private val stayed by lazy { follow(from = "08:00", to = "08:04", live = TripLiveData(delays = mapOf(0 to 60))) { hronska } }

    @Test
    fun beforeBoardingWithAndWithoutALiveDelay() {
        val waiting = at("07:56")
        assertEquals(TripPhase.Board(0), waiting.progress.phase)
        assertEquals(listOf(TripStep.BOARD, "72"), listOf(waiting.state.step, waiting.state.line))
        assertEquals(
            listOf("Board at Hronská", "Platform A · in 4 min", "4 min"),
            listOf(waiting.state.titleText, waiting.state.detailText, waiting.state.compactText),
        )
        assertNull(waiting.state.delay)
        val late = at("07:56", live = mapOf(0 to 120))
        assertEquals("A 2-minute late 72 leaves at 08:02", listOf("Platform A · in 6 min", 2, local("08:02")), listOf(late.state.detailText, late.state.delay, late.state.time))
        assertEquals("Still waiting for the late 72 at 08:01", TripPhase.Board(0), at("08:01", live = mapOf(0 to 120)).progress.phase)
        // The time moves by the whole minutes the delay reads as, like the trip detail's times and change buffers.
        listOf(Triple(20, 0, "08:00"), Triple(50, 1, "08:01"), Triple(90, 2, "08:02"), Triple(-50, -1, "07:59")).forEach { (seconds, minutes, time) ->
            val shown = at("07:56", live = mapOf(0 to seconds)).state
            assertEquals("$seconds s late reads $time", minutes to local(time), shown.delay to shown.time)
        }
        assertEquals("Under a minute", "Platform A · in <1 min", at("07:59:30").state.detailText)
        assertEquals("Over an hour", "Platform A · at 08:00", at("06:50").state.detailText)
        assertEquals("The 31 leaves as the walk ends: a tight change ahead", TripWarning.TIGHT_CHANGE, waiting.state.warning)
        assertNull("No alert before boarding", waiting.alert)
        assertEquals("Watch only the boarding stop", listOf(TripTrackerTarget(0, 0)), walkChange.trackerTargets(waiting.progress))
    }

    @Test
    fun stopsLeftLivePositionDelayShiftAndTheFollowedStop() {
        val riding = at("08:10:30")
        assertEquals("Pažítková is next, 8 stops to Rajská", TripProgress(TripPhase.Ride(0), 10, 8, 0.56), riding.progress)
        assertEquals(
            listOf("Get off in 8 stops", "Rajská, platform A", "8 stops"),
            listOf(riding.state.titleText, riding.state.detailText, riding.state.compactText),
        )
        assertEquals(local("08:21"), riding.state.time)
        val behind = at("08:10:30", passedStops = mapOf(0 to 7))
        assertEquals("The vehicle left Brodná last: 10 stops left", listOf(10, 8), listOf(behind.progress.stopsLeft, behind.progress.nextStop))
        assertTrue(requireNotNull(behind.progress.fraction) < 0.56)
        assertEquals("A delay shifts every stop time", 8, at("08:12", live = mapOf(0 to 120)).progress.stopsLeft)
        assertEquals(
            "Follow the 72 at Pažítková and watch the 31 at Kollárovo nám.",
            listOf(TripTrackerTarget(0, 10), TripTrackerTarget(2, 0)), walkChange.trackerTargets(riding.progress),
        )
        val lastStop = at("08:20:30")
        assertEquals(1, lastStop.progress.stopsLeft)
        assertEquals("Get off at the next stop", lastStop.state.titleText)
        assertEquals(
            "The 72 ends at Rajská, so keep following it at Ondrejský cintorín",
            listOf(TripTrackerTarget(0, 16), TripTrackerTarget(2, 0)), walkChange.trackerTargets(lastStop.progress),
        )
        assertEquals("Left the alighting stop", "Get off now", at("08:20:30", passedStops = mapOf(0 to 17)).state.titleText)
    }

    @Test
    fun changeStepsPlatformsTightAndLikelyMissedChanges() {
        val change = at("08:25")
        assertEquals(TripPhase.Change(2), change.progress.phase)
        assertEquals(
            listOf("Walk to platform D", "Kollárovo nám. · 31 leaves in 6 min", "D · 6m", "31"),
            listOf(change.state.titleText, change.state.detailText, change.state.compactText, change.state.line),
        )
        assertEquals(TripWarning.TIGHT_CHANGE, change.state.warning)
        assertEquals(Triple("change-2", "Change to platform D", "Kollárovo nám. · 31 leaves in 6 min"), alertOf(change))
        assertEquals("Watch the 31", listOf(TripTrackerTarget(2, 0)), walkChange.trackerTargets(change.progress))
        val missed = at("08:15", live = mapOf(0 to 63))
        assertEquals(TripWarning.LIKELY_MISSED_CHANGE, missed.state.warning)
        assertEquals("A 63 s late 72 misses the 31", Triple("missed-2", "Change likely missed", "31 leaves Kollárovo nám. at 08:31"), alertOf(missed))
        val onTime = at("08:15", live = mapOf(0 to 29))
        assertEquals("Shown on time, the change is still tight", listOf(0, TripWarning.TIGHT_CHANGE, null), listOf(onTime.state.delay, onTime.state.warning, onTime.alert))
        assertEquals("Shown +1 min, it is likely missed", TripWarning.LIKELY_MISSED_CHANGE, at("08:15", live = mapOf(0 to 30)).state.warning)
        assertEquals("A late 31 still waits", TripWarning.TIGHT_CHANGE, at("08:15", live = mapOf(0 to 63, 2 to 120)).state.warning)
        val atStation = at("08:19", sameStopChanges)
        assertEquals(TripPhase.Change(1), atStation.progress.phase)
        assertEquals("Same-platform change", listOf("Wait at platform A", "42 leaves in 2 min"), listOf(atStation.state.titleText, atStation.state.detailText))
        assertEquals("Second same-platform change", "Wait at platform B", at("08:28", sameStopChanges).state.titleText)
        assertEquals(
            "The 72 continues past Autobusová stanica, so follow it there",
            listOf(TripTrackerTarget(0, 15), TripTrackerTarget(1, 0)), sameStopChanges.trackerTargets(at("08:17:30", sameStopChanges).progress),
        )
    }

    @Test
    fun lastLegWithAndWithoutStopsFinalWalkAndArrival() {
        val fallback = at("08:32")
        assertEquals("Without its stops the 31 counts minutes", TripProgress(TripPhase.Ride(2), 1, null, 0.5), fallback.progress)
        assertEquals(listOf("Get off in 1 min", "Zochova, platform B", "1 min"), listOf(fallback.state.titleText, fallback.state.detailText, fallback.state.compactText))
        assertEquals("Get off without stops", Triple("off-2", "Get off in 1 min", "Zochova, platform B"), alertOf(fallback))
        assertEquals("Follow the 31 at Zochova", listOf(TripTrackerTarget(2, 1)), walkChange.trackerTargets(fallback.progress))
        val lastLeg = at("08:32", sameStopChanges)
        assertEquals("Two-stop leg", 1 to "Get off at the next stop", lastLeg.progress.stopsLeft to lastLeg.state.titleText)
        val arrived = at("08:34")
        assertEquals(TripPhase.Arrived, arrived.progress.phase)
        assertEquals(listOf("Arrived", "Zochova", "Arrived"), listOf(arrived.state.titleText, arrived.state.detailText, arrived.state.compactText))
        assertEquals(local("08:33"), arrived.state.time)
        assertNull(arrived.state.warning)
        assertNull(arrived.alert)
        assertTrue("No sockets once arrived", walkChange.trackerTargets(arrived.progress).isEmpty())
        assertEquals("A late 31 is still riding", TripPhase.Ride(2), at("08:34", live = mapOf(2 to 120)).progress.phase)
        val walking = at("08:25", finalWalk)
        assertEquals(TripPhase.Walk(1), walking.progress.phase)
        assertEquals(listOf("Walk to Kollárovo nám.", "Arrive in 6 min", null), listOf(walking.state.titleText, walking.state.detailText, walking.state.line))
        assertEquals(TripPhase.Arrived, at("08:32", finalWalk).progress.phase)
        assertEquals("The walk ends later after a late vehicle", TripPhase.Walk(1), at("08:32", finalWalk, live = mapOf(0 to 120)).progress.phase)
    }

    @Test
    fun theDetailMarksTheStepTheTripIsAt() {
        assertEquals("Before boarding: the 72's step", JourneyStep.Ride(0), at("07:56").progress.step(walkChange))
        assertEquals(JourneyStep.Ride(0), at("08:10:30").progress.step(walkChange))
        assertEquals("Changing: the walk to the 31", JourneyStep.Walk(listOf(1), 2), at("08:25").progress.step(walkChange))
        assertEquals("A change at the same stop", JourneyStep.Change(1), at("08:19", sameStopChanges).progress.step(sameStopChanges))
        assertEquals("The final walk", JourneyStep.Walk(listOf(1), null), at("08:25", finalWalk).progress.step(finalWalk))
        assertNull("Arrived: no step", at("08:34").progress.step(walkChange))
        val walkFirst = Journey("walk-first", walkChange.parts.subList(1, 3), null)
        assertEquals("Before boarding after a walk: the walk to the stop", JourneyStep.Walk(listOf(0), 1), TripProgress(TripPhase.Board(1)).step(walkFirst))
    }

    @Test
    fun aStuckFlappingVehicleAlertsOncePerStep() {
        // A 72 stuck between Autobusová stanica and Ondrejský cintorín, its position flapping and its delay growing every
        // 10 s, then moving on to Rajská and the change.
        var alerted = emptySet<String>()
        val alerts = mutableListOf<String>()
        var dueWithoutMemory = 0
        var delay = 0
        var previousPhase: TripPhase = TripPhase.Board(0)
        val phases = mutableListOf<TripPhase>()
        for (second in 0..15 * 60 step 10) {
            val now = local("08:19").plusSeconds(second.toLong())
            if (second < 8 * 60) delay += 10 else if (second == 11 * 60) delay += 90 // stuck again right after arriving
            // Autobusová stanica, Ondrejský cintorín, Rajská.
            val position = if (second < 8 * 60) (if (second % 20 == 0) 15 else 16) else 17
            val update = walkChange.update(now, walkChange.delays(mapOf(0 to delay)), mapOf(0 to position), alerted)
            update.alert?.let { alerts += it.key }
            alerted = update.state.alerted
            if (walkChange.update(now, walkChange.delays(mapOf(0 to delay)), mapOf(0 to position)).alert != null) dueWithoutMemory++
            if (update.progress.phase != previousPhase) phases += update.progress.phase
            previousPhase = update.progress.phase
        }
        assertTrue("Phases flap: $phases", TripPhase.Change(2) in phases && phases.count { it == TripPhase.Ride(0) } == 2)
        assertTrue("The replay keeps alerts due on most ticks ($dueWithoutMemory)", dueWithoutMemory >= 40)
        // The delay shows as +1 min from 30 s (08:19:20), after the 72 left Ondrejský cintorín (08:19:10) for Rajská.
        assertEquals("Each alert once", listOf("off-0", "missed-2", "change-2", "off-2"), alerts)
    }

    @Test
    fun alertsAndLiveDataSurviveARestore() {
        val saved = SavedTrip(walkChange, TripLiveData(), at("08:25").state.alerted)
        val restored = savedTripGson.fromJson(savedTripGson.toJson(saved), SavedTrip::class.java)
        assertEquals(setOf("change-2"), restored.alerted)
        assertNull("No repeat after a restore", at("08:25:30", alerted = restored.alerted).alert)
        assertEquals("The journey too", walkChange, restored.journey)
        val locatedLive = TripLiveData(
            passedStops = mapOf(0 to 7), located = mapOf(0 to 5, 2 to 1), boarded = setOf(0), offRide = mapOf(2 to local("08:31:30")),
            missed = 2, kept = setOf(0),
        )
        val reloaded = savedTripGson.fromJson(savedTripGson.toJson(locatedLive), TripLiveData::class.java)
        assertEquals("Location data survives a restore", locatedLive, reloaded)
        assertEquals(mapOf(0 to 7, 2 to 1), reloaded.positions)
    }

    @Test
    fun delaySources() {
        val online = row(walkChange.parts[0], lastStop = "none", leaves = local("08:02"), late = 120)
        assertEquals("Only online rows are live", 120 to null, online.liveDelaySeconds to online.copy(type = "cp").liveDelaySeconds)
        val searchDelay = rJourneys[1]
        assertEquals(mapOf(0 to 63), searchDelay.delays(emptyMap()))
        assertEquals("Live delays win over the search-time delay", mapOf(0 to 120), searchDelay.delays(mapOf(0 to 120)))
        assertTrue("No delay data", walkChange.delays(emptyMap()).isEmpty())
    }

    @Test
    fun boardUpdatesSetTheFollowedVehiclesDelayAndTheStopItLeft() {
        val leg = walkChange.parts[0]
        val prievozska = TripTrackerTarget(0, 11)
        val boards = TripLiveData()
        boards.receive(row(leg, lastStop = "Bratislava, Pažítková", leaves = local("08:13")), prievozska, walkChange, local("08:12"))
        assertEquals("Prievozská's board lists the 72 with Pažítková, regional prefix and all", mapOf(0 to 10), boards.passedStops)
        assertEquals(mapOf(0 to "1:2552") to mapOf(0 to 0), boards.busIDs to boards.delays)
        assertEquals("7 stops from Prievozská", 7, at("08:12", passedStops = boards.passedStops).progress.stopsLeft)
        val seen = boards.copy()
        boards.receive(row(leg, lastStop = "Somewhere else", leaves = local("08:13")), prievozska, walkChange, local("08:12:10"))
        assertEquals("Unknown stops are ignored", seen.passedStops, boards.passedStops)
        boards.receive(null, prievozska, walkChange, local("08:12:30"))
        assertEquals("A reconnecting board before the vehicle is due is no departure", seen.passedStops, boards.passedStops)
        boards.receive(null, prievozska, walkChange, local("08:13:10"))
        assertEquals("Dropped from the board once due: it passed Prievozská", mapOf(0 to 11), boards.passedStops)
        assertEquals(mapOf(0 to "1:2552") to mapOf(0 to 0), boards.busIDs to boards.delays)
        val miletice = TripTrackerTarget(0, 12)
        boards.receive(null, miletice, walkChange, local("08:16:59"))
        assertEquals("A board that never listed the vehicle waits 3 minutes past its time", mapOf(0 to 11), boards.passedStops)
        boards.receive(null, miletice, walkChange, local("08:17:30"))
        assertNull(boards.passedStops[0])
        assertEquals("Then it counts by the timetable, which had it leave Košická at 08:17", 3, at("08:17:30", passedStops = boards.passedStops).progress.stopsLeft)
        boards.receive(null, TripTrackerTarget(2, 0), walkChange, local("08:40"))
        assertNull("A boarding stop's board tells no position", boards.passedStops[2])
    }

    @Test
    fun aRegionalRowStandingInForTheTimetableIsNeverTheFollowedVehicle() {
        val leg = walkChange.parts[0]
        val hronska = TripTrackerTarget(0, 0)
        val scheduled = leg.startDeparture
        val boards = TripLiveData()
        fun receive(row: MHDTableData) =
            boards.receive(leg.liveConnection(listOf(row), null, scheduled, boards.busIDs[0]), hronska, walkChange, scheduled)
        receive(row(leg, REGIONAL_BUS_ID, "none", scheduled.plusSeconds(60), late = 60))
        assertEquals("Its delay counts, but it names no vehicle", emptyMap<Int, String>() to mapOf(0 to 60), boards.busIDs to boards.delays)
        receive(row(leg, lastStop = "none", leaves = scheduled.plusSeconds(120), late = 120))
        assertEquals("The socket row gone live is the vehicle then", mapOf(0 to "1:2552") to mapOf(0 to 120), boards.busIDs to boards.delays)
    }

    @Test
    fun boardsThatListAVehicleUntilItLeavesCountDownEveryStop() {
        // The 72 ends at Rajská, so its board never lists it: follow it to Ondrejský cintorín.
        assertCountsDown(replayBoards(walkChange, 60, "07:58", "08:24"), 17, 17, TripPhase.Change(2), "The 72 to Rajská")
        // The 72 goes on past Autobusová stanica, whose board lists it.
        assertCountsDown(replayBoards(sameStopChanges, 60, "07:58", "08:20"), 15, 15, TripPhase.Change(1), "The 72 to Autobusová stanica")
    }

    @Test
    fun aVehicleTheBoardsStopListingCountsByTheTimetable() {
        // From 08:05 no board lists the 72: once its next stop is 3 minutes overdue, it counts by the timetable, so the
        // alert to get off comes when the timetable alone would give it.
        listOf(
            listOf(walkChange, 17, "08:20", "08:24", TripPhase.Change(2)),
            listOf(sameStopChanges, 15, "08:17", "08:20", TripPhase.Change(1)),
        ).forEach { (journey, alighting, alertsAt, end, then) ->
            val unlisted = replayBoards(journey as Journey, 0, "07:58", end as String, unlistedFrom = "08:05")
            val rides = unlisted.steps.filter { it.progress.phase == TripPhase.Ride(0) }
            val counts = rides.mapNotNull { it.progress.stopsLeft }
            val alertTimes = unlisted.steps.indices.filter { unlisted.steps[it].alert?.key == "off-0" }.map { local("07:58").plusSeconds(it * 10L) }
            assertTrue("The unlisted 72 counts down: $counts", counts.last() == 1 && counts.zipWithNext().all { (a, b) -> a >= b })
            assertEquals(alighting, rides.last().progress.nextStop)
            assertEquals(then, unlisted.steps.last().progress.phase)
            assertEquals("The unlisted 72 alerts to get off at $alertsAt", listOf(local(alertsAt as String)), alertTimes)
            assertEquals("Get off at the next stop", shown(unlisted.alerts.first { it.key == "off-0" }.title))
        }
    }

    @Test
    fun liveDataSurvivesARestoreAndTheTripDoesNotEndEarlyOnStaleDelays() {
        val beforeRestore = replayBoards(walkChange, 60, "07:58", "08:05")
        val saved = savedTripGson.fromJson(savedTripGson.toJson(beforeRestore.live), TripLiveData::class.java)
        assertEquals("Saved live data", beforeRestore.live, saved)
        assertEquals(listOf<Any?>(mapOf(0 to 4), "1:0", 60), listOf(saved.passedStops, saved.busIDs[0], saved.delays[0]))
        assertTrue("Boards that listed it are saved too", saved.listed.isNotEmpty())
        val restored = replayBoards(walkChange, 60, "08:12", "08:24", live = saved, alerted = beforeRestore.steps.last().state.alerted)
        assertEquals("Catches up at once", 7, restored.steps[0].progress.stopsLeft)
        assertCountsDown(restored, 7, 17, TripPhase.Change(2), "The restored 72")
        val restoredDelays = savedTripGson.fromJson(savedTripGson.toJson(TripLiveData(delays = mapOf(2 to 120))), TripLiveData::class.java).delays
        assertEquals(TripPhase.Arrived, at("08:34").progress.phase)
        assertEquals("The saved live delay keeps a late 31 riding", TripPhase.Ride(2), at("08:34", live = restoredDelays).progress.phase)
        val live31 = TripLiveData(delays = mapOf(2 to 0))
        assertFalse("Arrival on saved delays ends only with live data", live31.canEnd(walkChange, local("08:34"), awaitsLiveData = true))
        assertTrue("or 10 minutes later", live31.canEnd(walkChange, local("08:43"), awaitsLiveData = true))
        assertTrue(live31.canEnd(walkChange, local("08:34"), awaitsLiveData = false))
        // Saved on time, the 72 to Autobusová stanica runs 10 minutes late. At 08:25 the saved delay has it arrived, so
        // the service asks the alighting stop's board, which first answers empty, then lists the 72 having left Novohradská.
        val lateRide = sameStopChanges.copy(parts = listOf(sameStopChanges.parts[0]))
        val lateLeg = lateRide.parts[0]
        val stale = TripLiveData(delays = mapOf(0 to 0))
        val alighting = lateRide.trackerTargets(TripProgress(TripPhase.Ride(0)))
        assertEquals(TripPhase.Arrived, lateRide.progress(local("08:25"), lateRide.delays(stale.delays)).phase)
        assertEquals("The restored trip asks Autobusová stanica", listOf(TripTrackerTarget(0, 15)), alighting)
        stale.receive(null, alighting[0], lateRide, local("08:25"))
        assertTrue("An empty board tells no position", stale.passedStops.isEmpty())
        stale.receive(
            row(lateLeg, lastStop = lateLeg.legStops[13].name, leaves = lateLeg.legStops[15].time.plusSeconds(600), late = 600),
            alighting[0], lateRide, local("08:25:05"),
        )
        val resumed = lateRide.update(local("08:25:05"), lateRide.delays(stale.delays), stale.passedStops)
        assertEquals("The late 72 resumes 2 stops before Autobusová stanica", "Get off in 2 stops", resumed.state.titleText)
        assertNull(resumed.alert)
    }

    @Test
    fun walkingGuidanceToThePlatformTheChangeAndTheDestination() {
        val rad = PI / 180
        val haversine = 2 * 6_371_008.8 * asin(
            sqrt(sin((rajska.lat - hronska.lat) * rad / 2).pow(2) + cos(hronska.lat * rad) * cos(rajska.lat * rad) * sin((rajska.lon - hronska.lon) * rad / 2).pow(2))
        )
        assertTrue("Planar metres match the great circle across the city", kotlin.math.abs(hronska.distance(rajska) - haversine) < haversine / 500)
        val waiting = at("07:56")
        assertEquals("At the platform: the board step as without a location", waiting.state, at("07:56", fix = fix(hronska)).state)
        assertEquals("Within 50 m counts as at the platform", "Board at Hronská", at("07:56", fix = fix(moved(hronska, north = 45.0))).state.titleText)
        assertEquals("Or within the location's accuracy", "Board at Hronská", at("07:56", fix = fix(moved(hronska, north = 90.0), accuracy = 100.0)).state.titleText)
        val toHronska = at("07:50", fix = fix(moved(hronska, east = 354.0)))
        assertEquals(listOf("Walk to Hronská", "350 m to platform A · leaves in 10 min"), listOf(toHronska.state.titleText, toHronska.state.detailText))
        assertEquals(TripWarning.TIGHT_CHANGE, toHronska.state.warning)
        assertNull(toHronska.alert)
        listOf(80.0 to "80 m", 346.0 to "350 m", 944.0 to "940 m", 949.0 to "950 m", 951.0 to "1.0 km", 1_234.0 to "1.2 km").forEach { (meters, text) ->
            assertEquals("$meters m", "$text to platform A · leaves at 08:00", at("06:50", fix = fix(moved(hronska, north = meters))).state.detailText)
        }
        val toPlatform = at("08:25", fix = fix(moved(kollarovo, north = 200.0)))
        assertEquals(listOf("Walk to platform D", "200 m to Kollárovo nám. · 31 leaves in 6 min"), listOf(toPlatform.state.titleText, toPlatform.state.detailText))
        assertEquals(TripWarning.TIGHT_CHANGE, toPlatform.state.warning)
        val atPlatform = at("08:25", fix = fix(kollarovo))
        assertEquals(listOf("Wait at platform D", "Kollárovo nám. · 31 leaves in 6 min"), listOf(atPlatform.state.titleText, atPlatform.state.detailText))
        val station = requireNotNull(sameStopChanges.parts[1].startStopGps)
        val backToStation = at("08:19", sameStopChanges, fix = fix(moved(station, east = -100.0)))
        assertEquals("A same-stop change walks when the location is away", listOf("Walk to platform A", "100 m · 42 leaves in 2 min"), listOf(backToStation.state.titleText, backToStation.state.detailText))
        assertEquals(at("08:19", sameStopChanges).state, at("08:19", sameStopChanges, fix = fix(station)).state)
        val destination = requireNotNull(finalWalk.parts[1].endStopGps)
        val farFromDestination = at("08:25", finalWalk, fix = fix(moved(destination, north = -1_234.0)))
        assertEquals(listOf("Walk to Kollárovo nám.", "1.2 km · arrive in 6 min"), listOf(farFromDestination.state.titleText, farFromDestination.state.detailText))
        assertEquals(at("08:25", finalWalk).state, at("08:25", finalWalk, fix = fix(destination)).state)
        val unplacedChange = walkChange.withParts { index, part -> if (index == 2) part.copy(startStopGps = null) else part }
        assertEquals("A change stop without a position is not where the traveller waits", "Walk to platform D", at("08:25", unplacedChange, fix = fix(rajska)).state.titleText)
    }

    @Test
    fun aWalkLongerThanTheTimeLeftWarnsOnceThatTheVehicleMayLeaveFirst() {
        val hurry = at("07:56", fix = fix(moved(hronska, east = 600.0)))
        assertEquals(TripWarning.MAY_MISS, hurry.state.warning)
        assertEquals("600 m in 4 min", Triple("hurry-0", "You may miss 72", "600 m to platform A · leaves in 4 min"), alertOf(hurry))
        val stillFar = at("07:56:15", alerted = hurry.state.alerted, fix = fix(moved(hronska, east = 590.0)))
        assertEquals("The hurry alert fires once", TripWarning.MAY_MISS to null, stillFar.state.warning to stillFar.alert)
        val near = at("07:56", fix = fix(moved(hronska, east = 100.0)))
        assertEquals("100 m in 4 min leaves time", TripWarning.TIGHT_CHANGE to null, near.state.warning to near.alert)
        val both = at("07:56", live = mapOf(0 to 63), fix = fix(moved(hronska, east = 600.0)))
        assertEquals("A likely missed change outranks the walk", TripWarning.LIKELY_MISSED_CHANGE to "missed-2", both.state.warning to both.alert?.key)
        val changeHurry = at("08:25", fix = fix(rajska))
        assertEquals(listOf("Walk to platform D", "620 m to Kollárovo nám. · 31 leaves in 6 min"), listOf(changeHurry.state.titleText, changeHurry.state.detailText))
        assertEquals(TripWarning.MAY_MISS, changeHurry.state.warning)
        assertEquals("Rajská to Kollárovo nám. in 6 min", "hurry-2" to "You may miss 31", alertOf(changeHurry)?.let { it.first to it.second })
        assertEquals("Then the change alert", "change-2", at("08:25:15", alerted = changeHurry.state.alerted, fix = fix(rajska)).alert?.key)
        // The change starts at the 72's whole-minute arrival, when it may still be a stop before Rajská: the walk counts
        // from the location only a minute later, not from the moving vehicle.
        val onBoard = fix(onLine(16, 1 - 300 / gps(leg72[16]).distance(rajska)))
        val arriving = at("08:21:05", fix = onBoard)
        assertEquals(TripPhase.Change(2), arriving.progress.phase)
        assertEquals("On the 72 300 m before Rajská as the change starts: as without a location", at("08:21:05").state, arriving.state)
        assertNotEquals(TripWarning.MAY_MISS, arriving.state.warning)
        assertEquals("change-2", arriving.alert?.key)
        assertEquals("Still there a minute later, the location counts", TripWarning.MAY_MISS, at("08:22", fix = onBoard).state.warning)
        val lateConnection = at("08:25", live = mapOf(2 to 300), fix = fix(rajska))
        assertNull("A 31 5 minutes late leaves time", lateConnection.state.warning)
        assertTrue(lateConnection.state.detailText.endsWith("31 leaves in 11 min"))
        assertEquals("change-2", lateConnection.alert?.key)
    }

    @Test
    fun theLocationCountsTheStopsReachedWithoutMovingTheVehicleItIsCheckedAgainst() {
        val rideLive = TripLiveData()
        val ahead = tick(walkChange, rideLive, fix(onLine(5, 0.5)), local("08:04:30"))
        assertEquals("The timetable has Ríbezľová next", 5, at("08:04:30").progress.nextStop)
        assertTrue(rideLive.passedStops.isEmpty() && rideLive.offRide.isEmpty())
        assertEquals("Between Ríbezľová and Ondrejovova", mapOf(0 to 5) to setOf(0), rideLive.located to rideLive.boarded)
        assertEquals("The location has Ondrejovova next", listOf<Any?>(6, 12, "Get off in 12 stops"), listOf(ahead.progress.nextStop, ahead.progress.stopsLeft, ahead.state.titleText))
        val stray = tick(walkChange, rideLive, fix(onLine(10)), local("08:04:45"))
        assertEquals("At Pažítková, Pažítková counts as reached", listOf<Any?>(mapOf(0 to 10), 11, 7), listOf(rideLive.located, stray.progress.nextStop, stray.progress.stopsLeft))
        tick(walkChange, rideLive, fix(onLine(5, 0.5)), local("08:05"))
        assertTrue("Back near Ríbezľová still rides the vehicle the timetable has there", rideLive.offRide.isEmpty() && rideLive.passedStops.isEmpty())
        assertEquals("And the count does not go back", mapOf(0 to 10), rideLive.located)
        val endLive = TripLiveData()
        val getOff = tick(walkChange, endLive, fix(rajska), local("08:20"))
        assertEquals("At Rajská before the timetable gets there", listOf<Any?>(mapOf(0 to 17), 0, "Get off now", "off-0"), listOf(endLive.located, getOff.progress.stopsLeft, getOff.state.titleText, getOff.alert?.key))
        assertEquals(1, at("08:20").progress.stopsLeft)
    }

    @Test
    fun aMissedBoardingIsAsked45SecondsAfterTheVehicleIsAStopAhead() {
        val minuteLate = TripLiveData(delays = mapOf(0 to 60))
        assertTrue("The 72 a minute late is a stop past Hronská from 08:02", vehicleStop("08:01:45", minuteLate.delays) < 1 && vehicleStop("08:02", minuteLate.delays) > 1)
        // Checked against where the 72 was a minute before, as whole-minute times may run that far ahead. A minute late, it
        // also makes the change to the 31 likely missed. The location only suggests it, so the trip asks; its alert and
        // the likely missed change's wait for the search of other connections, which this replay does not run.
        assertEquals(local("08:03:45"), stayed.askedAt)
        assertTrue(stayed.live.boarded.isEmpty())
        assertEquals(0 to null, stayed.live.suspected to stayed.live.missed)
        assertTrue(stayed.alerts.isEmpty())
        assertEquals(TripStep.QUESTION to "Did you catch the 72?", stayed.steps.last().state.step to stayed.steps.last().state.titleText)
        val answered = stayed.live.copy()
        answered.receive(fix(onLine(10)), walkChange, TripProgress(TripPhase.Ride(0), fraction = 0.5), local("08:03"))
        assertEquals("Riding it past the boarding stop answers the question", null to setOf(0), answered.suspected to answered.boarded)
        val confirmed = stayed.live.copy().apply { confirmMissed() }
        val afterMissed = confirmed.copy()
        afterMissed.receive(fix(onLine(10)), walkChange, TripProgress(TripPhase.Ride(0), fraction = 0.5), local("08:03"))
        assertEquals("Once missed, the location is no longer checked", confirmed, afterMissed)
        val unreported = follow(from = "08:00", to = "08:04:45") { hronska }
        assertTrue("Without a live delay the 72 may only be late", unreported.askedAt == null && unreported.live.offRide.isEmpty())
        assertEquals("Asked 45 s after 5 minutes past its departure", local("08:05:45"), follow(from = "08:00", to = "08:06") { hronska }.askedAt)
        // Riding a 72 running late with no live delay: behind the timetable's vehicle, but moving along its line.
        listOf(90L, 120L, 180L).forEach { lateness ->
            val late = follow(from = "08:03:30", to = "08:15") { now ->
                val stop = requireNotNull(walkChange.progress(now.minusSeconds(lateness), emptyMap()).fraction) * 17
                onLine(stop.toInt(), stop - stop.toInt())
            }
            assertTrue("On a 72 $lateness s late without live data", late.askedAt == null && late.live.boarded == setOf(0))
        }
        // Riding up to a minute behind the whole-minute timetable, the 72 on time on the boards: still on board.
        val liveOnTime = TripLiveData(delays = mapOf(0 to 0))
        listOf(20L, 45L, 59L).forEach { lag ->
            val behind = follow(from = "08:01", to = "08:15", live = liveOnTime) { now ->
                val stop = requireNotNull(walkChange.progress(now.minusSeconds(lag), mapOf(0 to 0)).fraction) * 17
                onLine(stop.toInt(), stop - stop.toInt())
            }
            assertNull("On the 72 $lag s behind its timetable", behind.askedAt)
        }
        // A leg whose stops did not load has only its boarding and alighting stops: 500 m behind counts as missed too.
        val stopless = walkChange.withParts { index, part -> if (index == 0) part.copy(stops = null) else part }
        val leftAtStop = follow(stopless, from = "08:00", to = "08:06", live = liveOnTime) { hronska }
        assertTrue("Asked on a stopless leg: ${leftAtStop.askedAt}", leftAtStop.askedAt?.let { it < local("08:05") } == true)
    }

    @Test
    fun askedWhenOffTheRouteAfterRidingButNotWhenOffTheLineNearTheAlightingStop() {
        val liveOnTime = TripLiveData(delays = mapOf(0 to 0))
        val offRoute = follow(from = "08:01:30", to = "08:03", live = liveOnTime) { now ->
            if (now < local("08:02")) onLine(1, 0.5) else onLine(2, left = 1_000.0)
        }
        assertEquals("Rode past Toryská, then 1 km off the line for 45 s", local("08:02:45"), offRoute.askedAt)
        assertEquals(setOf(0), offRoute.live.boarded)
        assertEquals("Still on the 72?", offRoute.steps.last().state.titleText)
        assertTrue(offRoute.alerts.isEmpty())
        val lateBoard = TripLiveData(delays = mapOf(0 to 120))
        val lastLength = gps(leg72[16]).distance(rajska)
        val gotOff = follow(from = "08:20", to = "08:22:45", live = lateBoard) { onLine(16, 1 + 290 / lastLength) }
        assertNull("290 m past Rajská, off the line: got off", gotOff.askedAt)
        assertEquals(mapOf(0 to 17), gotOff.live.located)
        assertTrue(gotOff.steps.all { it.state.titleText == "Get off now" })
        // Once at Rajská the ride is done, though the delay still has it running: walking off is no miss.
        val walkedOn = follow(from = "08:20", to = "08:22:45", live = lateBoard) { now ->
            if (now < local("08:20:30")) rajska else moved(rajska, north = 1_000.0)
        }
        assertNull("Walked on from Rajská", walkedOn.askedAt)
        val wandered = follow(from = "08:20", to = "08:21", live = lateBoard) { onLine(16, 1 + 400 / lastLength) }
        assertEquals("400 m past Rajská is too far from it", local("08:20:45"), wandered.askedAt)
    }

    @Test
    fun theMissedStepAndTheQuestionOfferTheSoonestOtherConnectionAndAlertOnce() {
        val lostAt = at("08:02", missed = TripMissed(0, boarded = false))
        assertEquals(
            "Missed while searching",
            listOf<Any?>(TripStep.MISSED, "72", "Missed 72", "Finding other connections…", local("08:00"), "Missed", null, null, null),
            with(lostAt.state) { listOf(step, line, titleText, detailText, time, compactText, delay, progress, warning) },
        )
        assertNull(lostAt.alert)
        val nothing = TripMissed(0, boarded = false, alternatives = TripAlternatives())
        val noneFound = at("08:02:15", alerted = lostAt.state.alerted, missed = nothing)
        assertEquals("No other connections found", noneFound.state.detailText)
        assertEquals("Nothing found", Triple("lost-0", "Missed 72", "No other connections found"), alertOf(noneFound))
        assertNull("No repeat", at("08:02:30", alerted = noneFound.state.alerted, missed = nothing).alert)
        assertEquals("Ride lines", listOf("72", "31") to listOf("31"), walkChange.lines() to walkChange.lines(1))
        val alternatives = walkChange.alternatives(found, 0, local("08:02"))
        assertEquals("Departed ones dropped, two on the 72 and 31", listOf("72 10", "72 20"), alternatives.sameRoute.map { it.id })
        assertEquals("Three others by arrival", listOf("83 -1 +240 s", "83 5", "83 15"), alternatives.others.map { it.id })
        assertEquals("83 -1 +240 s", alternatives.best?.id)
        val missed = stayed.live.copy().apply { confirmMissed() }
        val offered = tick(walkChange, missed.copy(), fix(hronska), local("08:02:50"), alerted = setOf("lost-0"), found = found)
        assertEquals(
            "The soonest arrival, its search delay included",
            listOf<Any?>(TripStep.MISSED, "83", local("08:03"), "Take 83 at 08:03 from Hronská A", null),
            listOf(offered.state.step, offered.state.line, offered.state.time, offered.state.detailText, offered.alert),
        )
        val firstOffer = tick(walkChange, missed.copy(), fix(hronska), local("08:02:50"), found = found)
        assertEquals("The alert says what to take", Triple("lost-0", "Missed 72", "Take 83 at 08:03 from Hronská A"), alertOf(firstOffer))
        val askedLive = stayed.live.copy()
        val asked = tick(walkChange, askedLive, fix(hronska), local("08:02:50"), found = found)
        assertEquals(
            "The question names the soonest other connection",
            listOf<Any?>(TripStep.QUESTION, "72", "Did you catch the 72?", "Or take 83 at 08:03 from Hronská A", "On it?"),
            with(asked.state) { listOf(step, line, titleText, detailText, compactText) },
        )
        assertEquals("And alerts once found", Triple("ask-0", "Did you catch the 72?", "Or take 83 at 08:03 from Hronská A"), alertOf(asked))
        assertNull("The question alerts once", tick(walkChange, askedLive, fix(hronska), local("08:03:05"), asked.state.alerted, found).alert)
    }

    @Test
    fun keptRidesAreNoLongerChecked() {
        val keptLive = TripLiveData(delays = mapOf(0 to 60), kept = setOf(0))
        val keptRide = follow(from = "08:00", to = "08:06", live = keptLive) { hronska }
        assertNull(keptRide.askedAt)
        assertEquals(keptLive, keptRide.live)
        assertEquals(TripStep.RIDE, keptRide.steps.last().state.step)
    }

    @Test
    fun aSavedTripIsRestoredUntilItWouldEnd() {
        assertFalse("Riding", SavedTrip(walkChange, TripLiveData(), emptySet()).isOver(local("08:10")))
        assertFalse("Arrived, but a restored trip waits 10 minutes for live data", SavedTrip(walkChange, TripLiveData(), emptySet()).isOver(local("08:40")))
        assertTrue(SavedTrip(walkChange, TripLiveData(), emptySet()).isOver(local("08:43")))
        assertFalse("A saved delay keeps the 31 riding", SavedTrip(walkChange, TripLiveData(delays = mapOf(2 to 600)), emptySet()).isOver(local("08:43")))
        val missedTrip = SavedTrip(walkChange, TripLiveData(missed = 0), emptySet())
        assertEquals("A missed trip ends 10 minutes after it would have arrived", false to true, missedTrip.isOver(local("08:42:45")) to missedTrip.isOver(local("08:43")))
    }

    @Test
    fun theDeviceStaysAwakeOnlyNearAStep() {
        fun near(time: String, journey: Journey = walkChange, missed: TripMissed? = null, live: Map<Int, Int> = emptyMap()): Boolean {
            val update = at(time, journey, live, missed = missed)
            return journey.isNearAlert(update.progress, update.state, journey.delays(live), local(time))
        }
        assertEquals("Boarding: from 3 minutes before the 72 leaves", listOf(false, true), listOf(near("07:56"), near("07:57")))
        assertEquals(
            "Riding: the first 7 minutes, then 3 minutes before the arrival",
            listOf(true, true, false, true), listOf(near("08:05"), near("08:07"), near("08:10"), near("08:18:30")),
        )
        assertEquals(
            "The 72 leaving 5 minutes late: the first 7 minutes from when it left, while a missed boarding may still show",
            listOf(true, false), listOf(near("08:12", live = mapOf(0 to 300)), near("08:12:30", live = mapOf(0 to 300))),
        )
        assertTrue("Changing, 3 minutes before the 31 leaves", near("08:28:30"))
        assertFalse("Walking", near("08:25", finalWalk))
        assertFalse("Arrived", near("08:34"))
        assertFalse("Missed", near("08:02", missed = TripMissed(0, boarded = false)))
    }

    @Test
    fun aJourneyWithoutPositionsTakesTheStationsOnes() {
        val unplaced = walkChange.withParts { _, part -> part.copy(startStopGps = null, endStopGps = null) }
        val placed = unplaced.positioned(stops)
        assertEquals("Hronská's position from the stops list", stops.stop(1386, "Hronská", "A")?.let { StopGps(lon = it.lng, lat = it.lat) }, placed.parts[0].startStopGps)
        assertTrue("Every part placed", placed.parts.all { it.startStopGps != null && it.endStopGps != null })
        assertEquals("Known positions stay", walkChange, walkChange.positioned(stops))
    }

    // Riding a vehicle the boards and the timetable put far ahead (report 1): the traveller's own movement wins.
    @Test
    fun movingWithTheVehicleRidesItHoweverFarBehindTheBoards() {
        val liveOnTime = TripLiveData(delays = mapOf(0 to 0))
        assertTrue("The board's 72 on time is 2 stops ahead of one 3 minutes late", vehicleStop("08:09", liveOnTime.delays) - vehicleStop("08:07", emptyMap()) > 1.5)
        val movingWithIt = follow(from = "08:03:30", to = "08:15", live = liveOnTime, filtered = true) { onTimetable(it, 180) }
        assertNull("Moving with a 72 3 minutes later than its board says: still on it", movingWithIt.askedAt)
        assertEquals(setOf(0) to null, movingWithIt.live.boarded to movingWithIt.live.suspected)
        assertTrue(movingWithIt.steps.all { it.state.step == TripStep.RIDE })
        // The same 72 without speed or time on the fixes: nothing shows the traveller moving, so the trip asks.
        assertNotNull(
            "Without movement a vehicle that far behind its board is asked about",
            follow(from = "08:03:30", to = "08:15", live = liveOnTime) { onTimetable(it, 180) }.askedAt,
        )
        // Leaving the line still counts after 45 s, however recently they moved with the vehicle.
        val leftLine = follow(from = "08:01", to = "08:04", live = liveOnTime, filtered = true) { now ->
            if (now < local("08:02:30")) onTimetable(now, 20) else onLine(1, left = 1_000.0)
        }
        assertTrue("Off the line: ${leftLine.askedAt}", leftLine.askedAt?.let { it <= local("08:03:30") } == true)
        // Heading the other way along the line is no ride.
        val placed = requireNotNull(walkChange.parts[0].placement(fix(onLine(3, 0.5)), 3.0))
        val direction = placed.heading
        assertTrue(
            "Along the line within 90°, not back: heading $direction",
            placed.heads(direction + 60) && placed.heads(direction - 60) && !placed.heads(direction + 180) && placed.heads(null),
        )
        val back = TripLiveData(delays = mapOf(0 to 0))
        val now = local("08:05")
        back.receive(fix(onLine(3, 0.5)).copy(speed = 8.0, course = direction + 180, time = now), walkChange, TripProgress(TripPhase.Ride(0), fraction = 3.5 / 17), now)
        assertTrue("Fast the other way is not moving with it", back.movedAt.isEmpty())
        back.receive(fix(onLine(3, 0.5)).copy(speed = 8.0, course = direction, time = now), walkChange, TripProgress(TripPhase.Ride(0), fraction = 3.5 / 17), now)
        assertEquals("Fast along it is", mapOf(0 to now), back.movedAt)
    }

    // A vehicle dwelling with the traveller after they boarded, or the traveller getting off and staying.
    @Test
    fun aBoardedRideIsAskedAboutOnly4MinutesAfterMovingWithIt() {
        val liveOnTime = TripLiveData(delays = mapOf(0 to 0))
        // Dwelling 3 minutes at Brodná on a ride already boarded, its board still on time: the vehicle waits with them.
        val dwelling = follow(from = "08:01", to = "08:14", live = liveOnTime, filtered = true) { now ->
            when {
                now < local("08:08") -> onTimetable(now, 20)
                now < local("08:11") -> onLine(7)
                else -> onTimetable(now, 180)
            }
        }
        assertNull("A vehicle dwelling 3 min with the traveller is no miss", dwelling.askedAt)
        assertEquals(setOf(0), dwelling.live.boarded)
        assertTrue(dwelling.live.offRide.isEmpty())
        // Got off at Ríbezľová and stayed there: asked once they stood 4 min, plus the 45 s, not at the 45 s alone.
        val stayedOff = follow(from = "08:01", to = "08:14", live = liveOnTime, filtered = true) { now ->
            if (now < local("08:05:45")) onTimetable(now, 20) else onLine(5)
        }
        val lastMoved = requireNotNull(stayedOff.live.movedAt[0])
        val askedAt = requireNotNull(stayedOff.askedAt)
        assertTrue(
            "Asked 4:45 after they last moved: $askedAt, moved $lastMoved",
            lastMoved <= local("08:05:45") && askedAt >= lastMoved.plusSeconds(285) && askedAt <= lastMoved.plusSeconds(300),
        )
        assertEquals(setOf(0), stayedOff.live.boarded)
        assertEquals(TripStep.QUESTION to "Still on the 72?", stayedOff.steps.last().state.step to stayedOff.steps.last().state.titleText)
        // Then moving along the line with a vehicle answers that they are on it.
        val movedOn = follow(from = "08:14", to = "08:16", live = stayedOff.live, filtered = true) { now -> onLine(5, seconds(local("08:14"), now) / 60) }
        assertNull("Moving with the vehicle answers the question", movedOn.live.suspected)
        assertEquals(TripStep.RIDE, movedOn.steps.last().state.step)
    }

    // A board that drops the vehicle at its listed time while it is still on the way: the next board's stop wins, and the
    // board watched does not go back.
    @Test
    fun aBoardDroppingTheVehicleByTheClockIsCorrectedByTheNextBoard() {
        val leg = walkChange.parts[0]
        val prievozska = TripTrackerTarget(0, 11)
        val miletice = TripTrackerTarget(0, 12)
        val early = TripLiveData()
        early.receive(row(leg, lastStop = "Hraničná", leaves = local("08:13")), prievozska, walkChange, local("08:12"))
        early.receive(null, prievozska, walkChange, local("08:13:05"))
        assertEquals("Dropped once due", mapOf(0 to 11) to mapOf(0 to 11), early.passedStops to early.dropped)
        early.receive(row(leg, lastStop = "Pažítková", leaves = local("08:14")), miletice, walkChange, local("08:13:20"))
        val progress = walkChange.progress(local("08:13:20"), mapOf(0 to 0), early.passedStops)
        assertEquals("Miletičova lists it as having left Pažítková", mapOf(0 to 10) to 7, early.passedStops to progress.stopsLeft)
        assertEquals("Miletičova stays watched", miletice, walkChange.trackerTargets(progress, early.dropped).first())
        // Replayed: boards that drop the 72 at its listed time while it runs 70 s later than they say.
        var overTicks = 0
        val watched = mutableSetOf<TripTrackerTarget>()
        val lateBehind = replayBoards(walkChange, 60, "07:58", "08:24", laterThanListed = 70) { live, now ->
            val truth = leg72.indices.lastOrNull { leg72[it].time.plusSeconds(130) <= now } ?: 0
            if ((live.passedStops[0] ?: Int.MIN_VALUE) > truth) overTicks++
            watched += walkChange.trackerTargets(walkChange.progress(now, walkChange.delays(live.delays), live.passedStops), live.dropped)
        }
        // Each stop's board drops it a round before the next board, whose first round comes before it loaded, lists it.
        assertTrue("Ahead of the vehicle for at most 2 rounds per stop ($overTicks)", overTicks <= 2 * leg72.size)
        assertEquals("Every board watched once", leg72.size, watched.size)
        assertEquals(TripPhase.Change(2), lateBehind.steps.last().progress.phase)
    }

    // Changes live delays make impossible (report 3).
    @Test
    fun anImpossibleChangeSearchesFromTheChangeStopAndMissesTheNextVehicleOnceItLeft() {
        val changeLate = TripLiveData(delays = mapOf(0 to 120, 2 to 0))
        val aheadLive = changeLate.copy()
        val offer = requireNotNull(aheadLive.locate(null, walkChange, local("08:15")))
        assertEquals(
            "The 72 2 min late misses the 31: search from Rajská at 08:23",
            TripMissed(2, false, TripMissed.Kind.UNREACHABLE, arriving = 0, at = local("08:23")), offer,
        )
        assertEquals("Rajská" to changeLate, walkChange.parts[0].endStopName to aheadLive)
        val searching = at("08:15", live = changeLate.delays, missed = offer)
        assertEquals(
            "The steps stay; the alert waits for the search",
            listOf<Any?>(TripStep.RIDE, "Get off in 6 stops", TripWarning.LIKELY_MISSED_CHANGE, null, null),
            with(searching) { listOf(state.step, state.titleText, state.warning, state.alternative, alert) },
        )
        val named = at("08:15", live = changeLate.delays, missed = offer.copy(alternatives = walkChange.alternatives(found, 2, local("08:23"))))
        val take83 = "Take 83 at 08:25 from Hronská A"
        assertEquals("The soonest connection leaving after 08:23", TripStep.RIDE to take83, named.state.step to named.state.alternative?.let(::shown))
        assertEquals("And in the alert", Triple("missed-2", "Change likely missed", take83), alertOf(named))
        assertEquals(
            "Nothing found: the old alert", "31 leaves Kollárovo nám. at 08:31",
            at("08:15", live = changeLate.delays, missed = offer.copy(alternatives = TripAlternatives())).alert?.body?.let(::shown),
        )
        assertEquals("A later 72 searches from its new arrival", local("08:24"), TripLiveData(delays = mapOf(0 to 180, 2 to 0)).locate(null, walkChange, local("08:16"))?.at)
        assertNull("Possible again: no offer", TripLiveData(delays = mapOf(0 to 0, 2 to 0)).locate(null, walkChange, local("08:16")))
        assertEquals("Also while waiting for the 72", TripMissed.Kind.UNREACHABLE, changeLate.copy().locate(null, walkChange, local("07:59"))?.kind)
        // The 31 leaves at 08:31 while the 72, 11 minutes late, reaches Rajská at 08:32: missed by itself, no location.
        val gone = TripLiveData(delays = mapOf(0 to 660, 2 to 0))
        assertEquals("Before the 31 leaves it is only unreachable", TripMissed.Kind.UNREACHABLE, gone.locate(null, walkChange, local("08:30:50"))?.kind)
        assertNull(gone.missed)
        val stillOn72 = requireNotNull(gone.locate(null, walkChange, local("08:31")))
        assertEquals(
            "Missed once the 31 left, while the 72 still runs to Rajská",
            TripMissed(2, false, TripMissed.Kind.UNREACHABLE, arriving = 0, at = local("08:32")), stillOn72,
        )
        assertEquals(listOf<Any?>(2, true, null), listOf(gone.missed, gone.missedChange, gone.suspected))
        // Still on the 72 a stop before Rajská: its steps, its get-off alert and its boards stay, the connection beside them.
        val stillFound = stillOn72.copy(alternatives = walkChange.alternatives(found + later(35, "83"), 2, local("08:32")))
        val nearRajska = at("08:31:45", live = gone.delays, passedStops = mapOf(0 to 16), alerted = setOf("missed-2"), missed = stillFound)
        assertEquals(
            "The ride to the missed change goes on",
            listOf<Any?>(TripPhase.Ride(0), TripStep.RIDE, "Get off at the next stop", "off-0", "Take 83 at 08:35 from Hronská A", TripTrackerTarget(0, 16)),
            listOf(
                nearRajska.progress.phase, nearRajska.state.step, nearRajska.state.titleText, nearRajska.alert?.key,
                nearRajska.state.alternative?.let(::shown), walkChange.trackerTargets(nearRajska.progress).first(),
            ),
        )
        val left31 = requireNotNull(gone.locate(null, walkChange, local("08:32")))
        assertEquals("Once the 72 ended, the missed screen", TripMissed(2, false, arriving = 0, at = local("08:32")), left31)
        assertTrue("Keeping what was found", left31.canReuse(stillOn72))
        val goneState = at("08:32:30", live = gone.delays, alerted = setOf("missed-2"), missed = left31)
        assertEquals(
            "Never riding the 31 that left; no second alert after the change one",
            listOf<Any?>(TripStep.MISSED, "Missed 31", null), listOf(goneState.state.step, goneState.state.titleText, goneState.alert),
        )
        val goneFound = left31.copy(alternatives = walkChange.alternatives(found, 2, local("08:32")))
        assertEquals("Alerted when the change alert was not", "lost-2", at("08:32:30", live = gone.delays, missed = goneFound).alert?.key)
        assertEquals(TripMissed.Kind.UNREACHABLE, TripLiveData(delays = mapOf(0 to 660, 2 to 0)).missedRide(walkChange, local("08:31"))?.kind)
        val goneSaved = savedTripGson.fromJson(savedTripGson.toJson(gone), TripLiveData::class.java)
        assertEquals("A restore keeps the change stop", left31, goneSaved.locate(null, walkChange, local("08:33")))
        // The board's later time keeps the 31 waiting.
        val boardLater = TripLiveData(delays = mapOf(0 to 660, 2 to 0), listed = mapOf(TripTrackerTarget(2, 0) to local("08:33")))
        assertEquals("Still on its board until 08:33", TripMissed.Kind.UNREACHABLE, boardLater.locate(null, walkChange, local("08:31:30"))?.kind)
        assertNull("A kept ride is not missed again", gone.copy(kept = setOf(2), missed = null).locate(null, walkChange, local("08:32")))
    }

    // A tight change whose next vehicle is not live: asked 5 minutes after it was due, as the location check waits for a
    // vehicle that may only be late, unless the location shows them on it or at its stop.
    @Test
    fun aTightChangeWithoutLiveDataIsAskedAbout5MinutesAfterItsVehicleWasDue() {
        val tight = TripLiveData(delays = mapOf(0 to 0))
        assertEquals("A tight change", TransferBuffer(0), longLeg.transferBuffers(tight.delays)[2])
        val waitingLate = tight.copy()
        assertNull("Not before 5 minutes", tight.locate(null, longLeg, local("08:35:50")))
        assertNull(
            "Nor while waiting at Kollárovo nám. for a late 31",
            waitingLate.locate(fix(moved(kollarovo, north = 100.0)), longLeg, local("08:36")) ?: waitingLate.suspected,
        )
        val tightAsked = tight.locate(null, longLeg, local("08:36"))
        assertEquals("Asked whether they caught the 31, by the change", TripMissed(2, false, TripMissed.Kind.SUSPECTED, byChange = true), tightAsked)
        val tightState = longLeg.update(local("08:36"), longLeg.delays(tight.delays), missed = tightAsked)
        assertEquals(
            listOf<Any?>(TripStep.QUESTION, "Did you catch the 31?", "Finding other connections…", null),
            listOf(tightState.state.step, tightState.state.titleText, tightState.state.detailText, tightState.alert),
        )
        assertNull("The location showed them on the 31", TripLiveData(delays = mapOf(0 to 0), boarded = setOf(2)).locate(null, longLeg, local("08:33")))
        assertNull(
            "Or moving along its line once it left, though no fix shows it now",
            TripLiveData(delays = mapOf(0 to 0), movedAt = mapOf(2 to local("08:31:30"))).locate(null, longLeg, local("08:36")),
        )
        assertNull("A live 31 with time to spare is not asked about", TripLiveData(delays = mapOf(0 to 0, 2 to 0)).locate(null, longLeg, local("08:34")))
        val lateUnseen = TripLiveData(delays = mapOf(0 to 120))
        assertEquals(TripMissed.Kind.UNREACHABLE, lateUnseen.locate(null, longLeg, local("08:28"))?.kind)
        assertEquals(TripMissed.Kind.UNREACHABLE, lateUnseen.locate(null, longLeg, local("08:30:50"))?.kind)
        assertNull("A 31 without live data after a late 72: not asked before 5 minutes", lateUnseen.locate(null, longLeg, local("08:35:50")))
        assertEquals(
            "Then asked 5 minutes after it was due",
            TripMissed(2, false, TripMissed.Kind.SUSPECTED, byChange = true), lateUnseen.locate(null, longLeg, local("08:36")),
        )
    }

    // A walk shorter than planned (report 2): a minute late, the 72 leaves the planner's 10-minute walk a minute short of
    // the live 31, but it reached Rajská long before the 31 left. That is a question, not a miss, which moving with the 31
    // answers for good; at the 31's stop as it leaves, nothing is asked.
    @Test
    fun aChangeShortOnlyByThePlannedWalkIsAskedAboutAndMovingWithTheNextVehicleAnswersIt() {
        val shortWalk = TripLiveData(delays = mapOf(0 to 60, 2 to 0))
        assertEquals("Short by the walk", TransferBuffer(-1), walkChange.transferBuffers(shortWalk.delays)[2])
        fun ride31(walkingAt: StopGps): Pair<List<Int?>, TripLiveData> {
            val live = shortWalk.copy()
            val asked = mutableListOf<Int?>()
            var now = local("08:30:30")
            while (now <= local("08:33")) {
                // On the 31 at 8 m/s.
                val current = if (now > local("08:31")) {
                    fix(onLine(0, minOf(seconds(local("08:31"), now) / 120, 0.9), leg = leg31)).copy(speed = 8.0, time = now)
                } else {
                    fix(walkingAt)
                }
                val update = tick(walkChange, live, current, now)
                assertTrue("Never missed: ${update.state}", live.missed == null && update.state.step != TripStep.MISSED)
                asked += live.suspected
                now = now.plusSeconds(15)
            }
            return asked to live
        }
        val (rushed, rushedLive) = ride31(moved(kollarovo, north = 300.0))
        // 08:30:30, 08:30:45: walking; 08:31 asked; the location checks the 31 from 08:32, a minute behind.
        assertEquals(
            "Asked at 08:31, answered by moving with the 31 from 08:32 and not asked again",
            listOf(null, null, 2, 2, 2, 2) + List(rushed.size - 6) { null }, rushed,
        )
        assertTrue("By the change, then moved with the 31", rushedLive.suspectedByChange && rushedLive.movedAt[2] != null)
        val (atStop, atStopLive) = ride31(kollarovo)
        assertTrue("At Kollárovo nám. as the 31 leaves, then moving with it: never asked: $atStop", atStop.all { it == null } && atStopLive.movedAt[2] != null)
        assertTrue("The location's questions are not the change's", stayed.live.suspected == 0 && !stayed.live.suspectedByChange)
    }

    // A question nobody answers does not outlast its ride (report 2): on the 72, then 1 km off its line from 08:17. Once
    // the 72 reached Rajská a minute ago on paper the question goes, and the change and the 31 alert as usual.
    @Test
    fun anUnansweredQuestionEndsWithItsRideAndReachingTheNextRidesStopAnswersIt() {
        val detour = follow(from = "08:15", to = "08:33", live = TripLiveData(delays = mapOf(0 to 0))) { now ->
            when {
                now < local("08:17") -> onTimetable(now, 0)
                now < local("08:31") -> onLine(12, left = 1_000.0)
                else -> onLine(0, 0.5, leg = leg31)
            }
        }
        fun tickAt(time: String) = (seconds(local("08:15"), local(time)) / 15).toInt()
        assertTrue("Asked at ${detour.askedAt}", detour.askedAt?.let { it < local("08:19") } == true)
        assertEquals(
            "Still asked at 08:21:45, then the change from 08:22",
            listOf<Any?>(TripStep.QUESTION, "Still on the 72?", TripStep.CHANGE, null),
            listOf(
                detour.steps[tickAt("08:21:45")].state.step, detour.steps[tickAt("08:21:45")].state.titleText,
                detour.steps[tickAt("08:22")].state.step, detour.live.suspected,
            ),
        )
        assertTrue(
            "The change and get-off alerts fire again: ${detour.alerts}",
            "change-2" in detour.alerts && detour.alerts.last() == "off-2" &&
                detour.steps.drop(tickAt("08:22")).all { it.state.step != TripStep.QUESTION },
        )
        // The 72 runs 5 minutes late on paper, but the traveller already waits at the 31's stop: that answers the question.
        val askedOnLate = TripLiveData(delays = mapOf(0 to 300), boarded = setOf(0), suspected = 0)
        val waitsAt31 = follow(from = "08:22", to = "08:25:45", live = askedOnLate) { kollarovo }
        assertEquals(
            "At the next ride's stop: answered at once, not asked again",
            listOf<Any?>(null, null, emptyMap<Int, Instant>(), null),
            listOf(waitsAt31.askedAt, waitsAt31.live.suspected, waitsAt31.live.offRide, waitsAt31.live.located[0]),
        )
        assertTrue(waitsAt31.steps.all { it.state.step == TripStep.RIDE })
        askedOnLate.receive(fix(kollarovo), walkChange, TripProgress(TripPhase.Ride(0), fraction = 0.5), local("08:22"))
        assertNull("Answered by the location at the next ride's stop", askedOnLate.suspected)
    }

    // What was found stays while the arrival it leaves from only moves later; other connections are dropped by that time.
    @Test
    fun laterArrivalsReuseWhatWasFoundAndTheJourneyIsNotSavedForMovementAlone() {
        val from23 = TripMissed(2, false, TripMissed.Kind.UNREACHABLE, arriving = 0, at = local("08:23"))
        val from24 = from23.copy(at = local("08:24"))
        assertTrue("A later arrival reuses the search", from24.canReuse(from23) && from23.canReuse(from23))
        assertFalse("An earlier one searches again", from23.canReuse(from24))
        assertFalse("From where they are", TripMissed(2, false).canReuse(from23))
        assertFalse("Another ride", TripMissed(0, false, arriving = 0, at = local("08:24")).canReuse(from23))
        assertTrue("A question then a miss of the same ride", TripMissed(2, false).canReuse(TripMissed(2, false, TripMissed.Kind.SUSPECTED)))
        // Moving with a ride alone is no reason to save the journey.
        val rideLive = TripLiveData(located = mapOf(0 to 10), boarded = setOf(0))
        val movedOnly = rideLive.copy(movedAt = mapOf(0 to local("08:05")))
        val furtherOn = movedOnly.copy(located = mapOf(0 to 12))
        assertFalse("Moved only", movedOnly.needsSaving(rideLive))
        assertTrue("Saved when more than that changed", furtherOn.needsSaving(rideLive))
        val savedQuestion = TripLiveData(suspected = 2, suspectedByChange = true)
        assertEquals("A change's question survives a restart", savedQuestion, savedTripGson.fromJson(savedTripGson.toJson(savedQuestion), TripLiveData::class.java))
    }

    @Test
    fun theAnswersKeepFollowingOrTakeTheRideAsMissed() {
        val onIt = stayed.live.copy()
        assertEquals("I'm on it", 0, onIt.keepFollowing())
        assertEquals(
            listOf<Any?>(setOf(0), null, null, false, emptyMap<Int, Instant>()),
            listOf(onIt.kept, onIt.suspected, onIt.missed, onIt.missedChange, onIt.offRide),
        )
        val goesOn = follow(from = "08:04", to = "08:07", live = onIt) { hronska }
        assertNull("The ride kept is no longer asked about", goesOn.askedAt)
        assertEquals(TripStep.RIDE, goesOn.steps.last().state.step)
        val other = stayed.live.copy()
        val index = other.confirmMissed()
        assertEquals("Other connections", 0, index)
        assertEquals(0 to null, other.missed to other.suspected)
        // The follower marks its alert as given, as the trip shows the other connections at once; it fires otherwise.
        val answered = setOf("lost-$index")
        assertNull("No alert after the answer", tick(walkChange, other.copy(), fix(hronska), local("08:04"), answered, found).alert)
        assertEquals("An alert without it", "lost-0", tick(walkChange, other.copy(), fix(hronska), local("08:04"), found = found).alert?.key)
        assertEquals(TripStep.MISSED to "Missed 72", tick(walkChange, other, fix(hronska), local("08:04")).state.let { it.step to it.titleText })
        assertEquals("Nothing asked, nothing to answer", null to null, TripLiveData().confirmMissed() to TripLiveData().keepFollowing())
        val gone = TripLiveData(delays = mapOf(0 to 660, 2 to 0))
        gone.locate(null, walkChange, local("08:31"))
        assertEquals("Keeping the 31 missed by live delays", 2, gone.keepFollowing())
        assertEquals(setOf(2) to false, gone.kept to gone.missedChange)
        assertNull("It is not missed again", gone.locate(null, walkChange, local("08:32")))
    }

    // Where the vehicle to board is (report 4).
    @Test
    fun theBoardAndChangeStepsShowTheStopTheAwaitedVehicleIsAtOrLeftLast() {
        val leg = walkChange.parts[0]
        val boarding = TripTrackerTarget(0, 0)
        val awaited = TripLiveData()
        awaited.receive(row(leg, lastStop = "Bratislava, Pažítková", leaves = local("08:00")), boarding, walkChange, local("07:56"))
        val boardStep = at("07:56", live = awaited.delays, vehicleStops = awaited.lastStops)
        assertEquals("The 72 last left Pažítková", mapOf(0 to "Pažítková"), awaited.lastStops)
        assertEquals(TripStep.BOARD to "Pažítková", boardStep.state.step to boardStep.state.lastStop)
        assertNull("Not while riding", at("08:05", vehicleStops = awaited.lastStops).state.lastStop)
        val awaited31 = awaited.copy()
        awaited31.receive(row(walkChange.parts[2], lastStop = "Kollárovo nám.", leaves = local("08:31")), TripTrackerTarget(2, 0), walkChange, local("08:25"))
        assertEquals("At the change too", "Kollárovo nám.", at("08:25", vehicleStops = awaited31.lastStops).state.lastStop)
        listOf("none" to true, "" to true, "Pažítková" to false).forEach { (lastStop, live) ->
            val shown = awaited.copy()
            val listed = row(leg, lastStop = lastStop, leaves = local("08:00")).let { if (live) it else it.copy(type = "cp") }
            shown.receive(listed, boarding, walkChange, local("07:57"))
            assertTrue("Hidden for '$lastStop', live $live", shown.lastStops.isEmpty())
        }
        awaited.receive(null, boarding, walkChange, local("07:58"))
        assertTrue("Hidden once the board does not list it", awaited.lastStops.isEmpty())
    }

    // A trip saved before these fields existed still restores: Gson leaves out what the JSON does not have, so the
    // constructor's defaults must stand.
    @Test
    fun aTripSavedBeforeTheQuestionsRestores() {
        val before = TripLiveData(
            delays = mapOf(0 to 60), busIDs = mapOf(0 to "1:2552"), passedStops = mapOf(0 to 4), listed = mapOf(TripTrackerTarget(0, 11) to local("08:13")),
            located = mapOf(0 to 5), boarded = setOf(0), offRide = mapOf(2 to local("08:31:30")), missed = 2, kept = setOf(1),
        )
        val json = savedTripGson.toJsonTree(SavedTrip(walkChange, before, setOf("change-2"))).asJsonObject
        val live = json.getAsJsonObject("live")
        listOf("dropped", "lastStops", "movedAt", "suspected", "missedChange", "suspectedByChange").forEach { live.remove(it) }
        assertEquals(
            "As the earlier version saved it",
            setOf("delays", "busIDs", "passedStops", "listed", "located", "boarded", "offRide", "missed", "kept"), live.keySet(),
        )
        val restored = savedTripGson.fromJson(json, SavedTrip::class.java)
        assertEquals(before, restored.live)
        assertEquals(setOf("change-2"), restored.alerted)
        // And it follows on.
        val following = restored.live.copy(missed = null)
        assertEquals(TripMissed.Kind.UNREACHABLE, following.locate(fix(onLine(5, 0.5)), walkChange, local("08:05"))?.kind)
    }

    private val onTime72 = TripLiveData(delays = mapOf(0 to 0))

    // The last ride's question (report 2, review 2): stuck at Rajská, asked at 08:36 whether they caught the 31 to 08:45,
    // which has no live data. Nothing after the 31 would ask, so the question outlasts its ride on paper and the trip: the
    // answers work until 10 minutes after the arrival, when an unanswered question takes the 31 as missed and the trip
    // ends offering the other connections, never on the question nor claiming they arrived.
    @Test
    fun theLastRidesQuestionOutlastsItUntilAnsweredSettledByTheLocationOr10MinutesAfterTheArrival() {
        val stuck = refreshes(longLeg, onTime72, "08:35:45", "09:00") { fix(rajska) }
        val stuckAsked = stuck.steps.first { it.live.suspected == 2 }
        assertEquals(local("08:36") to "Did you catch the 31?", stuckAsked.at to stuckAsked.update.state.titleText)
        assertTrue(
            "The question stays past the 31's arrival: ${stuck.describe()}",
            stuck.states("08:36", "08:54:45").all { it == TripStep.QUESTION } &&
                stuck.steps.any { it.at == local("08:50") && it.update.progress.phase == TripPhase.Arrived },
        )
        assertEquals(
            "Unanswered 10 minutes after the arrival: ends on the missed step",
            listOf<Any?>(local("08:55"), TripStep.MISSED, "Missed 31", 2),
            listOf(stuck.ended?.at, stuck.ended?.update?.state?.step, stuck.ended?.update?.state?.titleText, stuck.steps.last().live.missed),
        )
        val onItLate = refreshes(longLeg, onTime72, "08:35:45", "09:00", answers = mapOf(local("08:50") to { it.keepFollowing() })) { fix(rajska) }
        assertEquals(
            "\"I'm on it\" after the arrival ends the trip as arrived",
            listOf<Any?>(local("08:50"), "Arrived", setOf(2)),
            listOf(onItLate.ended?.at, onItLate.ended?.update?.state?.titleText, onItLate.steps.last().live.kept),
        )
        listOf("08:50", "08:54:45").forEach { answer ->
            val otherLate = refreshes(longLeg, onTime72, "08:35:45", "09:00", answers = mapOf(local(answer) to { it.confirmMissed() })) { fix(rajska) }
            assertEquals("\"Other connections\" at $answer ends at 08:55", local("08:55") to TripStep.MISSED, otherLate.ended?.at to otherLate.ended?.update?.state?.step)
            assertTrue("And shows them until then: ${otherLate.describe()}", otherLate.states(answer, "08:55").all { it == TripStep.MISSED })
        }
        // The location settles it after the arrival: at Zochova, or moving along the 31's line with a late 31.
        val atZochova = refreshes(longLeg, onTime72, "08:35:45", "09:00") { now -> fix(if (now < local("08:47")) rajska else gps(leg31[1])) }
        val moving31 = refreshes(longLeg, onTime72, "08:35:45", "09:00") { now ->
            if (now < local("08:47")) fix(rajska) else fix(onLine(0, 0.9, leg = leg31)).copy(speed = 8.0, time = now)
        }
        assertEquals("At the alighting stop: arrived", local("08:47") to "Arrived", atZochova.ended?.at to atZochova.ended?.update?.state?.titleText)
        assertEquals("Riding a late 31: arrived", local("08:47") to "Arrived", moving31.ended?.at to moving31.ended?.update?.state?.titleText)
        // The location's own question about the last ride outlasts it too: riding a live 31, then 1 km off its line.
        val live31 = mapOf(0 to 0, 2 to 0)
        val rodeOff = refreshes(longLeg, TripLiveData(delays = live31), "08:32", "09:00") { now ->
            val stop = longLeg.progress(now, live31).fraction ?: 1.0
            fix(if (now < local("08:40")) onLine(0, stop, leg = leg31) else onLine(0, 0.5, left = 1_000.0, leg = leg31))
        }
        val rodeOffAsked = rodeOff.steps.first { it.live.suspected == 2 }
        assertTrue("Asked at ${rodeOffAsked.at}", rodeOffAsked.at <= local("08:41"))
        assertEquals("Still on the 31?", rodeOffAsked.update.state.titleText)
        assertTrue("Asked until the lapse: ${rodeOff.describe()}", rodeOff.states("08:41", "08:54:45").all { it == TripStep.QUESTION })
        assertEquals("Off the route", local("08:55") to "Off the route", rodeOff.ended?.at to rodeOff.ended?.update?.state?.titleText)
        // Saved and restored while it asks: still asking, and the same lapse.
        val askedSaved = savedTripGson.fromJson(savedTripGson.toJson(stuck.steps[20].live), TripLiveData::class.java)
        val restoredAsking = refreshes(longLeg, askedSaved, "08:50", "09:00", awaitsLiveData = true) { fix(rajska) }
        assertEquals(
            "Restored while asking: ${restoredAsking.ended.summary}",
            listOf<Any?>(2, TripStep.QUESTION, local("08:55"), TripStep.MISSED),
            listOf(askedSaved.suspected, restoredAsking.steps.first().update.state.step, restoredAsking.ended?.at, restoredAsking.ended?.update?.state?.step),
        )
        assertFalse("Not over while it asks", SavedTrip(longLeg, askedSaved, emptySet()).isOver(local("08:54:45")))
        assertTrue("Over once the question lapsed", SavedTrip(longLeg, askedSaved, emptySet()).isOver(local("08:55")))
    }

    // A tight change onto a short last ride without live data (review 2): the 31 to 08:33 is due 5 minutes before the
    // change question may ask, so the trip holds on after its arrival to ask, rather than end as arrived.
    @Test
    fun aShortRideWithoutLiveDataIsStillAskedAboutAfterItsRideIfItIsTheLastOne() {
        listOf<Pair<String, (Instant) -> TripFix?>>("At Rajská" to { _ -> fix(rajska) }, "No location" to { _ -> null }).forEach { (name, place) ->
            val stranded = refreshes(walkChange, onTime72, "08:30", "09:00", place = place)
            assertTrue("$name: arrived until 08:36: ${stranded.describe()}", stranded.states("08:33", "08:35:45").all { it == TripStep.ARRIVED })
            assertEquals("$name: asked at 08:36", local("08:36"), stranded.steps.firstOrNull { it.live.suspected == 2 }?.at)
            assertTrue("$name: asked until 08:43", stranded.states("08:36", "08:42:45").all { it == TripStep.QUESTION })
            assertEquals("Did you catch the 31?", stranded.steps.first { it.at == local("08:36") }.update.state.titleText)
            assertEquals("$name: missed at 08:43", local("08:43") to TripStep.MISSED, stranded.ended?.at to stranded.ended?.update?.state?.step)
        }
        // Riding it, the location shows them on it and the trip ends on arrival.
        val rode31 = refreshes(walkChange, onTime72, "08:30", "09:00") { now ->
            fix(if (now < local("08:31")) kollarovo else onLine(0, minOf(seconds(local("08:31"), now) / 120, 1.0), leg = leg31))
        }
        assertEquals(
            "On the 31: arrived at 08:33",
            listOf<Any?>(local("08:33"), "Arrived", setOf(2)),
            listOf(rode31.ended?.at, rode31.ended?.update?.state?.titleText, rode31.steps.last().live.boarded),
        )
        // Nothing to check it by but its time: a short last ride without live data holds the trip until its checks could ask.
        val looseChange = walkChange.withParts { index, part ->
            if (index == 2) part.copy(startDeparture = local("08:35"), endArrival = local("08:37")) else part
        }
        val unchecked = refreshes(looseChange, onTime72, "08:30", "09:00") { null }
        assertEquals("Not tight, no location: ends 5:45 after it was due", local("08:40:45") to "Arrived", unchecked.ended?.at to unchecked.ended?.update?.state?.titleText)
        assertTrue(unchecked.steps.all { it.live.suspected == null })
        // Before the last ride, the next ride's location check is the backstop. The 72 3 minutes late leaves no time for
        // the 42 without live data, whose ride ends on paper as its question could ask; the 80 then asks, also when it is
        // short.
        val station72 = requireNotNull(sameStopChanges.parts[1].startStopGps)
        val long80 = sameStopChanges.withParts { index, part -> if (index == 2) part.copy(endArrival = local("08:45")) else part }
        assertEquals(TransferBuffer(0), sameStopChanges.transferBuffers(mapOf(0 to 180))[1])
        listOf(sameStopChanges to "08:43", long80 to "08:55").forEach { (journey, endsAt) ->
            val left = refreshes(journey, TripLiveData(delays = mapOf(0 to 180)), "08:20", "09:10") { fix(station72) }
            val asked80 = left.steps.firstOrNull { it.live.suspected == 2 }
            assertTrue("Never asked about the 42: ${left.describe()}", left.steps.all { it.live.suspected != 1 })
            assertTrue("Asked about the 80 at ${asked80?.at}", asked80 != null && asked80.at >= local("08:36:45") && asked80.at <= local("08:37"))
            assertEquals("Did you catch the 80?", asked80?.update?.state?.titleText)
            assertEquals("Stuck at Autobusová stanica: ${left.ended.summary}", local(endsAt) to TripStep.MISSED, left.ended?.at to left.ended?.update?.state?.step)
        }
    }

    // A certain miss is not when the location has them on the next vehicle (review 2): the 72 11 minutes late on the
    // boards reaches Rajská at 08:32, after the 31 leaves at 08:31.
    @Test
    fun liveDelaysMissAChangeOnlyWhileTheLocationDoesNotHaveTheTravellerOnTheNextVehicle() {
        val lateOnBoards = TripLiveData(delays = mapOf(0 to 660, 2 to 0))
        val waitedAt31 = refreshes(walkChange, lateOnBoards, "08:30:30", "08:31:15") { fix(kollarovo) }
        assertTrue("At Kollárovo nám. as the 31 leaves: no miss: ${waitedAt31.describe()}", waitedAt31.steps.all { it.live.missed == null && it.live.suspected == null })
        val ridden31 = fix(onLine(0, 0.3, leg = leg31)).copy(speed = 8.0, time = local("08:31:15"))
        val rodeAway = refreshes(walkChange, lateOnBoards, "08:31:15", "08:33") { ridden31 }
        assertTrue(
            "Moving with the 31 at 08:31:15, then a fix that ages: never missed nor asked about: ${rodeAway.describe()}",
            rodeAway.steps.all { it.live.missed == null && it.live.suspected == null },
        )
        assertEquals(local("08:31:15"), rodeAway.steps.last().live.movedAt[2])
        val gotOffEarly = refreshes(walkChange, lateOnBoards, "08:30:30", "08:32") { fix(rajska) }
        val askedOff = gotOffEarly.steps.firstOrNull { it.live.suspected == 2 }
        assertEquals(17, gotOffEarly.steps.first().live.located[0])
        assertTrue("Off the 72 at Rajská before the 31 left: not missed: ${gotOffEarly.describe()}", gotOffEarly.steps.all { it.live.missed == null })
        assertEquals(
            "But asked",
            listOf<Any?>(local("08:32"), true, "Did you catch the 31?"),
            listOf(askedOff?.at, askedOff?.live?.suspectedByChange, askedOff?.update?.state?.titleText),
        )
        val unseen = lateOnBoards.copy()
        unseen.locate(fix(moved(kollarovo, north = 400.0)), walkChange, local("08:31"))
        assertEquals("Away from the 31's stop and not on it: missed as before", 2, unseen.missed)
    }

    // Other connections stay found while the change's delays flip it between possible and not, and an earlier arrival
    // shows what was found by the new time while it searches again, at most every 2 minutes (review 2).
    @Test
    fun whatWasFoundStaysAcrossFlipsAndEarlierArrivalsSearchedAgainAtMostEvery2Minutes() {
        val searches = TripAlternativeSearch()
        val at23 = TripMissed(2, false, TripMissed.Kind.UNREACHABLE, arriving = 0, at = local("08:23"))
        val firstLook = searches.offer(at23, walkChange, local("08:15"))
        assertTrue("Searches at once", firstLook.search && firstLook.missed.alternatives == null)
        searches.start(at23, local("08:15"))
        assertFalse("One search at a time", searches.offer(at23, walkChange, local("08:15:15")).search)
        assertTrue("Its answer is taken", searches.receive(found, at23))
        val from23Found = walkChange.alternatives(found, 2, local("08:23"))
        val shownAgain = searches.offer(at23, walkChange, local("08:16"))
        assertTrue(
            "Possible again for a while, then not: what was found shows at once, no new search",
            !shownAgain.search && shownAgain.missed.alternatives == from23Found && !from23Found.isEmpty,
        )
        val at22 = at23.copy(at = local("08:22"))
        val earlierLook = searches.offer(at22, walkChange, local("08:16:15"))
        val dueLook = searches.offer(at22, walkChange, local("08:17"))
        val from22Found = walkChange.alternatives(found, 2, local("08:22"))
        assertTrue(
            "An earlier arrival keeps showing what was found, and searches again 2 minutes after the last search",
            !earlierLook.search && earlierLook.missed.alternatives == from22Found &&
                dueLook.search && dueLook.missed.alternatives == earlierLook.missed.alternatives,
        )
        searches.start(at22, local("08:17"))
        assertFalse("A replaced search's answer is dropped", searches.receive(emptyList(), at23))
        assertTrue(searches.receive(emptyList(), at22))
        assertEquals("Finding nothing keeps what was found", from22Found, searches.offer(at22, walkChange, local("08:17:15")).missed.alternatives)
        val elsewhere = searches.offer(TripMissed(2, false, TripMissed.Kind.SUSPECTED), walkChange, local("08:17:30"))
        assertTrue("From elsewhere: a new search, nothing found yet", elsewhere.search && elsewhere.missed.alternatives == null)
    }

    // The notification's lines: the soonest other connection once, when the alert's body does not already name it.
    @Test
    fun theNotificationNamesTheSoonestOtherConnectionOnce() {
        val offer = requireNotNull(TripLiveData(delays = mapOf(0 to 120, 2 to 0)).locate(null, walkChange, local("08:15")))
        val named = at("08:15", live = mapOf(0 to 120, 2 to 0), missed = offer.copy(alternatives = walkChange.alternatives(found, 2, local("08:23"))))
        val take83 = "Take 83 at 08:25 from Hronská A"
        assertEquals("missed-2", named.alert?.key)
        assertEquals(
            "The alert's body names it: once",
            listOf(take83, "08:23 · +2", "Change likely missed"),
            named.state.notificationLines(named.alert, "08:23 · +2", ::shown),
        )
        assertEquals(
            "Updated without the alert: below the detail",
            listOf("Rajská, platform A", "08:23 · +2", "Change likely missed", take83),
            named.state.notificationLines(null, "08:23 · +2", ::shown),
        )
    }
}
