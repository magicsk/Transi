package eu.magicsk.transi.view_models

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import eu.magicsk.transi.data.remote.responses.idsbk.Departure
import eu.magicsk.transi.data.remote.responses.idsbk.Route
import eu.magicsk.transi.data.remote.responses.idsbk.TimetableDirection
import eu.magicsk.transi.repository.DataRepository
import eu.magicsk.transi.repository.IdsbkSession
import eu.magicsk.transi.timetable.LINE_ORDER
import eu.magicsk.transi.timetable.TimetableDatabase
import eu.magicsk.transi.timetable.TimetableSource
import eu.magicsk.transi.timetable.routeSources
import eu.magicsk.transi.timetable.serviceDate
import eu.magicsk.transi.util.Resource
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import javax.inject.Inject

/** Routes and where they came from: a route's id means something only to its [source]; offline lines go by short name. */
data class TimetableRoutes(val routes: List<Route>, val source: TimetableSource)

/**
 * Timetables from Transi's server with the IDS BK API as its backup, or from the offline database when it is on and
 * ready. Activity scoped, so the route list is fetched once per app run (again only when its source no longer fits,
 * see [routeSources]). Every fetch returns null on failure.
 */
@HiltViewModel
class TimetablesViewModel @Inject constructor(
    private val repository: DataRepository,
    private val idsbk: IdsbkSession,
    private val database: TimetableDatabase,
) : ViewModel() {

    private val routesData = MutableLiveData<TimetableRoutes>()
    private val routesLoadingData = MutableLiveData(false)
    private val routesFailedData = MutableLiveData(false)
    private val routesErrorData = MutableLiveData(false)
    val routes: LiveData<TimetableRoutes> = routesData
    val routesLoading: LiveData<Boolean> = routesLoadingData
    /** A failed load waits for Retry or Cancel in its dialog. */
    val routesFailed: LiveData<Boolean> = routesFailedData
    /** The last load failed; the list offers Retry until the next one starts. */
    val routesError: LiveData<Boolean> = routesErrorData

    /**
     * A line from Transi's server failed this run, so the list switches to IDS BK's (iOS serverTimetablesFailed).
     * Main thread.
     */
    // ponytail: sticky until the app restarts; retry the server on a timer if its outages turn out short.
    private var serverFailed = false

    val downloadState = database.state
    val showDownloadBanner: Boolean get() = database.isOfflineEnabled && !database.isReady

    /** The offline database is on and open: the route list, and the screens opened from it, read it. */
    val isOfflineSource: Boolean get() = database.isOfflineEnabled && database.isReady

    /** No-op while loading, while a failure waits for Retry or Cancel, and when the cached list has a fitting source. */
    fun loadRoutes() {
        val sources = routeSources(isOfflineSource, serverFailed)
        if (routesLoadingData.value == true || routesFailedData.value == true || routesData.value?.source in sources) return
        routesLoadingData.value = true
        routesErrorData.value = false
        viewModelScope.launch {
            val loaded = sources.firstNotNullOfOrNull { source ->
                fetchRoutes(source)?.let { TimetableRoutes(it.sortedWith(compareBy(LINE_ORDER, Route::short_name)), source) }
            }
            routesLoadingData.value = false
            if (loaded == null) {
                routesFailedData.value = true
                routesErrorData.value = true
                return@launch
            }
            routesData.value = loaded
            // The database may have opened or closed, or a line from the server failed, meanwhile.
            loadRoutes()
        }
    }

    fun dismissRoutesError() {
        routesFailedData.value = false
    }

    private suspend fun fetchRoutes(source: TimetableSource): List<Route>? = when (source) {
        TimetableSource.OFFLINE -> database.queryRoutes()
        TimetableSource.SERVER -> repository.getServerTimetables().data?.routes
        TimetableSource.IDSBK -> repository.getTimetables(token()).data?.routes
    }

    suspend fun directions(routeId: Int, shortName: String, source: TimetableSource): List<TimetableDirection>? =
        when (source) {
            TimetableSource.OFFLINE -> database.queryDirections(shortName)
            TimetableSource.SERVER -> serverData(repository.getServerTimetableDirections(routeId))?.directions
            TimetableSource.IDSBK -> repository.getTimetableDirections(token(), routeId).data?.directions
        }

    suspend fun departures(
        routeId: Int,
        shortName: String,
        source: TimetableSource,
        direction: TimetableDirection,
        date: LocalDate,
    ): List<Departure>? = when (source) {
        TimetableSource.OFFLINE -> database.queryDepartures(shortName, direction.direction_id, direction.direction, date)
        TimetableSource.SERVER -> serverData(
            repository.getServerTimetable(routeId, direction.direction_id, direction.direction, date.format(SERVER_DATE))
        )?.departures
        TimetableSource.IDSBK ->
            repository.getTimetable(token(), routeId, "departures", direction.direction_id, date.serviceDate())
                .data?.departures
    }

    /**
     * Departure minutes of a direction from one stop: from IDS BK by its station id, else by GTFS stop id; a stop
     * without one can't be looked up there.
     */
    suspend fun stopTimes(
        routeId: Int,
        shortName: String,
        source: TimetableSource,
        directionId: Int,
        directionName: String,
        date: LocalDate,
        stationId: Int,
        stopCode: String?,
    ): List<Int>? = when (source) {
        TimetableSource.OFFLINE -> stopCode?.let { code ->
            database.queryDepartures(shortName, directionId, directionName, date)
                ?.flatMap { trip -> trip.direction_departures.filter { it.stop_code == code }.map { it.departure } }
                ?.sorted()
        }
        TimetableSource.SERVER -> stopCode?.let { code ->
            serverData(repository.getServerTimetableDetail(routeId, directionId, directionName, date.format(SERVER_DATE), code))
                ?.departures?.map { it.t }
        }
        TimetableSource.IDSBK ->
            repository.getTimetableDetail(token(), routeId, "departures", directionId, date.serviceDate(), stationId)
                .data?.departures?.map { it.t }
    }

    // iOS 08fc34f: a line from the server that fails to load switches the list to IDS BK the next time it shows.
    private fun <T> serverData(result: Resource<T>): T? = result.data.also { if (it == null) serverFailed = true }

    private suspend fun token(): String = idsbk.token().orEmpty()

    private companion object {
        val SERVER_DATE: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE
    }
}
