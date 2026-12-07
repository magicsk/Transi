package eu.magicsk.transi.data.models

import com.google.gson.FieldNamingPolicy
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.TypeAdapter
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import java.time.Instant

const val SERVER_JOURNEY_PREFIX = "s-"

/** Our server's trip planner reply (`timetable/trip`), as iOS `ServerTrip`. */
data class ServerTrip(val journeys: List<Journey>?)

/** How our server answered a trip search. */
sealed interface ServerTripAnswer {
    /** Its journeys, `s-` ids; empty when it found none. */
    data class Journeys(val journeys: List<Journey>) : ServerTripAnswer

    /** It answered but can't plan the trip: a stop or point it doesn't know, a date past its timetables, an error. */
    data object Unplannable : ServerTripAnswer

    /** No reply in time. */
    data object Unreachable : ServerTripAnswer
}

/** Swift's reference date (2001-01-01), which the server counts its times from, as the iOS app decodes them. */
private const val SWIFT_REFERENCE_EPOCH_SECOND = 978_307_200L

/** The server's JSON: snake_case keys and times as seconds since Swift's reference date. */
val serverGson: Gson = GsonBuilder()
    .setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES)
    .registerTypeAdapter(Instant::class.java, object : TypeAdapter<Instant>() {
        override fun write(out: JsonWriter, value: Instant) {
            out.value((value.toEpochMilli() - SWIFT_REFERENCE_EPOCH_SECOND * 1000) / 1000.0)
        }

        override fun read(reader: JsonReader): Instant =
            Instant.ofEpochSecond(SWIFT_REFERENCE_EPOCH_SECOND).plusMillis(Math.round(reader.nextDouble() * 1000))
    }.nullSafe())
    .create()

/** The journeys of a `timetable/trip` reply; null when it is not one, or a journey lacks its parts or times. */
fun decodeServerTrip(json: String): List<Journey>? = try {
    serverGson.fromJson(json, ServerTrip::class.java)?.journeys?.takeIf { journeys -> journeys.all { it.isComplete } }
} catch (_: RuntimeException) {
    null
}

// Gson leaves out what the reply lacks, also in non-null properties.
@Suppress("SENSELESS_COMPARISON")
private val Journey.isComplete
    get() = id != null && parts != null && parts.isNotEmpty() &&
        parts.all { it != null && it.startDeparture != null && it.endArrival != null }
