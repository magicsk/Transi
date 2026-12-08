package eu.magicsk.transi.timetable

import android.database.Cursor
import com.google.gson.JsonParser
import eu.magicsk.transi.data.models.ArrivalDeparture
import eu.magicsk.transi.data.models.Journey
import eu.magicsk.transi.data.remote.responses.Stop
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The offline planner on the downloaded timetables against the server's answers for the same queries, which plans
 * like the iOS app. Needs base.db, schedule.db and the server's JSON answers in `.artifacts/timetable-db` (gitignored;
 * see the manifest at https://api.magicsk.eu/timetable/manifest.json and the `/timetable/trip` answers in `server/<query>.json`), or
 * the directory in the `transi.timetableDb` system property; skipped without them.
 */
class OfflineTimetableServerTest {
    private val dir = File(System.getProperty("transi.timetableDb") ?: "../.artifacts/timetable-db")

    private class Query(
        val name: String,
        val from: String,
        val to: String,
        val date: String,
        val arrival: Boolean = false,
        /** The server answer of the next page, after the first page's [OfflineJourneys.next]. */
        val nextPage: String? = null,
        /** Latitude and longitude of a place end, which [from] or [to] then labels. */
        val fromPoint: Pair<Double, Double>? = null,
        val toPoint: Pair<Double, Double>? = null,
        val maxWalk: Int = 15,
    )

    private val queries = listOf(
        Query("hodzovo-patronka", "Hodžovo nám.", "Patrónka", "2026-12-14T08:00:00+01:00", nextPage = "hodzovo-patronka-page2"),
        Query("krce-brodna", "Krče", "Brodná", "2026-12-14T08:00:00+01:00"),
        Query("krce-brodna-arrival", "Krče", "Brodná", "2026-12-14T08:00:00+01:00", arrival = true, nextPage = "krce-brodna-arrival-page2"),
        // 14 December is past the trains feed: the server plans it only as a next page (`continuing`), without trains.
        Query("hlavna-senec-continuing", "Hlavná stanica", "Senec, Žel. stanica", "2026-12-14T08:00:00+01:00"),
        Query("hlavna-senec-1210", "Hlavná stanica", "Senec, Žel. stanica", "2026-12-10T08:00:00+01:00"),
        // Arriving by 0:37 takes the night buses of the service day before as well. The server answers for place ends
        // come from its planner (api feat/transi-trip-coordinates) run on these databases.
        Query(
            "location-hronska-arrival-0037", "Current location", "Hronská", "2026-12-08T00:37:00+01:00", arrival = true,
            nextPage = "location-hronska-arrival-0037-page2", fromPoint = 48.1486 to 17.1077,
        ),
        Query(
            "location-hronska-departure-2350", "Current location", "Hronská", "2026-12-07T23:50:00+01:00",
            fromPoint = 48.1486 to 17.1077,
        ),
        Query(
            "location-hronska-departure-0010", "Current location", "Hronská", "2026-12-08T00:10:00+01:00",
            fromPoint = 48.1486 to 17.1077,
        ),
        Query(
            "hronska-location-departure-2350", "Hronská", "Current location", "2026-12-07T23:50:00+01:00",
            toPoint = 48.1486 to 17.1077,
        ),
        // A stop to a place it can walk to within an hour's limit: searched only from the stops that can beat the walk.
        Query(
            "pristavna-place-arrival-walk60", "Prístavná", "Place", "2026-12-14T08:00:00+01:00", arrival = true,
            toPoint = 48.13999 to 17.13711, maxWalk = 60,
        ),
    )

    @Test
    fun plansTheSameJourneysAsTheServer() {
        assumeTrue("No timetables in $dir", File(dir, "schedule.db").exists() && File(dir, "base.db").exists())
        DriverManager.getConnection("jdbc:sqlite:${File(dir, "schedule.db").path}").use { connection ->
            connection.createStatement().use { it.execute("ATTACH DATABASE '${File(dir, "base.db").path}' AS base") }
            val query = jdbcQuery(connection)

            var started = System.nanoTime()
            val stops = loadStops(query)
            val stopsMs = elapsed(started)
            val days = HashMap<LocalDate, OfflineDay>()
            val dayLoadMs = HashMap<LocalDate, Long>()
            val planners = HashMap<Int, OfflinePlanner>()
            fun planner(maxWalk: Int) = planners.getOrPut(maxWalk) {
                val start = System.nanoTime()
                val network = OfflineNetwork(stops, buildFootpaths(stops.stops, maxWalk))
                println("footpaths ($maxWalk min) in ${elapsed(start)} ms")
                OfflinePlanner(network) { day ->
                    days.getOrPut(day) {
                        val started = System.nanoTime()
                        loadDay(query, stops, TIMETABLE_FEEDS.associateWith { services(connection, it, day) }, serviceDayStart(day))
                            .also { dayLoadMs[day] = elapsed(started) }
                    }
                }
            }
            println("stops ${stops.stops.size} in $stopsMs ms")

            // 14 December is past the trains feed, which the planner checks before planning offline.
            val lastTrainsDay = lastTrainsDay(query)
            println("trains until $lastTrainsDay")
            assertFalse(coversTrains(Instant.parse("2026-12-14T07:00:00Z"), lastTrainsDay))

            val differences = ArrayList<String>()
            var compared = 0
            for (q in queries) {
                val server = File(dir, "server/${q.name}.json")
                if (!server.exists()) continue
                val mode = if (q.arrival) ArrivalDeparture.ARRIVAL else ArrivalDeparture.DEPARTURE
                val date = OffsetDateTime.parse(q.date).toInstant()
                val from = q.fromPoint?.let { (lat, lon) -> OfflineTripEnd.Point(lat, lon, q.from) } ?: named(stops, q.from)
                val to = q.toPoint?.let { (lat, lon) -> OfflineTripEnd.Point(lat, lon, q.to) } ?: named(stops, q.to)
                val planner = planner(q.maxWalk)
                fun search(page: OfflineNextPage? = null) = runBlocking {
                    planner.search(from, to, date, mode, 3, 1, page, emptyList())!!
                }
                started = System.nanoTime()
                val found = search()
                val coldMs = elapsed(started)
                val warmMs = (1..5).map { System.nanoTime().also { search() }.let(::elapsed) }
                println("\n${q.name}: first search $coldMs ms (day loads ${dayLoadMs.values.sum()} ms so far), warm ${warmMs.minOrNull()}–${warmMs.maxOrNull()} ms, next page ${found.next.date}")
                differences += compare(q.name, found.journeys, server)
                compared++
                q.nextPage?.let { File(dir, "server/$it.json") }?.takeIf { it.exists() }?.let { nextServer ->
                    started = System.nanoTime()
                    val next = search(found.next)
                    println("${q.name} page 2: ${elapsed(started)} ms")
                    differences += compare("${q.name} page 2", next.journeys, nextServer)
                }
            }
            dayLoadMs.toSortedMap().forEach { (day, ms) -> println("loaded $day in $ms ms: ${days[day]!!.trips.size} trips, ${days[day]!!.routes.size} routes") }
            // The server's answers come with the timetables: without any this compared nothing.
            assertTrue("No server answers in $dir/server", compared > 0)
            assertEquals(emptyList<String>(), differences)
        }
    }

    private fun elapsed(started: Long) = (System.nanoTime() - started) / 1_000_000

    /** As the planner names the stop picked from the stops list; its place only matters for names the timetables lack. */
    private fun named(stops: OfflineStops, name: String): OfflineTripEnd.Named {
        val stop = stops.stops.firstOrNull { it.name == name || it.name == "Bratislava, $name" }
        return OfflineTripEnd.Named(Stop(1, 1, name, "", "", 0, stop?.lat ?: 0.0, stop?.lon ?: 0.0, null))
    }

    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(BRATISLAVA)

    /** Each part's line (or walk), stops and times; sorted, so only the set of journeys counts. */
    private fun signatures(journeys: List<List<Triple<String, String, Pair<Instant, Instant>>>>) = journeys.map { parts ->
        parts.joinToString(" / ") { (line, stops, times) -> "$line $stops ${clock.format(times.first)}–${clock.format(times.second)}" }
    }.sorted()

    private fun compare(name: String, journeys: List<Journey>, server: File): List<String> {
        val ours = signatures(journeys.map { journey ->
            journey.parts.map { Triple(it.routeShortName ?: "walk", "${it.startStopName} → ${it.endStopName}", it.startDeparture to it.endArrival) }
        })
        val theirs = signatures(JsonParser.parseString(server.readText()).asJsonObject["journeys"].asJsonArray.map { journey ->
            journey.asJsonObject["parts"].asJsonArray.map {
                val part = it.asJsonObject
                // Swift dates: seconds since 2001.
                fun time(key: String) = Instant.ofEpochSecond(978_307_200L + part[key].asDouble.toLong())
                val line = if (part["route_type"].asInt == 64) "walk" else part["route_short_name"].asString
                Triple(line, "${part["start_stop_name"].asString} → ${part["end_stop_name"].asString}", time("start_departure") to time("end_arrival"))
            }
        })
        println("$name: ${ours.size} journeys, server ${theirs.size}")
        ours.forEach { println("  ${if (it in theirs) " " else "+"} $it") }
        theirs.filter { it !in ours }.forEach { println("  - $it") }
        return (ours - theirs.toSet()).map { "$name: only offline: $it" } + (theirs - ours.toSet()).map { "$name: only server: $it" }
    }

    /** Service ids of [feed] on [day], the way [TimetableDatabase] finds them. */
    private fun services(connection: Connection, feed: String, day: LocalDate): Set<String> {
        val date = day.serviceDate()
        val weekday = day.dayOfWeek.name.lowercase(Locale.ROOT)
        val calendar = connection.rows(
            "SELECT service_id FROM calendar WHERE feed = ? AND start_date <= ? AND end_date >= ? AND $weekday = 1", feed, date, date,
        ) { it.getString(1) }
        val exceptions = connection.rows("SELECT service_id, exception_type FROM calendar_dates WHERE feed = ? AND date = ?", feed, date) {
            it.getString(1) to it.getInt(2)
        }
        return activeServiceIds(calendar, exceptions)
    }

    private fun <T> Connection.rows(sql: String, vararg args: Any, row: (ResultSet) -> T): List<T> =
        prepareStatement(sql).use { statement ->
            args.forEachIndexed { index, arg -> statement.setObject(index + 1, arg) }
            statement.executeQuery().use { results -> buildList { while (results.next()) add(row(results)) } }
        }

    /** [TimetableQuery] on JDBC: a [Cursor] with the few methods the loaders call. */
    private fun jdbcQuery(connection: Connection): TimetableQuery = { sql, args ->
        val statement = connection.prepareStatement(sql)
        args.forEachIndexed { index, arg -> statement.setObject(index + 1, arg) }
        val results = statement.executeQuery()
        Proxy.newProxyInstance(Cursor::class.java.classLoader, arrayOf(Cursor::class.java)) { _, method, methodArgs ->
            val column = (methodArgs?.firstOrNull() as? Int)?.plus(1)
            when (method.name) {
                "moveToNext", "moveToFirst" -> results.next()
                "isNull" -> results.getObject(column!!) == null
                "getInt" -> results.getInt(column!!)
                "getLong" -> results.getLong(column!!)
                "getDouble" -> results.getDouble(column!!)
                "getString" -> results.getString(column!!)
                "getColumnIndexOrThrow" -> results.findColumn(methodArgs!![0] as String) - 1
                "close" -> {
                    results.close()
                    statement.close()
                }
                else -> throw UnsupportedOperationException(method.name)
            }
        } as Cursor
    }
}
