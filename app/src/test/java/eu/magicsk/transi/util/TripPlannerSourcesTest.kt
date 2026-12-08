package eu.magicsk.transi.util

import eu.magicsk.transi.adapters.tripPlannerPages
import eu.magicsk.transi.data.models.ArrivalDeparture
import eu.magicsk.transi.data.models.Journey
import eu.magicsk.transi.data.models.Part
import eu.magicsk.transi.data.models.RecentTripSearch
import eu.magicsk.transi.data.models.ServerTripAnswer
import eu.magicsk.transi.data.models.decodeServerTrip
import eu.magicsk.transi.data.models.hasTripExpired
import eu.magicsk.transi.data.models.restoredSearch
import eu.magicsk.transi.data.models.withPlaces
import eu.magicsk.transi.data.models.TripAlternativeSearch
import eu.magicsk.transi.data.models.TripMissed
import eu.magicsk.transi.data.models.TripText
import eu.magicsk.transi.data.models.offer
import eu.magicsk.transi.data.models.alternatives
import eu.magicsk.transi.data.models.withJourneys
import eu.magicsk.transi.data.models.decodeRecentSearches
import eu.magicsk.transi.data.models.reopenedTime
import eu.magicsk.transi.data.models.searchRunsAt
import eu.magicsk.transi.data.remote.responses.Stop
import eu.magicsk.transi.data.remote.responses.idsbk.StopGps
import eu.magicsk.transi.repository.dueRides
import eu.magicsk.transi.timetable.OfflineTripEnd
import eu.magicsk.transi.view_models.TripPlannerState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** Our server as the main planner, its backups, point ends, the New trip page and reopened "Now" searches. */
class TripPlannerSourcesTest {
    private fun part(start: String, end: String, line: String?, from: String, to: String, type: Int = 3) =
        Part(from, to, null, null, Instant.parse(start), Instant.parse(end), type, null, line)

    private fun journey(id: String, vararg parts: Part) = Journey(id, parts.toList(), null)

    private fun stop(id: Int, lat: Double = 48.1, lng: Double = 17.1, stationId: Int = id + 1000) =
        Stop(id, stationId, "Stop $id", "", "bus", 0, lat, lng, null)

    private val currentLocation = Stop(0, 0, "Current location", "", "location", 0, 0.0, 0.0, null)
    private val server = journey("s-1", part("2026-12-07T17:00:00Z", "2026-12-07T17:20:00Z", "72", "A", "B"))
    private val offline = journey("o-1", part("2026-12-07T17:05:00Z", "2026-12-07T17:25:00Z", "72", "A", "B"))
    private val raptor = journey("r-1", part("2026-12-07T17:10:00Z", "2026-12-07T17:30:00Z", "72", "A", "B"))

    /** Runs [planFirstPage] with these answers, listing the sources asked in order. */
    private fun plan(
        offlineFirst: Boolean = false,
        offlineReady: Boolean = false,
        offlineAnswer: List<Journey>? = listOf(offline),
        serverAnswer: ServerTripAnswer = ServerTripAnswer.Journeys(listOf(server)),
        onlineAnswer: PlannerAnswer.Online = PlannerAnswer.Online(true, listOf(raptor), emptyList()),
    ): Pair<PlannerAnswer, List<String>> {
        val asked = mutableListOf<String>()
        val answer = runBlocking {
            planFirstPage(
                offlineFirst, offlineReady,
                offline = { asked += "offline"; offlineAnswer?.let { PlannerAnswer.Planned(it) } },
                server = { asked += "server"; serverAnswer },
                online = { asked += "online"; onlineAnswer },
            )
        }
        return answer to asked
    }

    @Test
    fun theOfflineTimetablesGoFirstWhenOnReadyLatestAndWithTrains() {
        assertEquals(PlannerAnswer.Planned(listOf(offline)) to listOf("offline"), plan(offlineFirst = true, offlineReady = true))
        assertEquals(
            "Empty is their answer, as on iOS",
            PlannerAnswer.Planned(emptyList()) to listOf("offline"),
            plan(offlineFirst = true, offlineReady = true, offlineAnswer = emptyList()),
        )
        assertEquals(
            "Without a stop they know, the server plans",
            PlannerAnswer.Planned(listOf(server)) to listOf("offline", "server"),
            plan(offlineFirst = true, offlineReady = true, offlineAnswer = null),
        )
    }

    @Test
    fun otherwiseOurServerPlans() {
        assertEquals(PlannerAnswer.Planned(listOf(server)) to listOf("server"), plan(offlineReady = true))
    }

    @Test
    fun aServerNotReachedHandsOverToTheOfflineTimetablesElseTheOnlinePlanners() {
        assertEquals(
            PlannerAnswer.Planned(listOf(offline)) to listOf("server", "offline"),
            plan(offlineReady = true, serverAnswer = ServerTripAnswer.Unreachable),
        )
        val (answer, asked) = plan(offlineReady = false, serverAnswer = ServerTripAnswer.Unreachable)
        assertEquals(listOf("server", "online"), asked)
        assertEquals(listOf(raptor), (answer as PlannerAnswer.Online).raptor)
    }

    @Test
    fun aServerThatCantPlanTheTripLeavesItToTheOnlinePlannersThenTheOfflineTimetables() {
        for (reply in listOf(ServerTripAnswer.Unplannable, ServerTripAnswer.Journeys(emptyList()))) {
            assertEquals(listOf("server", "online"), plan(offlineReady = true, serverAnswer = reply).second)
            val nothingOnline = PlannerAnswer.Online(true, emptyList(), emptyList())
            assertEquals(
                PlannerAnswer.Planned(listOf(offline)) to listOf("server", "online", "offline"),
                plan(offlineReady = true, serverAnswer = reply, onlineAnswer = nothingOnline),
            )
            assertEquals(
                "Without the offline timetables, the online planners' empty answer",
                nothingOnline to listOf("server", "online"),
                plan(offlineReady = false, serverAnswer = reply, onlineAnswer = nothingOnline),
            )
        }
    }

    @Test
    fun theServerReplyDecodesWithItsReferenceDateTimes() {
        val json = """{"journeys":[{"id":"s-1","parts":[
            {"start_stop_name":"Current location","end_stop_name":"Hronská","end_stop_code":"B","start_departure":818355600,
             "end_arrival":818355705.5,"route_type":64,"trip_headsign":"Walk","start_stop_gps":{"lon":17.21,"lat":48.13},
             "end_stop_gps":{"lon":17.2097,"lat":48.1358}},
            {"start_stop_name":"Hronská","end_stop_name":"Stn. Vrakuňa","start_stop_code":"B","start_departure":818355705,
             "end_arrival":818355870,"route_type":3,"trip_headsign":"Astronomická","route_short_name":"67","low_floor":true,
             "stops":[{"name":"Hronská","platform":"B","time":818355705,"zone":"101","is_request_stop":true,"stop_id":94}]}
            ],"zones":["101"]}]}"""
        val journeys = decodeServerTrip(json)!!
        val (walk, ride) = journeys.single().parts
        assertTrue(journeys.single().isServer)
        assertEquals(Instant.parse("2026-12-07T17:00:00Z"), walk.startDeparture)
        assertEquals(Instant.parse("2026-12-07T17:01:45.500Z"), walk.endArrival)
        assertTrue(walk.isWalk)
        assertEquals(StopGps(lon = 17.21, lat = 48.13), walk.startStopGps)
        assertEquals(listOf("67", "Astronomická", "B"), listOf(ride.routeShortName, ride.tripHeadsign, ride.startStopCode))
        assertEquals(true, ride.lowFloor)
        val rideStop = ride.stops!!.single()
        assertEquals(94, rideStop.stopId)
        assertTrue(rideStop.isRequestStop)

        assertEquals(emptyList<Journey>(), decodeServerTrip("""{"journeys":[]}"""))
        assertNull("A 404's error", decodeServerTrip("""{"error":"Unknown stop: X"}"""))
        assertNull("A journey without its times", decodeServerTrip("""{"journeys":[{"id":"s-1","parts":[{"route_type":3}]}]}"""))
        assertNull(decodeServerTrip("<html>Bad gateway</html>"))
    }

    @Test
    fun theServerQueryHasTheSettingsAndPointsAndPagesOn() {
        val from = PlannerEnd("Current location", stop(1), StopGps(lon = 17.123456789, lat = 48.1))
        val to = PlannerEnd("Hronská", stop(2))
        val date = Instant.parse("2026-12-07T17:00:00Z")
        assertEquals(
            mapOf(
                "from" to "Current location", "to" to "Hronská", "from_lat" to "48.100000", "from_lon" to "17.123457",
                "date" to "2026-12-07T18:00:00+01:00", "mode" to "departure", "max_transfers" to "3", "max_walk" to "15",
                "min_change" to "1",
            ),
            serverTripQuery(from, to, date, ArrivalDeparture.DEPARTURE, 3, 15, 1),
        )
        val next = serverTripQuery(to, from, date, ArrivalDeparture.ARRIVAL, 3, 15, 1, continuing = true)
        assertEquals("48.100000", next["to_lat"])
        assertEquals("arrival", next["mode"])
        assertEquals("2026-12-07T18:00:00+01:00", next["arriving_after"])
        assertEquals("true", next["continuing"])
    }

    @Test
    fun pointEndsPlanFromTheirPositionAndTheNearestStopWithAStation() {
        val stops = listOf(stop(-1), stop(1, 48.20, 17.20), stop(2, 48.15, 17.15, stationId = 0), stop(3, 48.16, 17.16))
        val here = StopGps(lon = 17.15, lat = 48.15)
        val end = plannerEnd(currentLocation, here, stops, "Current location")!!
        assertEquals(PlannerEnd("Current location", stops[3], here), end)
        assertNull("No fix yet", plannerEnd(currentLocation, null, stops, "Current location"))
        val place = placeStop("Eurovea", "Bratislava", 48.1405, 17.1245)
        assertTrue(place.isPlace && place.isPoint && !place.isActualLocation)
        assertEquals("Its name, its position", PlannerEnd("Eurovea", stops[3], StopGps(lon = 17.1245, lat = 48.1405)), plannerEnd(place, here, stops, "x"))
        assertEquals("A stop is itself", PlannerEnd("Stop 1", stops[1]), plannerEnd(stops[1], here, stops, "x"))
    }

    @Test
    fun placesKeepTheirIdBelowTheStopsAndTheCurrentLocation() {
        val place = placeStop("Eurovea", "", 48.1405, 17.1245)
        assertEquals(placeStop("Other name", "", 48.1405, 17.1245).id, place.id)
        assertTrue(place.id < -1)
        assertFalse(place.id == placeStop("Eurovea", "", 48.1406, 17.1245).id)
    }

    @Test
    fun aPointFieldNamesTheStopOnlyAPlannerThatTakesStopsPlannedWith() {
        val walkFirst = journey(
            "s-2", part("2026-12-07T17:00:00Z", "2026-12-07T17:05:00Z", null, "Current location", "Hronská", type = 64),
            part("2026-12-07T17:05:00Z", "2026-12-07T17:20:00Z", "67", "Hronská", "Zochova"),
        )
        assertNull("Our server walks from the point", plannedStopName(currentLocation, listOf(walkFirst), isFrom = true))
        assertNull(
            "So do the offline timetables",
            plannedStopName(currentLocation, listOf(walkFirst.copy(id = "o-2")), isFrom = true),
        )
        assertEquals("Hronská", plannedStopName(currentLocation, listOf(journey("r-2", walkFirst.parts[1])), isFrom = true))
        assertEquals("Zochova", plannedStopName(placeStop("Eurovea", "", 48.14, 17.12), listOf(journey("i-2", walkFirst.parts[1])), isFrom = false))
        assertNull("Before any journeys", plannedStopName(currentLocation, null, isFrom = true))
        assertNull("A stop is named as it is", plannedStopName(stop(1), listOf(raptor), isFrom = true))
    }

    @Test
    fun onlinePlannersDropChangesTooShortUnlessNoneIsLongEnough() {
        val tight = journey(
            "r-tight", part("2026-12-07T17:00:00Z", "2026-12-07T17:10:00Z", "72", "A", "B"),
            part("2026-12-07T17:10:30Z", "2026-12-07T17:20:00Z", "73", "B", "C"),
        )
        val roomy = journey(
            "r-roomy", part("2026-12-07T17:00:00Z", "2026-12-07T17:10:00Z", "72", "A", "B"),
            part("2026-12-07T17:13:00Z", "2026-12-07T17:20:00Z", "74", "B", "C"),
        )
        assertEquals(listOf(roomy, raptor), withTimeToChange(listOf(tight, roomy, raptor), minimum = 1))
        assertEquals(listOf(tight, roomy, raptor), withTimeToChange(listOf(tight, roomy, raptor), minimum = 0))
        assertEquals("None has 5 min: all of them", listOf(tight, roomy), withTimeToChange(listOf(tight, roomy), minimum = 5))
    }

    @Test
    fun theNewTripPageIsLastAndCurrentUntilASearchHasBothEnds() {
        val recents = listOf(2, 1).map { RecentTripSearch(stop(it), stop(it + 10), ArrivalDeparture.DEPARTURE, Instant.EPOCH, false) }
        val fresh = tripPlannerPages(TripPlannerState(from = currentLocation, recents = recents))
        assertEquals(listOf("1:11", "2:12", "new"), fresh.map { it.searchId })
        assertEquals("A fresh start: the New trip page", listOf(false, false, true), fresh.map { it.isCurrent })

        val newest = tripPlannerPages(TripPlannerState(from = stop(2), to = stop(12), recents = recents))
        assertEquals(listOf(false, true, false), newest.map { it.isCurrent })
        val searching = tripPlannerPages(TripPlannerState(from = stop(3), to = stop(13), loading = true, recents = recents))
        assertEquals("Before it is a recent, after the recents", listOf("1:11", "2:12", "3:13", "new"), searching.map { it.searchId })
        assertTrue(searching[2].isCurrent && searching[2].loading)
        assertEquals(listOf("new"), tripPlannerPages(TripPlannerState()).map { it.searchId })
    }

    @Test
    fun aReopenedNowSearchShowsItsTimeButPlansFromNow() {
        val searched = Instant.parse("2026-12-07T08:00:00Z")
        val now = Instant.parse("2026-12-07T17:00:00Z")
        val nowSearch = RecentTripSearch(stop(1), stop(2), ArrivalDeparture.DEPARTURE, searched, arrivalDepartureCustomDate = false)
        val shown = nowSearch.reopenedTime(hasJourneys = true, now)
        assertEquals(searched, shown.date)
        assertTrue(shown.customDate && shown.restoredNow)
        assertEquals("Searched again: from now", now to false, searchRunsAt(shown.date, shown.customDate, shown.restoredNow, now))
        assertEquals(
            "Its journeys expired: from now at once",
            now to false, nowSearch.reopenedTime(hasJourneys = false, now).let { it.date to it.customDate },
        )

        val atTime = nowSearch.copy(arrivalDepartureCustomDate = true).reopenedTime(hasJourneys = false, now)
        assertEquals(searched to true, searchRunsAt(atTime.date, atTime.customDate, atTime.restoredNow, now))
    }

    @Test
    fun plannedPagesMoveOnLikeIos() {
        val date = Instant.parse("2026-12-07T17:00:00Z")
        assertEquals(
            "After the last departure, at least an hour on",
            Instant.parse("2026-12-07T18:00:00Z"), nextPlannedDate(date, listOf(server), ArrivalDeparture.DEPARTURE, false),
        )
        val late = journey("s-late", part("2026-12-07T19:00:00Z", "2026-12-07T19:20:00Z", "72", "A", "B"))
        assertEquals(Instant.parse("2026-12-07T19:00:01Z"), nextPlannedDate(date, listOf(late), ArrivalDeparture.DEPARTURE, false))
        assertEquals("Nothing found: the widest window", date.plusSeconds(8 * 3600), nextPlannedDate(date, emptyList(), ArrivalDeparture.DEPARTURE, true))
        val early = journey("s-early", part("2026-12-07T16:30:00Z", "2026-12-07T16:50:00Z", "72", "A", "B"))
        assertEquals("Arrive-by: from the time asked", date, nextPlannedDate(date, listOf(early), ArrivalDeparture.ARRIVAL, false))
        assertEquals("or after a later arrival", Instant.parse("2026-12-07T17:20:00Z"), nextPlannedDate(date, listOf(server), ArrivalDeparture.ARRIVAL, false))
        assertEquals(date.plusSeconds(3600), nextPlannedDate(date, listOf(server), ArrivalDeparture.ARRIVAL, true))
    }

    @Test
    fun liveDelaysFollowFirstRidesLeavingWithinTheHour() {
        val now = Instant.parse("2026-12-07T17:00:00Z")
        val walkThenRide = journey(
            "s-walk", part("2026-12-07T16:55:00Z", "2026-12-07T17:05:00Z", null, "Here", "A", type = 64),
            part("2026-12-07T17:05:00Z", "2026-12-07T17:20:00Z", "72", "A", "B"),
        )
        val later = journey("s-later", part("2026-12-07T18:30:00Z", "2026-12-07T18:50:00Z", "72", "A", "B"))
        val left = journey("s-left", part("2026-12-07T16:58:00Z", "2026-12-07T17:20:00Z", "72", "A", "B"))
        assertEquals(listOf("s-walk"), dueRides(listOf(later, walkThenRide, left), now, emptyMap()).map { it.first.id })
        assertEquals(walkThenRide.parts[1], dueRides(listOf(walkThenRide), now, emptyMap()).single().second)
        assertEquals("Running 3 min late, it hasn't left", listOf("s-left"), dueRides(listOf(left), now, mapOf("s-left" to 180)).map { it.first.id })
    }

    @Test
    fun pointEndsGoToTheOfflineTimetablesAsPoints() {
        val here = StopGps(lon = 17.15, lat = 48.15)
        assertEquals(
            OfflineTripEnd.Point(48.15, 17.15, "Current location"),
            PlannerEnd("Current location", stop(3), here).offlineEnd,
        )
        assertEquals(OfflineTripEnd.Named(stop(1)), PlannerEnd("Stop 1", stop(1)).offlineEnd)
    }

    @Test
    fun aFollowedTripToAPlaceLooksForOtherConnectionsToThatPlace() {
        val toPlace = part("2026-12-07T17:20:00Z", "2026-12-07T17:29:00Z", null, "Dunajská", "Pribinova 8", type = 64)
            .copy(endStopGps = StopGps(lon = 17.1245, lat = 48.1405))
        val end = journeyEndPlace(toPlace)!!
        assertTrue(end.isPlace)
        assertEquals(listOf("Pribinova 8", "48.1405", "17.1245"), listOf(end.name, end.lat.toString(), end.lng.toString()))
        assertNull("A ride ends at a stop", journeyEndPlace(raptor.parts.last()))
        assertNull("A walk without a position", journeyEndPlace(toPlace.copy(endStopGps = null)))

        // Its point goes to the planners that take one, so the last walk stays.
        val stops = listOf(stop(5, 48.141, 17.123))
        val placeEnd = plannerEnd(end, null, stops, end.name)!!
        assertEquals(StopGps(lon = 17.1245, lat = 48.1405), placeEnd.point)
        assertEquals("Pribinova 8", serverTripQuery(PlannerEnd("Stop 1", stop(1)), placeEnd, Instant.EPOCH, ArrivalDeparture.DEPARTURE, 3, 15, 1)["to"])
        assertEquals("48.140500", serverTripQuery(PlannerEnd("Stop 1", stop(1)), placeEnd, Instant.EPOCH, ArrivalDeparture.DEPARTURE, 3, 15, 1)["to_lat"])
    }

    @Test
    fun alternativesListTheSourcesJourneysSoonestFirst() {
        val later = journey("o-later", part("2026-12-07T18:00:00Z", "2026-12-07T18:20:00Z", "72", "A", "B"))
        assertEquals(listOf("o-1", "o-later"), plannedJourneys(PlannerAnswer.Planned(listOf(later, offline)), ArrivalDeparture.DEPARTURE).map { it.id })
        assertEquals(
            listOf("i-1", "r-1"),
            plannedJourneys(
                PlannerAnswer.Online(true, listOf(raptor), listOf(journey("i-1", part("2026-12-07T17:01:00Z", "2026-12-07T17:21:00Z", "73", "A", "B")))),
                ArrivalDeparture.DEPARTURE,
            ).map { it.id },
        )
    }

    @Test
    fun offlinePagesMergeInTheirOrderWithoutRepeats() {
        val first = journey("o-a", part("2026-12-07T17:00:00Z", "2026-12-07T17:40:00Z", "72", "A", "B"))
        val again = journey("o-again", part("2026-12-07T17:00:00Z", "2026-12-07T17:40:00Z", "72", "A", "B"))
        val leavesLaterArrivesSooner = journey("o-b", part("2026-12-07T17:10:00Z", "2026-12-07T17:30:00Z", "39", "A", "B"))
        val nextPage = journey("o-c", part("2026-12-07T17:30:00Z", "2026-12-07T17:50:00Z", "72", "A", "B"))
        assertEquals(
            "Arrive-by: by arrival, so the next page lists below",
            listOf("o-b", "o-a", "o-c"),
            mergePlannedJourneys(listOf(leavesLaterArrivesSooner, first), listOf(again, nextPage), ArrivalDeparture.ARRIVAL).map { it.id },
        )
        assertEquals(
            listOf("o-a", "o-b", "o-c"),
            mergePlannedJourneys(listOf(first, leavesLaterArrivesSooner), listOf(nextPage, again), ArrivalDeparture.DEPARTURE).map { it.id },
        )
    }

    @Test
    fun journeysThatExpiredWhileTheAppRanAreSearchedAgain() {
        val saved = Instant.parse("2026-12-07T08:00:00Z")
        assertFalse(hasTripExpired(saved, 24, saved.plusSeconds(23 * 3600)))
        assertTrue(hasTripExpired(saved, 24, saved.plusSeconds(24 * 3600)))
        assertFalse("Forever", hasTripExpired(saved, -1, saved.plusSeconds(1000 * 3600)))
        assertFalse("Until the app restarts", hasTripExpired(saved, 0, saved.plusSeconds(1000 * 3600)))
    }

    @Test
    fun tripsToDifferentAddressesOnTheSameBusAreDifferentTrips() {
        val ride = part("2026-12-07T17:00:00Z", "2026-12-07T17:20:00Z", "72", "A", "B")
        fun walk(from: String, to: String, gps: StopGps) =
            part("2026-12-07T17:20:00Z", "2026-12-07T17:25:00Z", null, from, to, type = 64).copy(startStopGps = gps, endStopGps = gps)
        fun to(place: Stop) = listOf(journey("s-${place.name}", ride, walk("B", place.name, StopGps(lon = place.lng, lat = place.lat))))
            .withPlaces(stop(1), place).single()
        val home = placeStop("Home", "", 48.14, 17.12)
        val work = placeStop("Work", "", 48.15, 17.12)
        assertEquals("The same rides", to(home).sameRidesKey, to(work).sameRidesKey)
        assertFalse(to(home).tripKey == to(work).tripKey)
        assertEquals(to(home).tripKey, to(home).copy(id = "o-again").tripKey)

        // From where the rider stood: a few meters further the next time, still the same trip.
        fun fromHere(lat: Double) = listOf(journey("s-here", walk("Current location", "A", StopGps(lon = 17.1, lat = lat)), ride))
            .withPlaces(currentLocation, stop(2)).single()
        assertEquals(fromHere(48.1486).tripKey, fromHere(48.1491).tripKey)
        // A stop's position filled in later, and a trip saved before places were kept.
        val saved = journey("r-1", ride, walk("B", "Stop 2", StopGps(lon = 0.0, lat = 0.0)).copy(endStopGps = null))
        assertEquals(saved.tripKey, saved.copy(parts = saved.parts.map { it.copy(endStopGps = StopGps(lon = 17.2, lat = 48.13)) }).tripKey)
        assertEquals(journey("r-2", ride).tripKey, journey("r-3", ride).tripKey)
    }

    @Test
    fun aWalkToAStopIsNotAPlaceButAPlaceNamedLikeAStopIs() {
        val toStop = part("2026-12-07T17:20:00Z", "2026-12-07T17:25:00Z", null, "B", "Hronská", type = 64)
            .copy(endStopGps = StopGps(lon = 17.2, lat = 48.13))
        assertNull("Its platform", journeyEndPlace(toStop.copy(endStopCode = "A")))
        assertNull("Its station", journeyEndPlace(toStop.copy(endStationId = 1386)))
        assertEquals("A place named like the stop", "Hronská", journeyEndPlace(toStop)?.takeIf { it.isPlace }?.name)
    }

    @Test
    fun walkingTheWholeWayIsAnotherConnectionLeavingThisMinute() {
        val missedFrom = journey("s-trip", part("2026-12-07T17:00:00Z", "2026-12-07T17:20:00Z", "72", "A", "B"))
        // 390 s on foot, found a while ago.
        val walk = journey("s-walk", part("2026-12-07T16:50:00Z", "2026-12-07T16:56:30Z", null, "A", "Pribinova 8", type = 64))
        fun walkAt(now: String) = missedFrom.alternatives(listOf(walk, raptor), 0, Instant.parse(now)).others.single().parts.single()
        val onMinute = walkAt("2026-12-07T17:04:00Z")
        assertEquals(
            "On a whole minute: leaves then",
            listOf(Instant.parse("2026-12-07T17:04:00Z"), Instant.parse("2026-12-07T17:10:30Z")),
            listOf(onMinute.startDeparture, onMinute.endArrival),
        )
        val within = walkAt("2026-12-07T17:04:40Z")
        assertEquals("Shown leaving the next minute", Instant.parse("2026-12-07T17:05:00Z"), within.startDeparture)
        assertTrue("Never arriving sooner than it can", within.endArrival >= Instant.parse("2026-12-07T17:04:40Z").plusSeconds(390))
        assertEquals("The same within the minute", within, walkAt("2026-12-07T17:04:01Z"))
        assertEquals("Then the next minute", Instant.parse("2026-12-07T17:06:00Z"), walkAt("2026-12-07T17:05:20Z").startDeparture)
        assertEquals(listOf("r-1"), missedFrom.alternatives(listOf(walk, raptor), 0, Instant.parse("2026-12-07T17:04:00Z")).sameRoute.map { it.id })

        assertEquals(listOf<Any>(6, "Pribinova 8"), (walk.offer(asking = false) as TripText.Res).args)
        val oneStep = journey("s-step", part("2026-12-07T17:00:00Z", "2026-12-07T17:00:20Z", null, "A", "B", type = 64))
        assertEquals("Never 0 min", 1, (oneStep.offer(asking = false) as TripText.Res).args[0])
    }

    @Test
    fun aBusArrivingFirstRanksAboveWalking() {
        val missedFrom = journey("s-trip", part("2026-12-07T07:30:00Z", "2026-12-07T07:50:00Z", "72", "A", "B"))
        // 6½ min on foot at 08:40:40 really arrives 08:47:10; the bus arrives 08:47.
        val walk = journey("s-walk", part("2026-12-07T07:00:00Z", "2026-12-07T07:06:30Z", null, "A", "Pribinova 8", type = 64))
        val bus = journey("s-bus", part("2026-12-07T07:42:00Z", "2026-12-07T07:47:00Z", "83", "A", "Pribinova"))
        val alternatives = missedFrom.alternatives(listOf(walk, bus), 0, Instant.parse("2026-12-07T07:40:40Z"))
        assertEquals(listOf("s-bus", "s-walk"), alternatives.others.map { it.id })
        assertEquals("s-bus", alternatives.best?.id)
    }

    @Test
    fun onlyWalkingLeftSearchesAgainForARide() {
        val missedFrom = journey("s-trip", part("2026-12-07T17:00:00Z", "2026-12-07T17:20:00Z", "72", "A", "B"))
        val walk = journey("s-walk", part("2026-12-07T17:00:00Z", "2026-12-07T17:06:30Z", null, "A", "Pribinova 8", type = 64))
        val missed = TripMissed(part = 0, boarded = false)
        val start = Instant.parse("2026-12-07T17:00:00Z")
        val search = TripAlternativeSearch()
        search.start(missed, start)
        search.receive(listOf(walk), missed)
        assertFalse("Not before 2 minutes", search.offer(missed, missedFrom, start.plusSeconds(60)).search)
        assertTrue("Only walking left: again", search.offer(missed, missedFrom, start.plusSeconds(121)).search)
        search.receive(listOf(walk, journey("r-later", part("2026-12-07T17:10:00Z", "2026-12-07T17:25:00Z", "73", "A", "B"))), missed)
        assertFalse("A ride is left", search.offer(missed, missedFrom, start.plusSeconds(121)).search)
    }

    @Test
    fun aRefreshedRecentKeepsTheTimeAndPlaceItRanAt() {
        val yesterday = Instant.parse("2026-12-06T17:00:00Z")
        val now = Instant.parse("2026-12-07T17:00:00Z")
        val here = StopGps(lon = 17.1077, lat = 48.1486)
        val recent = RecentTripSearch(currentLocation, stop(2), ArrivalDeparture.DEPARTURE, yesterday, false)
            .withJourneys(listOf(server), now, now, here, null)
        assertEquals(now, recent.arrivalDepartureDate)
        assertEquals(here, recent.fromPoint)
        assertEquals("Its next pages plan from there", PlannerEnd("Current location", stop(3, 48.15, 17.11), here),
            plannerEnd(currentLocation, recent.fromPoint, listOf(stop(3, 48.15, 17.11)), "Current location"))
        val older = """[{"from":{"id":1,"station_id":1001,"name":"Stop 1","city":"","type":"bus","trips_count":0,"lat":48.1,"lng":17.1},
            "to":{"id":2,"station_id":1002,"name":"Stop 2","city":"","type":"bus","trips_count":0,"lat":48.1,"lng":17.1},
            "arrivalDeparture":"departure","arrivalDepartureDate":"2026-12-06T17:00:00Z","arrivalDepartureCustomDate":false}]"""
        assertNull("Saved before points were kept", decodeRecentSearches(older).single().fromPoint)
    }

    @Test
    fun aSearchRestoredAfterTheProcessDiedPagesOnFromWhereItWasSearched() {
        val searched = Instant.parse("2026-12-07T17:00:00Z")
        val here = StopGps(lon = 17.1077, lat = 48.1486)
        val killed = RecentTripSearch(currentLocation, stop(2), ArrivalDeparture.DEPARTURE, searched, false)
        val stored = listOf(killed.withJourneys(listOf(server), searched, searched, here, null))
        val restored = restoredSearch(killed, stored)
        assertEquals(here, restored.fromPoint)
        assertEquals(listOf(server), restored.trip)
        assertEquals("Not stored: as saved", killed, restoredSearch(killed, emptyList()))
    }

    @Test
    fun aTripToAnAddressReplansToThatAddressAfterAStopOnlyFallback() {
        val place = placeStop("Pribinova 8", "Bratislava", 48.1405, 17.1245)
        val dunajska = Stop(7, 1407, "Dunajská", "", "bus", 0, 48.1430, 17.1200, null)
        // The server was down: the R-API ended the trip at the stop nearest the address.
        val fallback = listOf(journey("r-1", part("2026-12-07T17:00:00Z", "2026-12-07T17:15:00Z", "61", "A", "Dunajská")))
            .withPlaces(stop(1), place).single()
        val destination = journeyDestination(fallback, listOf(dunajska))!!
        assertTrue(destination.isPlace)
        assertEquals(listOf("Pribinova 8", "48.1405", "17.1245"), listOf(destination.name, destination.lat.toString(), destination.lng.toString()))

        // The other connections found to it are the same trips as the planner's to that address.
        val ride = part("2026-12-07T17:20:00Z", "2026-12-07T17:30:00Z", "61", "A", "Dunajská")
        val walk = part("2026-12-07T17:30:00Z", "2026-12-07T17:36:00Z", null, "Dunajská", "Pribinova 8", type = 64)
        val found = listOf(journey("s-alt", ride, walk)).withPlaces(stop(1), destination).single()
        val planned = listOf(journey("s-plan", ride, walk)).withPlaces(stop(1), place).single()
        assertEquals(planned.tripKey, found.tripKey)
        assertEquals(dunajska, journeyDestination(journey("r-2", ride), listOf(dunajska)))
    }
}
