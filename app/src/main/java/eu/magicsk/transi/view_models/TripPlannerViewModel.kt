package eu.magicsk.transi.view_models

import android.content.Context
import androidx.core.content.edit
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import eu.magicsk.transi.R
import eu.magicsk.transi.data.models.ArrivalDeparture
import eu.magicsk.transi.data.models.CACHED_JOURNEY_LIMIT
import eu.magicsk.transi.data.models.Journey
import eu.magicsk.transi.data.models.RECENT_SEARCH_LIMIT
import eu.magicsk.transi.data.models.RecentTripSearch
import eu.magicsk.transi.data.models.decodeRecentSearches
import eu.magicsk.transi.data.models.encodeRecentSearches
import eu.magicsk.transi.data.models.remember
import eu.magicsk.transi.data.models.reopenedTime
import eu.magicsk.transi.data.models.restorable
import eu.magicsk.transi.data.models.searchRunsAt
import eu.magicsk.transi.data.models.searchId
import eu.magicsk.transi.data.remote.responses.Stop
import eu.magicsk.transi.repository.DataRepository
import eu.magicsk.transi.repository.IdsbkSession
import eu.magicsk.transi.data.models.ServerTripAnswer
import eu.magicsk.transi.timetable.OfflineRoutingEngine
import eu.magicsk.transi.timetable.TimetableDatabase
import eu.magicsk.transi.util.PlannerAnswer
import eu.magicsk.transi.util.PlannerEnd
import eu.magicsk.transi.util.plannerEnd
import eu.magicsk.transi.data.remote.responses.idsbk.StopGps
import eu.magicsk.transi.util.nextPlannedDate
import eu.magicsk.transi.util.planFirstPage
import eu.magicsk.transi.util.serverTripQuery
import eu.magicsk.transi.util.withTimeToChange
import eu.magicsk.transi.util.FetchSource
import eu.magicsk.transi.util.PagingDates
import eu.magicsk.transi.util.Prefs
import eu.magicsk.transi.util.cepoDate
import eu.magicsk.transi.util.favoriteStopIds
import eu.magicsk.transi.util.clock
import eu.magicsk.transi.util.intPref
import eu.magicsk.transi.util.isActualLocation
import eu.magicsk.transi.util.mapCepoJourneys
import eu.magicsk.transi.util.mapRaptorJourneys
import eu.magicsk.transi.util.mergeJourneys
import eu.magicsk.transi.util.nearest
import eu.magicsk.transi.util.nextPagingDates
import eu.magicsk.transi.util.pagingDatesFor
import eu.magicsk.transi.util.hasRaptorApi
import eu.magicsk.transi.util.raptorRequest
import eu.magicsk.transi.util.raptorTrip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import javax.inject.Inject

enum class TripPlannerError { NO_ROUTES, NO_CONNECTION, NO_LOCATION }

data class TripPlannerState(
    val from: Stop? = null,
    val to: Stop? = null,
    val arrivalDeparture: ArrivalDeparture = ArrivalDeparture.DEPARTURE,
    val date: Instant = Instant.now(),
    val customDate: Boolean = false,
    /** The current search's journeys; null before results and after an error. */
    val journeys: List<Journey>? = null,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val error: TripPlannerError? = null,
    /** Newest first. */
    val recents: List<RecentTripSearch> = emptyList(),
    /** Changes with every new search or shown recent, whose list starts at the top. */
    val generation: Int = 0,
) {
    val searchId get() = searchId(from, to)
    val criteria get() = if (from != null && to != null) RecentTripSearch(from, to, arrivalDeparture, date, customDate) else null
}

/**
 * The trip planner: our server, the offline timetables when that is on, and the R-API and I-API as backups (see
 * [planFirstPage]); paging and recent searches. Activity-scoped, shared with the stop pickers.
 */
@HiltViewModel
class TripPlannerViewModel @Inject constructor(
    private val repository: DataRepository,
    private val idsbk: IdsbkSession,
    private val offlineRouting: OfflineRoutingEngine,
    private val timetables: TimetableDatabase,
    private val savedStateHandle: SavedStateHandle,
    @ApplicationContext private val appContext: Context,
) : ViewModel() {
    /** Read by the type-ahead as it closes, to put the stop's name back into its field. */
    val selectedFromStop = MutableLiveData<Stop?>()
    val selectedToStop = MutableLiveData<Stop?>()

    private var current = TripPlannerState()
    private val stateData = MutableLiveData(current)
    val state: LiveData<TripPlannerState> = stateData

    private val prefs = Prefs.get(appContext)
    private val actualLocation = Stop(0, 0, appContext.getString(R.string.trip_planner_current_location), "", "location", 0, 0.0, 0.0, null)
    private var stops: List<Stop> = emptyList()
    private var hasLocation = false
    /** The last fix, which searches from or to the current location plan with. */
    private var location: StopGps? = null
    private var recentsLoaded = false
    private var persistJob: Job? = null

    /** A reopened "Now" search shown at its old time: its next search runs from now. */
    private var restoredNowSearch = false

    /** A search waiting for the stops list, the location or a stop; true when it goes into the recents. */
    private var pendingSearch: Boolean? = null
    /** Bumped by every change of criteria and every search; answers to an older one are dropped. */
    private var generation = 0
    private var paging = PagingDates(null, null)
    private val pagingSources = mutableSetOf<FetchSource>()

    init {
        val killedSearch = decodeRecentSearches(savedStateHandle[SAVED_SEARCH]).firstOrNull()
        viewModelScope.launch {
            val stored = withContext(Dispatchers.IO) { decodeRecentSearches(prefs.getString(Prefs.TRIP_RECENT_SEARCHES, null)) }
            onRecentsLoaded(stored, killedSearch)
        }
    }

    fun setStops(value: List<Stop>) {
        stops = value
        fillNewTripOrigin()
        runPendingSearch()
    }

    /** The first location fix fills an empty "From" where new trips start from the actual location. */
    fun onLocationAvailable(gps: StopGps) {
        location = gps
        hasLocation = true
        fillNewTripOrigin()
        runPendingSearch()
    }

    /** The New trip page: from where new trips start, to nowhere yet, leaving now. */
    fun startNewTrip() {
        restoredNowSearch = false
        generation++
        pagingSources.clear()
        pendingSearch = null
        setState {
            copy(
                from = newTripOrigin(),
                to = null,
                arrivalDeparture = ArrivalDeparture.DEPARTURE,
                date = Instant.now(),
                customDate = false,
                journeys = null,
                loading = false,
                loadingMore = false,
                error = null,
                generation = generation,
            )
        }
    }

    /**
     * The setting's favorite stop while it is one, else the actual location once there is a fix; null until either is
     * known (the stops list, or the first fix).
     */
    private fun newTripOrigin(): Stop? {
        val id = prefs.intPref(Prefs.TRIP_NEW_TRIP_ORIGIN, Prefs.TRIP_NEW_TRIP_ORIGIN_LOCATION)
        if (id != Prefs.TRIP_NEW_TRIP_ORIGIN_LOCATION && id in favoriteStopIds(appContext)) {
            if (stops.isEmpty()) return null
            stops.firstOrNull { it.id == id }?.let { return it }
        }
        return actualLocation.takeIf { hasLocation }
    }

    /** A new trip without a "From" yet gets one as soon as its origin is known. */
    private fun fillNewTripOrigin() {
        if (current.criteria != null || current.from != null) return
        newTripOrigin()?.let { origin -> setState { copy(from = origin) } }
    }

    /**
     * iOS fetchTripToActualStop (map Directions): to [stop], from Actual location when [located] (there is a fix),
     * otherwise from the "From" already set.
     */
    fun planFromActualLocationTo(stop: Stop, located: Boolean) {
        setState { copy(from = if (located) actualLocation else from, to = stop) }
        requestSearch()
    }

    /** From the stop pickers: picking a stop runs the search. */
    fun setSelectedFromStop(value: Stop) {
        setState { copy(from = value) }
        requestSearch()
    }

    fun setSelectedToStop(value: Stop?) {
        setState { copy(to = value) }
        requestSearch()
    }

    fun swap() {
        setState { copy(from = to, to = from) }
        requestSearch()
    }

    fun setArrivalDeparture(value: ArrivalDeparture) {
        if (value == current.arrivalDeparture) return
        setState { copy(arrivalDeparture = value) }
        if (!currentSearchMatchesCriteria()) requestSearch()
    }

    fun setDate(value: Instant) {
        restoredNowSearch = false
        setState { copy(date = value, customDate = true) }
        requestSearch()
    }

    fun resetDateToNow() {
        restoredNowSearch = false
        setState { copy(date = Instant.now(), customDate = false) }
        requestSearch()
    }

    /** The current search once more, as a new one: a "Now" search from now. */
    fun searchAgain() = requestSearch()

    /** A recent search with its cached journeys, or searched again. */
    fun showRecentSearch(id: String) {
        val search = current.recents.firstOrNull { it.id == id } ?: return
        open(search, search.trip)
    }

    /** Infinite scroll: the last journey of a source on screen loads that source's next page. */
    fun loadMoreIfNeeded(journey: Journey) {
        val journeys = current.journeys ?: return
        if (journey.id == journeys.lastOrNull { it.isRaptor }?.id) fetch(FetchSource.MORE_RAPTOR)
        if (journey.id == journeys.lastOrNull { it.isImhd }?.id) fetch(FetchSource.MORE_IMHD)
        if (journey.id == journeys.lastOrNull { it.isServer || it.isOffline }?.id) fetch(FetchSource.MORE_PLANNED)
    }

    private fun currentSearchMatchesCriteria(): Boolean {
        val search = current.recents.firstOrNull { it.id == current.searchId } ?: return false
        return search.arrivalDeparture == current.arrivalDeparture &&
            (!current.customDate || search.arrivalDepartureDate == current.date)
    }

    /** The criteria changed: answers still on their way are for the old ones. */
    private fun requestSearch(record: Boolean = true) {
        generation++
        pagingSources.clear()
        pendingSearch = record
        if (!runPendingSearch() && (current.loading || current.loadingMore)) {
            setState { copy(loading = false, loadingMore = false) }
        }
    }

    /** Runs the pending search once there are both stops, the stops list and, for the actual location, a fix. */
    private fun runPendingSearch(): Boolean {
        val record = pendingSearch ?: return false
        val from = current.from ?: return false
        val to = current.to ?: return false
        if (stops.nearest() == null) return false
        if ((from.isActualLocation || to.isActualLocation) && !hasLocation) {
            setState { copy(journeys = null, loading = false, loadingMore = false, error = TripPlannerError.NO_LOCATION) }
            return false
        }
        pendingSearch = null
        search(record)
        return true
    }

    private fun search(record: Boolean) {
        var next = current
        if (record) {
            val (date, customDate) = searchRunsAt(next.date, next.customDate, restoredNowSearch, Instant.now())
            restoredNowSearch = false
            next = next.copy(date = date, customDate = customDate)
            val criteria = next.criteria ?: return
            next = next.copy(recents = next.recents.remember(criteria))
        }
        generation++
        pagingSources.clear()
        paging = PagingDates(next.date, next.date)
        setState { next.copy(journeys = null, loading = true, loadingMore = false, error = null, generation = generation) }
        if (record) persistRecents()
        fetch(FetchSource.INITIAL)
    }

    /** A search with its searched time, also one that ran "now" while it has its journeys. */
    private fun open(search: RecentTripSearch, trip: List<Journey>?) {
        val time = search.reopenedTime(trip != null, Instant.now())
        restoredNowSearch = time.restoredNow
        generation++
        pagingSources.clear()
        paging = pagingDatesFor(trip.orEmpty(), search.arrivalDepartureDate, search.arrivalDeparture)
        setState {
            copy(
                from = search.from,
                to = search.to,
                arrivalDeparture = search.arrivalDeparture,
                date = time.date,
                customDate = time.customDate,
                journeys = trip,
                loading = false,
                loadingMore = false,
                error = null,
                generation = generation,
            )
        }
        if (trip == null) requestSearch(record = false)
    }

    /** The ends of [search] for the planners; null without both, a fix for the current location, or a stop near it. */
    private fun plannerEnds(search: TripPlannerState): Pair<PlannerEnd, PlannerEnd>? {
        fun end(stop: Stop?) = stop?.let { plannerEnd(it, location, stops, actualLocation.name) }
        return (end(search.from) ?: return null) to (end(search.to) ?: return null)
    }

    private fun fetch(source: FetchSource) {
        val search = current
        val (from, to) = plannerEnds(search) ?: run {
            if (source == FetchSource.INITIAL) setState { copy(loading = false, error = TripPlannerError.NO_ROUTES) }
            return
        }
        val plannedDate = paging.planned
        if (source == FetchSource.MORE_PLANNED && plannedDate == null) return
        if (source != FetchSource.INITIAL && !pagingSources.add(source)) return
        val stopsSnapshot = stops
        val fetchGeneration = generation
        if (source != FetchSource.INITIAL) setState { copy(loadingMore = true) }
        val maxTransfers = prefs.intPref(Prefs.TRIP_MAX_TRANSFERS, Prefs.TRIP_MAX_TRANSFERS_DEFAULT)
        val maxWalk = prefs.intPref(Prefs.TRIP_MAX_WALK_DURATION, Prefs.TRIP_MAX_WALK_DURATION_DEFAULT)
        val minChange = prefs.intPref(Prefs.TRIP_MIN_CHANGE_DURATION, Prefs.TRIP_MIN_CHANGE_DURATION_DEFAULT)
        val mode = search.arrivalDeparture
        // TODO(offline router merge): the ported router takes the points of the actual location and places, and min_change.
        suspend fun offline(date: Instant) = offlineRouting.plan(from.stop, to.stop, date, mode, maxTransfers, maxWalk)
        suspend fun server(date: Instant, continuing: Boolean) =
            repository.planTripOnServer(serverTripQuery(from, to, date, mode, maxTransfers, maxWalk, minChange, continuing))
        suspend fun online(withRaptor: Boolean, withImhd: Boolean): PlannerAnswer.Online = coroutineScope {
            val raptorDate = if (source == FetchSource.INITIAL) search.date else paging.raptor ?: search.date
            val imhdDate = if (source == FetchSource.INITIAL) search.date else paging.imhd ?: search.date
            val raptor = async {
                (if (withRaptor && hasRaptorApi) idsbk.token() else null)?.let {
                    repository.raptorTrip(it, raptorRequest(from.stop.station_id, to.stop.station_id, raptorDate, mode, maxWalk, maxTransfers))
                }
            }
            val imhd = async {
                if (withImhd) {
                    val arrival = mode == ArrivalDeparture.ARRIVAL
                    repository.getTrip("g${from.stop.id}", "g${to.stop.id}", cepoDate(imhdDate), clock(imhdDate), arrival).data
                } else {
                    null
                }
            }
            val raptorResponse = raptor.await()
            val imhdResponse = imhd.await()
            // Paging follows every I-API journey, also those left out for too little time to change.
            withContext(Dispatchers.Default) {
                val imhdJourneys = imhdResponse?.let { mapCepoJourneys(it, stopsSnapshot) }
                PlannerAnswer.Online(
                    raptorResponse != null,
                    withTimeToChange(mapRaptorJourneys(raptorResponse?.journey.orEmpty()), minChange),
                    imhdJourneys?.let { withTimeToChange(it, minChange) },
                    imhdJourneys,
                )
            }
        }

        viewModelScope.launch {
            val answer: PlannerAnswer? = when (source) {
                FetchSource.INITIAL -> planFirstPage(
                    offlineFirst = offlineRouting.isReady && prefs.getBoolean(Prefs.OFFLINE_TRIP_PLANNER, false) &&
                        timetables.isLatest && timetables.coversTrains(search.date),
                    offlineReady = offlineRouting.isReady,
                    offline = { offline(search.date) },
                    server = { server(search.date, continuing = false) },
                    online = { online(withRaptor = true, withImhd = true) },
                )
                FetchSource.MORE_RAPTOR -> online(withRaptor = true, withImhd = false)
                FetchSource.MORE_IMHD -> online(withRaptor = false, withImhd = true)
                // A page of our server's or the offline journeys asks the source the last one came from; a failed one
                // ends the paging.
                FetchSource.MORE_PLANNED -> if (search.journeys?.lastOrNull { it.isServer || it.isOffline }?.isServer == true) {
                    (server(requireNotNull(plannedDate), continuing = true) as? ServerTripAnswer.Journeys)
                        ?.let { PlannerAnswer.Planned(it.journeys) }
                } else {
                    offline(requireNotNull(plannedDate))?.let(PlannerAnswer::Planned)
                }
            }
            if (fetchGeneration != generation) return@launch
            pagingSources.remove(source)
            onResults(source, answer, plannedDate ?: search.date)
        }
    }

    /** [plannedDate]: the date a page of our server's or the offline journeys was asked for. */
    private fun onResults(source: FetchSource, answer: PlannerAnswer?, plannedDate: Instant) {
        val initial = source == FetchSource.INITIAL
        val found = when (answer) {
            null -> emptyList()
            is PlannerAnswer.Planned -> {
                paging = paging.copy(
                    planned = nextPlannedDate(if (initial) current.date else plannedDate, answer.journeys, current.arrivalDeparture, !initial),
                )
                answer.journeys
            }
            is PlannerAnswer.Online -> {
                paging = nextPagingDates(source, paging, answer.raptorAnswered, answer.imhd != null, answer.imhdFound.orEmpty())
                answer.raptor + answer.imhd.orEmpty()
            }
        }
        if (initial && found.isEmpty()) {
            // Every source failed, rather than answered without journeys.
            val failed = answer is PlannerAnswer.Online && !answer.raptorAnswered && answer.imhd == null
            setState {
                copy(
                    journeys = null, loading = false, loadingMore = false,
                    error = if (failed) TripPlannerError.NO_CONNECTION else TripPlannerError.NO_ROUTES,
                )
            }
            return
        }
        val journeys = mergeJourneys(if (initial) emptyList() else current.journeys.orEmpty(), found)
        setState { copy(journeys = journeys, loading = false, loadingMore = pagingSources.isNotEmpty(), error = null) }
        cacheJourneys(journeys)
    }

    /** The current search's recent keeps its first journeys. */
    private fun cacheJourneys(journeys: List<Journey>) {
        val index = current.recents.indexOfFirst { it.id == current.searchId }
        if (index < 0) return
        val recents = current.recents.toMutableList()
        recents[index] = recents[index].copy(trip = journeys.take(CACHED_JOURNEY_LIMIT), tripSavedAt = Instant.now())
        setState { copy(recents = recents) }
        persistRecents()
    }

    private fun onRecentsLoaded(stored: List<RecentTripSearch>, killedSearch: RecentTripSearch?) {
        val made = current.recents
        val saveDuration = prefs.intPref(Prefs.TRIP_SAVE_DURATION, Prefs.TRIP_SAVE_DURATION_DEFAULT)
        val restorable = stored.restorable(saveDuration, Instant.now()).filter { old -> made.none { it.id == old.id } }
        recentsLoaded = true
        setState { copy(recents = (made + restorable).take(RECENT_SEARCH_LIMIT)) }
        if (made.isNotEmpty()) persistRecents()

        // A fresh start opens a new trip, the recents one swipe away. Back after the process was killed: the search that
        // was on screen at its time, with its journeys whatever the save duration.
        if (generation != 0 || current.to != null || killedSearch == null) return
        open(killedSearch, stored.firstOrNull { it.cacheID == killedSearch.cacheID }?.trip)
    }

    /** Writes the recents in order, off the main thread, once the stored ones are read. */
    private fun persistRecents() {
        if (!recentsLoaded) return
        val recents = current.recents
        val previous = persistJob
        persistJob = viewModelScope.launch(Dispatchers.IO) {
            previous?.join()
            val json = encodeRecentSearches(recents)
            prefs.edit { putString(Prefs.TRIP_RECENT_SEARCHES, json) }
        }
    }

    private fun setState(transform: TripPlannerState.() -> TripPlannerState) {
        val old = current
        current = old.transform()
        stateData.value = current
        if (current.from != old.from) selectedFromStop.value = current.from
        if (current.to != old.to) selectedToStop.value = current.to
        val criteria = current.criteria
        if (criteria != old.criteria) savedStateHandle[SAVED_SEARCH] = criteria?.let { encodeRecentSearches(listOf(it)) }
    }

    private companion object {
        /** The current search's criteria, to restore it after the process is killed. */
        const val SAVED_SEARCH = "trip_planner_search"
    }
}
