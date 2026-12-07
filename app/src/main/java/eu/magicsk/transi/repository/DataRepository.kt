package eu.magicsk.transi.repository

import com.google.gson.stream.MalformedJsonException
import dagger.hilt.android.scopes.ActivityScoped
import eu.magicsk.transi.data.models.BApiTrip
import eu.magicsk.transi.data.models.TicketCatalogue
import eu.magicsk.transi.data.models.TimetableShape
import eu.magicsk.transi.data.remote.ApiRequests
import eu.magicsk.transi.data.remote.GithubRequests
import eu.magicsk.transi.data.remote.IdsbkRequests
import eu.magicsk.transi.data.remote.ImhdRequests
import eu.magicsk.transi.data.remote.responses.ReleaseInfo
import eu.magicsk.transi.data.remote.responses.Stops
import eu.magicsk.transi.data.remote.responses.StopsVersion
import eu.magicsk.transi.data.remote.responses.TimetableManifest
import eu.magicsk.transi.data.remote.responses.idsbk.*
import eu.magicsk.transi.data.models.ServerTripAnswer
import eu.magicsk.transi.data.models.decodeServerTrip
import eu.magicsk.transi.util.Resource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException

/** iOS MAGIC_API_FALLBACK_TIMEOUT: how long our server gets where another source can answer instead. */
const val SERVER_PLANNER_TIMEOUT_MS = 10_000L

@ActivityScoped
class DataRepository @Inject constructor(
    private val api: ApiRequests,
    private val imhdApi: ImhdRequests,
    private val idsbkApi: IdsbkRequests,
    private val githubApi: GithubRequests
) {

    suspend fun getTrip(from: String, to: String, date: String, time: String, arrival: Boolean): Resource<String> =
        call { imhdApi.getTrip(from = from, to = to, date = date, time = time, arrivalDeparture = if (arrival) 1 else 0) }

    suspend fun getIdsbkSession(): Resource<Session> = call { idsbkApi.getIdsbkSession() }

    suspend fun getRaptorTrip(xSession: String, body: RaptorRequest): Resource<RaptorResponse> =
        sessionCall(xSession) { idsbkApi.getRaptorTrip(body, xSession) }

    suspend fun getTimetables(xSession: String, city: Int = 12): Resource<Timetables> =
        sessionCall(xSession) { idsbkApi.getTimetables(city, xSession) }

    suspend fun getTimetableDirections(xSession: String, route: Int): Resource<TimetableDirections> =
        sessionCall(xSession) { idsbkApi.getTimetableDirections(route, xSession) }

    suspend fun getTimetable(xSession: String, route: Int, arrivalDeparture: String, direction: Int, date: String): Resource<Timetable> =
        sessionCall(xSession) { idsbkApi.getTimetable(route, arrivalDeparture, direction, date, xSession) }

    suspend fun getTimetableDetail(xSession: String, route: Int, arrivalDeparture: String, direction: Int, date: String, stop: Int): Resource<TimetableDetails> =
        sessionCall(xSession) { idsbkApi.getTimetableDetail(route, arrivalDeparture, direction, date, stop, xSession) }

    suspend fun getStationDepartures(xSession: String, stationId: Int, date: String, minutes: Int): Resource<RegionalDepartures> =
        sessionCall(xSession) { idsbkApi.getStationDepartures(stationId, date, minutes, xSession) }

    suspend fun getTicketTypes(xSession: String, cacheKey: String): Resource<TicketCatalogue> =
        sessionCall(xSession) { idsbkApi.getTicketTypes(cacheKey, xSession) }

    suspend fun getTripStops(xSession: String, tripId: Int): Resource<BApiTrip> = sessionCall(xSession) { idsbkApi.getTrip(tripId, xSession) }

    /**
     * The ride shape at [endpoint], asking again every [retryDelayMs] while offline or timed out, as on a followed trip
     * that loses its signal, until the caller is cancelled. Null after the server's error or a malformed answer.
     */
    suspend fun getTimetableShape(endpoint: String, retryDelayMs: Long = 30_000): TimetableShape? {
        while (true) {
            try {
                return api.getTimetableShape(endpoint)
            } catch (_: MalformedJsonException) {
                return null
            } catch (_: IOException) {
                delay(retryDelayMs)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return null
            }
        }
    }

    // Transi's own timetables; they give up after 10 s so the IDS BK backup answers sooner (iOS MAGIC_API_FALLBACK_TIMEOUT).
    suspend fun getServerTimetables(): Resource<Timetables> = fallbackCall { api.getTimetableRoutes() }

    suspend fun getServerTimetableDirections(route: Int): Resource<TimetableDirections> =
        fallbackCall { api.getTimetableRouteDirections(route) }

    suspend fun getServerTimetable(route: Int, directionId: Int, direction: String, date: String): Resource<Timetable> =
        fallbackCall { api.getTimetableRouteDepartures(route, directionId, direction, date) }

    suspend fun getServerTimetableDetail(
        route: Int,
        directionId: Int,
        direction: String,
        date: String,
        stopCode: String,
    ): Resource<TimetableDetails> =
        fallbackCall { api.getTimetableRouteStopDepartures(route, directionId, direction, date, stopCode) }

    /**
     * Our server's trip planner, given [SERVER_PLANNER_TIMEOUT_MS] as other planners back it up: unreachable without a
     * reply by then, unplannable after an error status (404 for a stop it doesn't know) or a reply that isn't journeys.
     */
    suspend fun planTripOnServer(query: Map<String, String>): ServerTripAnswer {
        val response = try {
            withTimeout(SERVER_PLANNER_TIMEOUT_MS) { api.planTrip(query) }
        } catch (_: TimeoutCancellationException) {
            return ServerTripAnswer.Unreachable
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            return ServerTripAnswer.Unreachable
        }
        val body = response.body()
        if (!response.isSuccessful || body == null) {
            response.errorBody()?.close()
            return ServerTripAnswer.Unplannable
        }
        val journeys = withContext(Dispatchers.Default) { body.use { decodeServerTrip(it.string()) } }
        return journeys?.let(ServerTripAnswer::Journeys) ?: ServerTripAnswer.Unplannable
    }

    suspend fun getStops(): Resource<Stops> = call { api.getStops() }

    suspend fun getStopsVersion(): Resource<StopsVersion> = call { api.getStopsVersion() }

    suspend fun getTimetableManifest(): Resource<TimetableManifest> = call { api.getTimetableManifest() }

    suspend fun getReleaseInfo(): Resource<ReleaseInfo> = call { githubApi.getReleaseInfo() }

    /**
     * Told the IDS BK session a request was sent in when the server refused that request, so a session that expired
     * while the app stayed open for days is replaced (set by [IdsbkSession], which depends on this repository).
     */
    var onSessionRejected: (String) -> Unit = {}

    // A failed request becomes an Error; cancellation propagates, so a cancelled caller stops instead of handling an error.
    private inline fun <T> call(onFailure: (Exception) -> Unit = {}, request: () -> T): Resource<T> = try {
        Resource.Success(request())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onFailure(e)
        Resource.Error("An unknown error occurred. $e")
    }

    // iOS fetchWithSession. ponytail: the server refuses an expired session like a bad request, so any answer it refused
    // drops the session; only a failure to reach it (an IOException) keeps it. Check the status code if that ever drops
    // good sessions.
    private inline fun <T> sessionCall(xSession: String, request: () -> T): Resource<T> =
        call({ if (it !is IOException && xSession.isNotEmpty()) onSessionRejected(xSession) }, request)

    private suspend inline fun <T> fallbackCall(crossinline request: suspend () -> T): Resource<T> =
        withTimeoutOrNull(FALLBACK_TIMEOUT_MILLIS) { call { request() } } ?: Resource.Error("Timed out")

    private companion object {
        const val FALLBACK_TIMEOUT_MILLIS = 10_000L
    }
}
