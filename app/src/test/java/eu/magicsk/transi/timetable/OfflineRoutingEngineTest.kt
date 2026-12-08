package eu.magicsk.transi.timetable

import eu.magicsk.transi.data.models.ArrivalDeparture
import eu.magicsk.transi.data.models.Journey
import eu.magicsk.transi.data.models.Part
import eu.magicsk.transi.data.remote.responses.PlatformLabel
import eu.magicsk.transi.data.remote.responses.PlatformLabels
import eu.magicsk.transi.data.remote.responses.Stop
import eu.magicsk.transi.data.remote.responses.idsbk.StopGps
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import eu.magicsk.transi.util.journeyEndPlace
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

private const val LON = 17.10

class OfflineRoutingEngineTest {
    private val day = LocalDate.of(2026, 12, 14)

    private fun stop(name: String, lat: Double, platform: String? = null, zone: String? = "100") =
        OfflineStop("$name/$platform/$lat", "city", name, lat, LON, platform, zone)

    // 0.0009° of latitude is 100 m, a 100 s walk: Alpha's and Beta's platforms are 100 s apart, the stations 11 km.
    private val stops = listOf(
        stop("Alpha", 48.1000, "A"), stop("Alpha", 48.1009, "B"), stop("Beta", 48.2000, "A", "101"),
        stop("Beta", 48.2009, "B", "101"), stop("Gamma", 48.3000, zone = "102"), stop("Delta", 48.4000),
    )

    private class TestTrip(val trip: OfflineTrip, val times: OfflineTripTimes)

    private fun at(hours: Int, minutes: Int, seconds: Int = 0) = hours * 3600 + minutes * 60 + seconds

    private fun trip(line: String, vararg calls: Pair<Int, Int>) = TestTrip(
        OfflineTrip("city", "$line@${calls.first().second}", line, 3, "Delta"),
        OfflineTripTimes(calls.map { it.first }.toIntArray(), calls.map { it.second }.toIntArray()),
    )

    /** Every 10 minutes from [first] to [last], taking [minutes]. */
    private fun every(line: String, from: Int, to: Int, first: Int, last: Int, minutes: Int) =
        (first..last step 600).map { trip(line, from to it, to to it + minutes * 60) }

    /** [trips] run on [serviceDay], [nextDay] the day after, none on other days. */
    private fun planner(
        trips: List<TestTrip>,
        stops: List<OfflineStop> = this.stops,
        maxWalk: Int = 10,
        serviceDay: LocalDate = day,
        nextDay: List<TestTrip> = emptyList(),
    ) = OfflinePlanner(OfflineNetwork(OfflineStops(stops), buildFootpaths(stops, maxWalk))) { date ->
        val running = when (date) {
            serviceDay -> trips
            serviceDay.plusDays(1) -> nextDay
            else -> emptyList()
        }
        buildDay(serviceDayStart(date), stops.size, running.map { it.trip }, running.map { it.times })
    }

    private fun named(name: String, lat: Double = 48.1, lon: Double = LON) =
        OfflineTripEnd.Named(Stop(1, 1, name, "", "", 0, lat, lon, null))

    private fun time(hours: Int, minutes: Int, date: LocalDate = day): Instant =
        ZonedDateTime.of(date, LocalTime.of(hours, minutes), BRATISLAVA).toInstant()

    private fun OfflinePlanner.find(
        from: OfflineTripEnd,
        to: OfflineTripEnd,
        date: Instant,
        arrival: Boolean = false,
        maxTransfers: Int = 3,
        minChange: Int = 1,
        page: OfflineNextPage? = null,
        stops: List<Stop> = emptyList(),
    ) = runBlocking {
        search(from, to, date, if (arrival) ArrivalDeparture.ARRIVAL else ArrivalDeparture.DEPARTURE, maxTransfers, minChange, page, stops)
    }

    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(BRATISLAVA)

    private fun describe(journey: Journey) = journey.parts.joinToString(" / ") {
        "${it.routeShortName ?: "walk"} ${it.startStopName} ${clock.format(it.startDeparture)} → ${it.endStopName} ${clock.format(it.endArrival)}"
    }

    private fun OfflineJourneys?.described() = this!!.journeys.map(::describe)

    @Test
    fun aChangeSparesTheMinimumChangeTime() {
        val trips = listOf(
            trip("1", 0 to at(8, 0), 2 to at(8, 10)),
            trip("2", 2 to at(8, 10, 30), 4 to at(8, 20)),
            trip("2", 2 to at(8, 21), 4 to at(8, 30)),
        )
        val planner = planner(trips)
        assertEquals(
            listOf("1 Alpha 08:00:00 → Beta 08:10:00 / 2 Beta 08:21:00 → Gamma 08:30:00"),
            planner.find(named("Alpha"), named("Gamma"), time(7, 55)).described(),
        )
        assertEquals(
            listOf("1 Alpha 08:00:00 → Beta 08:10:00 / 2 Beta 08:10:30 → Gamma 08:20:00"),
            planner.find(named("Alpha"), named("Gamma"), time(7, 55), minChange = 0).described(),
        )
        // With no change allowed there is no journey, which is an answer, unlike a missing database.
        assertEquals(emptyList<String>(), planner.find(named("Alpha"), named("Gamma"), time(7, 55), maxTransfers = 0).described())
    }

    @Test
    fun aChangeWalksToAnotherStopAndSparesTheChangeTimeAfterTheWalk() {
        // Beta A to Beta B is 100 s: off at 8:10:00, there at 8:11:40, ready at 8:12:40.
        val catchable = listOf(trip("1", 0 to at(8, 0), 2 to at(8, 10)), trip("2", 3 to at(8, 12, 40), 4 to at(8, 20)))
        assertEquals(
            listOf("1 Alpha 08:00:00 → Beta 08:10:00 / walk Beta 08:10:00 → Beta 08:11:40 / 2 Beta 08:12:40 → Gamma 08:20:00"),
            planner(catchable).find(named("Alpha"), named("Gamma"), time(7, 55)).described(),
        )
        val missed = listOf(
            trip("1", 0 to at(8, 0), 2 to at(8, 10)), trip("2", 3 to at(8, 12, 39), 4 to at(8, 20)),
            trip("2", 3 to at(8, 22), 4 to at(8, 30)),
        )
        val walkAndRide = planner(missed).find(named("Alpha"), named("Gamma"), time(7, 55))!!.journeys.single()
        assertEquals("08:30:00", clock.format(walkAndRide.parts.last().endArrival))
        assertEquals(listOf("A", "A", "B"), walkAndRide.parts.map { it.startStopCode })
    }

    @Test
    fun journeysDifferingBySecondsKeepTheOneWithFewerChanges() {
        // The change arrives 40 s sooner, at the same minute: the same journey on screen with one more change.
        val trips = listOf(
            trip("9", 0 to at(8, 0), 4 to at(8, 20, 50)),
            trip("1", 0 to at(8, 0, 30), 2 to at(8, 5)),
            trip("2", 2 to at(8, 6), 4 to at(8, 20, 10)),
        )
        assertEquals(
            listOf("9 Alpha 08:00:00 → Gamma 08:20:50"),
            planner(trips).find(named("Alpha"), named("Gamma"), time(7, 55)).described(),
        )
    }

    @Test
    fun aChangeSavingThreeMinutesOrLessIsLeftOut() {
        val direct = trip("9", 0 to at(8, 0), 4 to at(8, 30))
        val toBeta = trip("1", 0 to at(8, 0), 2 to at(8, 10))
        assertEquals(
            listOf("9 Alpha 08:00:00 → Gamma 08:30:00"),
            planner(listOf(direct, toBeta, trip("2", 2 to at(8, 12), 4 to at(8, 27))))
                .find(named("Alpha"), named("Gamma"), time(7, 55)).described(),
        )
        // Four minutes sooner is worth the change; it is listed first, as the quicker one of the same departure.
        assertEquals(
            listOf("1 Alpha 08:00:00 → Beta 08:10:00 / 2 Beta 08:12:00 → Gamma 08:26:00", "9 Alpha 08:00:00 → Gamma 08:30:00"),
            planner(listOf(direct, toBeta, trip("2", 2 to at(8, 12), 4 to at(8, 26))))
                .find(named("Alpha"), named("Gamma"), time(7, 55)).described(),
        )
    }

    @Test
    fun overlappingSearchesOnTheSameTimetablesAgree() {
        val planner = planner(every("5", 0, 4, at(6, 0), at(12, 0), 20))
        val alone = planner.find(named("Alpha"), named("Gamma"), time(8, 0)).described()
        val together = runBlocking(Dispatchers.Default) {
            (1..16).map {
                async { planner.search(named("Alpha"), named("Gamma"), time(8, 0), ArrivalDeparture.DEPARTURE, 3, 1, null, emptyList()) }
            }.awaitAll()
        }
        together.forEach { assertEquals(alone, it.described()) }
    }

    @Test
    fun departurePagesContinueAfterTheLastDeparture() {
        val planner = planner(every("5", 0, 4, at(7, 0), at(10, 0), 20))
        val first = planner.find(named("Alpha"), named("Gamma"), time(8, 0))!!
        assertEquals(
            listOf("08:00:00", "08:10:00", "08:20:00", "08:30:00", "08:40:00", "08:50:00"),
            first.journeys.map { clock.format(it.parts.first().startDeparture) },
        )
        assertEquals(OfflineNextPage(time(9, 0)), first.next)
        val second = planner.find(named("Alpha"), named("Gamma"), time(8, 0), page = first.next)!!
        assertEquals(
            listOf("09:00:00", "09:10:00", "09:20:00", "09:30:00", "09:40:00", "09:50:00"),
            second.journeys.map { clock.format(it.parts.first().startDeparture) },
        )
        assertEquals(OfflineNextPage(time(10, 0)), second.next)
    }

    @Test
    fun arriveByListsByArrivalAndPagesForwardToLaterArrivals() {
        val planner = planner(every("5", 0, 4, at(7, 0), at(10, 0), 20))
        val first = planner.find(named("Alpha"), named("Gamma"), time(9, 0), arrival = true)!!
        // Arrivals after 8:00 and by 9:00, earliest first.
        assertEquals(
            listOf("08:10:00", "08:20:00", "08:30:00", "08:40:00", "08:50:00", "09:00:00"),
            first.journeys.map { clock.format(it.parts.last().endArrival) },
        )
        assertEquals(OfflineNextPage(time(9, 0)), first.next)
        val second = planner.find(named("Alpha"), named("Gamma"), time(9, 0), arrival = true, page = first.next)!!
        assertEquals(
            listOf("09:10:00", "09:20:00", "09:30:00", "09:40:00", "09:50:00", "10:00:00"),
            second.journeys.map { clock.format(it.parts.last().endArrival) },
        )
        assertEquals(OfflineNextPage(time(10, 0)), second.next)
    }

    @Test
    fun arriveByJourneysArrivingTogetherListTheLaterDepartureFirst() {
        val trips = listOf(
            trip("1", 0 to at(8, 20), 2 to at(8, 25)),
            trip("2", 2 to at(8, 26), 4 to at(8, 40)),
            trip("9", 0 to at(8, 10), 4 to at(8, 40)),
        )
        assertEquals(
            listOf("1 Alpha 08:20:00 → Beta 08:25:00 / 2 Beta 08:26:00 → Gamma 08:40:00", "9 Alpha 08:10:00 → Gamma 08:40:00"),
            planner(trips).find(named("Alpha"), named("Gamma"), time(8, 45), arrival = true).described(),
        )
    }

    // Home is 300 m south of Alpha A (and 400 m of Alpha B), Work 200 m north of Gamma.
    private val home = OfflineTripEnd.Point(48.0973, LON, "Home")
    private val work = OfflineTripEnd.Point(48.3018, LON, "Work")

    @Test
    fun aPlaceEndWalksFromAndToTheStopsAroundIt() {
        val planner = planner(listOf(trip("1", 0 to at(8, 10), 4 to at(8, 30))))
        val expected = "walk Home 08:05:00 → Alpha 08:10:00 / 1 Alpha 08:10:00 → Gamma 08:30:00 / walk Gamma 08:30:00 → Work 08:33:20"
        val leaving = planner.find(home, work, time(8, 0))!!.journeys
        assertEquals(listOf(expected), leaving.map(::describe))
        val journey = leaving.single()
        assertEquals(StopGps(lon = LON, lat = 48.0973), journey.parts.first().startStopGps)
        assertEquals(StopGps(lon = LON, lat = 48.3018), journey.parts.last().endStopGps)
        assertEquals(listOf(null, "A", null), journey.parts.map { it.startStopCode })
        assertTrue(journey.id.startsWith(OFFLINE_JOURNEY_PREFIX))
        // Arriving by a time takes the walk at the end into account.
        assertEquals(listOf(expected), planner.find(home, work, time(8, 40), arrival = true).described())
        assertEquals(emptyList<String>(), planner.find(home, work, time(8, 33), arrival = true).described())
        // A stop end with a place end.
        assertEquals(
            listOf("1 Alpha 08:10:00 → Gamma 08:30:00 / walk Gamma 08:30:00 → Work 08:33:20"),
            planner.find(named("Alpha"), work, time(8, 0)).described(),
        )
        // No stop within the walk limit: no answer, for the online planner to give one.
        assertNull(planner.find(OfflineTripEnd.Point(49.0, LON, "Far"), work, time(8, 0)))
        assertNull(planner(emptyList(), maxWalk = 4).find(home, work, time(8, 0)))
    }

    @Test
    fun aWalkableTripAlsoWalksTheWholeWayUnlessARideGetsThereSooner() {
        // 500 m apart; a stop 44 m from each (a minute's walk at least).
        val stops = stops + listOf(stop("Near", 48.5004), stop("Far", 48.5041))
        val from = OfflineTripEnd.Point(48.5000, LON, "Here")
        val to = OfflineTripEnd.Point(48.5045, LON, "There")
        val walk = "walk Here 08:00:00 → There 08:08:20"
        assertEquals(listOf(walk), planner(emptyList(), stops).find(from, to, time(8, 0)).described())
        assertEquals(
            listOf("walk Here 08:51:40 → There 09:00:00"),
            planner(emptyList(), stops).find(from, to, time(9, 0), arrival = true).described(),
        )
        val sooner = planner(listOf(trip("3", 6 to at(8, 1), 7 to at(8, 3))), stops)
        assertEquals(
            listOf("walk Here 08:00:00 → Near 08:01:00 / 3 Near 08:01:00 → Far 08:03:00 / walk Far 08:03:00 → There 08:04:00"),
            sooner.find(from, to, time(8, 0)).described(),
        )
        val later = planner(listOf(trip("3", 6 to at(8, 20), 7 to at(8, 22))), stops)
        val first = later.find(from, to, time(8, 0))!!
        assertEquals(
            listOf(walk, "walk Here 08:19:00 → Near 08:20:00 / 3 Near 08:20:00 → Far 08:22:00 / walk Far 08:22:00 → There 08:23:00"),
            first.described(),
        )
        // Only the first page walks; the next one starts after the ride, not the walk.
        assertEquals(OfflineNextPage(time(9, 0)), first.next)
        assertFalse(later.find(from, to, time(8, 0), page = first.next)!!.journeys.any { it.parts.size == 1 })
        // Walking to a stop end goes to its nearest stop.
        assertEquals(
            listOf("walk Here 08:00:00 → Far 08:07:35"),
            planner(emptyList(), stops).find(from, named("Far"), time(8, 0)).described(),
        )
    }

    @Test
    fun aWalkableTripLeavesOutRidesAsSlowAsTheWalkAndLooksFurtherForFasterOnes() {
        // The whole walk is 500 s; a ride walks 60 s to and from it.
        val stops = stops + listOf(stop("Near", 48.5004), stop("Far", 48.5041))
        val from = OfflineTripEnd.Point(48.5000, LON, "Here")
        val to = OfflineTripEnd.Point(48.5045, LON, "There")
        val slow = trip("S", 6 to at(8, 5), 7 to at(8, 15))
        val fast = trip("F", 6 to at(10, 30), 7 to at(10, 32))
        val planner = planner(listOf(slow, fast), stops)
        val ride = "walk Here 10:29:00 → Near 10:30:00 / F Near 10:30:00 → Far 10:32:00 / walk Far 10:32:00 → There 10:33:00"
        assertEquals(listOf("walk Here 08:00:00 → There 08:08:20", ride), planner.find(from, to, time(8, 0)).described())
        // No later page has the slow ride either: they too look on to the fast one.
        assertEquals(listOf(ride), planner.find(from, to, time(8, 4), page = OfflineNextPage(time(8, 4))).described())
        assertEquals(listOf(ride), planner.find(from, to, time(8, 15), arrival = true, page = OfflineNextPage(time(7, 30))).described())
    }

    @Test
    fun noRideIsSearchedWhenWalkingToTheNearestStopsTakesAsLongAsTheWholeWalk() {
        // 200 m apart, each 100 m from its nearest stop: a ride can't be quicker than the 200 s walk.
        val stops = stops + listOf(stop("Near", 48.5991), stop("Far", 48.6027))
        val from = OfflineTripEnd.Point(48.6000, LON, "Here")
        val to = OfflineTripEnd.Point(48.6018, LON, "There")
        val planner = planner(listOf(trip("3", 6 to at(8, 1), 7 to at(8, 2))), stops)
        val first = planner.find(from, to, time(8, 0))!!
        assertEquals(listOf("walk Here 08:00:00 → There 08:03:20"), first.described())
        assertEquals(emptyList<String>(), planner.find(from, to, time(8, 0), page = first.next).described())
    }

    @Test
    fun theWholeWalkGoesToTheNearestPlatformByDistance() {
        // Both platforms are within the minute's walk: the one 30 m away, though listed after the one 50 m away.
        val stops = stops + listOf(stop("Twin", 48.50045, "A"), stop("Twin", 48.50027, "B"))
        val walk = planner(emptyList(), stops).find(OfflineTripEnd.Point(48.5000, LON, "Here"), named("Twin"), time(8, 0))!!
            .journeys.single().parts.single()
        assertEquals("B", walk.endStopCode)
        assertEquals("08:01:00", clock.format(walk.endArrival))
    }

    @Test
    fun aSearchBeforeMidnightCatchesTheNextDaysTripsAWalkAway() {
        // Three journeys within the hour; the next service day's 0:03 one is boarded after the 5 minute walk from home.
        val today = listOf(at(23, 10), at(23, 20), at(23, 30)).map { trip("1", 0 to it, 4 to it + 600) }
        val planner = planner(today, nextDay = listOf(trip("N1", 0 to at(0, 3), 4 to at(0, 13))))
        assertEquals(
            listOf("23:05:00", "23:15:00", "23:25:00", "23:58:00"),
            planner.find(home, named("Gamma"), time(23, 0))!!.journeys.map { clock.format(it.parts.first().startDeparture) },
        )
    }

    @Test
    fun arrivingJustAfterMidnightTakesTheNightTripsOfTheServiceDayBefore() {
        // The service day before runs past midnight: 24:05 is 0:05. From home, 5 minutes' walk from Alpha.
        val night = listOf(trip("N", 0 to at(23, 35), 4 to at(23, 54)), trip("N", 0 to at(24, 5), 4 to at(24, 24)))
        val evening = listOf(trip("1", 0 to at(22, 20), 4 to at(22, 42)))
        val planner = planner(evening + night, serviceDay = day.minusDays(1))
        val arriving = planner.find(home, named("Gamma"), time(0, 37), arrival = true)!!
        // In arrival order, so the latest, closest to the time asked for, come last.
        assertEquals(
            listOf("22:15:00 → 22:42:00", "23:30:00 → 23:54:00", "00:00:00 → 00:24:00"),
            arriving.journeys.map { "${clock.format(it.parts.first().startDeparture)} → ${clock.format(it.parts.last().endArrival)}" },
        )
        assertEquals(OfflineNextPage(time(0, 37)), arriving.next)
        // Leaving before midnight finds them too.
        assertEquals(
            listOf("23:30:00", "00:00:00"),
            planner.find(home, named("Gamma"), time(23, 0, day.minusDays(1)))!!.journeys.map { clock.format(it.parts.first().startDeparture) },
        )
    }

    @Test
    fun aNameTheTimetablesLackTakesTheStopsAroundWhereItWasPicked() {
        val planner = planner(listOf(trip("1", 0 to at(8, 10), 4 to at(8, 30))))
        // No stop of that name: the place it was picked at, with the walk from it.
        assertEquals(
            listOf("walk Suché mýto 08:05:00 → Alpha 08:10:00 / 1 Alpha 08:10:00 → Gamma 08:30:00"),
            planner.find(named("Suché mýto", lat = 48.0973), named("Gamma"), time(8, 0)).described(),
        )
        // Stops around it containing the name count as named.
        assertEquals(
            listOf("1 Alpha 08:10:00 → Gamma 08:30:00"),
            planner.find(named("lph", lat = 48.0973), named("Gamma"), time(8, 0)).described(),
        )
        assertNull(planner.find(named("Nowhere", lat = 49.0), named("Gamma"), time(8, 0)))
    }

    @Test
    fun legsCarryEveryStopWithItsPlatformZoneTimeAndStopId() {
        val trip = TestTrip(
            OfflineTrip("city", "t1", "1", 0, "Gamma", lowFloor = true),
            OfflineTripTimes(
                intArrayOf(0, 2, 4), intArrayOf(at(8, 0), at(8, 5), at(8, 12)), intArrayOf(at(8, 0), at(8, 4), at(8, 10)),
                booleanArrayOf(false, true, false),
            ),
        )
        val beta = Stop(42, 7, "Beta", "", "", 0, 48.2, LON, PlatformLabels().apply { add(PlatformLabel("x", "A")) })
        val journey = planner(listOf(trip)).find(named("Alpha"), named("Gamma"), time(7, 55), stops = listOf(beta))!!.journeys.single()
        assertEquals(listOf("100", "101", "102"), journey.zones)
        val part = journey.parts.single()
        assertEquals(true, part.lowFloor)
        assertEquals("Gamma", part.tripHeadsign)
        // The trip leaves each stop at its departure, and arrives at the last one.
        assertEquals(
            listOf("Alpha A 08:00:00 100 false null", "Beta A 08:05:00 101 true 42", "Gamma null 08:10:00 102 false null"),
            part.stops!!.map { "${it.name} ${it.platform} ${clock.format(it.time)} ${it.zone} ${it.isRequestStop} ${it.stopId}" },
        )
    }

    @Test
    fun aWalkToAStopKeepsItsStationSoOnlyAPlaceIsAPoint() {
        // Gamma has no platform letter; the stops list knows its station.
        val gamma = Stop(5, 77, "Gamma", "", "", 0, 48.3, LON, null)
        val here = OfflineTripEnd.Point(48.3005, LON, "Here")
        val walk = planner(emptyList()).find(here, named("Gamma", 48.3), time(8, 0), stops = listOf(gamma))!!.journeys.single().parts.single()
        assertEquals("walk Here 08:00:00 → Gamma 08:01:00", describe(Journey("o-1", listOf(walk), null)))
        assertEquals(listOf(null, 77), listOf(walk.startStationId, walk.endStationId))
        assertNull("A stop, not a place", journeyEndPlace(walk))
        val back = planner(emptyList()).find(named("Gamma", 48.3), here, time(8, 0), stops = listOf(gamma))!!.journeys.single().parts.single()
        assertEquals(listOf(77, null), listOf(back.startStationId, back.endStationId))
        assertEquals("Here", journeyEndPlace(back)?.name)
    }

    @Test
    fun overtakingTripsRideOnRoutesOfTheirOwn() {
        val trips = listOf(
            trip("S", 0 to at(8, 0), 2 to at(8, 30), 4 to at(9, 0)),
            trip("E", 0 to at(8, 5), 2 to at(8, 15), 4 to at(8, 25)),
        )
        assertEquals(2, buildDay(serviceDayStart(day), stops.size, trips.map { it.trip }, trips.map { it.times }).routes.size)
        assertEquals(
            listOf("E Alpha 08:05:00 → Gamma 08:25:00"),
            planner(trips).find(named("Alpha"), named("Gamma"), time(7, 55)).described(),
        )
    }

    @Test
    fun serviceDaysCountFromNoonMinusTwelveHoursOnClockChangeDays() {
        assertEquals(Instant.parse("2026-12-13T23:00:00Z"), serviceDayStart(day))
        // 25 hours: from 1:00 summer time; 23 hours: from 23:00 the day before.
        assertEquals(Instant.parse("2026-10-24T23:00:00Z"), serviceDayStart(LocalDate.of(2026, 10, 25)))
        assertEquals(Instant.parse("2026-03-28T22:00:00Z"), serviceDayStart(LocalDate.of(2026, 3, 29)))

        val autumn = LocalDate.of(2026, 10, 25)
        val planner = planner(listOf(trip("N", 0 to at(1, 30), 4 to at(2, 0)), trip("1", 0 to at(10, 0), 4 to at(10, 20))), serviceDay = autumn)
        // 1:30 of the service day is 2:30 summer time, before the clocks go back at 3:00 (local midnight would say 1:30).
        val night = planner.find(named("Alpha"), named("Gamma"), Instant.parse("2026-10-25T00:00:00Z"))!!.journeys
        assertEquals(Instant.parse("2026-10-25T00:30:00Z"), night.first().parts.first().startDeparture)
        val morning = planner.find(named("Alpha"), named("Gamma"), time(9, 55, autumn))!!.journeys
        assertEquals(listOf(Instant.parse("2026-10-25T09:00:00Z")), morning.map { it.parts.first().startDeparture })

        val spring = LocalDate.of(2026, 3, 29)
        val springPlanner = planner(listOf(trip("1", 0 to at(10, 0), 4 to at(10, 20))), serviceDay = spring)
        assertEquals(
            listOf(Instant.parse("2026-03-29T08:00:00Z")),
            springPlanner.find(named("Alpha"), named("Gamma"), time(9, 55, spring))!!.journeys.map { it.parts.first().startDeparture },
        )
    }

    @Test
    fun footpathsWalkTheStraightLineAtAMeterASecond() {
        val footpaths = buildFootpaths(stops, 10)
        assertEquals(600, footpaths.limitSeconds)
        assertEquals(listOf(1), footpaths.stops[0].toList())
        assertEquals(listOf(100), footpaths.seconds[0].toList())
        assertEquals(listOf(2), footpaths.stops[3].toList())
        assertEquals(emptyList<Int>(), footpaths.stops[4].toList())
        assertEquals(emptyList<Int>(), buildFootpaths(stops, 0).stops[0].toList())
        // A minute at least.
        assertEquals(60, OfflineWalk.seconds(10.0))
        assertEquals(599, OfflineWalk.seconds(599.9))
    }

    @Test
    fun trainsAreCoveredUntilTheLastDayOfTheirFeed() {
        assertTrue(coversTrains(Instant.parse("2026-12-12T22:59:00Z"), "20261212"))
        // Midnight of 13 December in Bratislava.
        assertFalse(coversTrains(Instant.parse("2026-12-12T23:00:00Z"), "20261212"))
        assertTrue(coversTrains(Instant.parse("2027-06-01T08:00:00Z"), null))
    }

    @Test
    fun offlineListsSortByDepartureOrForArriveByByArrivalThenTheLaterDeparture() {
        fun journey(id: String, departure: Int, arrival: Int) =
            Journey(id, listOf(Part(null, null, null, null, time(8, departure), time(8, arrival), 3, null, "1")), null)
        val journeys = listOf(journey("a", 0, 30), journey("b", 10, 20), journey("c", 5, 20))
        assertEquals(listOf("a", "c", "b"), sortedOfflineJourneys(journeys, ArrivalDeparture.DEPARTURE).map { it.id })
        assertEquals(listOf("b", "c", "a"), sortedOfflineJourneys(journeys, ArrivalDeparture.ARRIVAL).map { it.id })
    }
}
