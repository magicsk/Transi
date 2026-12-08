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
import eu.magicsk.transi.data.models.Journey
import eu.magicsk.transi.data.models.RECENT_SEARCH_LIMIT
import eu.magicsk.transi.data.models.RecentTripSearch
import eu.magicsk.transi.data.models.decodeRecentSearches
import eu.magicsk.transi.data.models.encodeRecentSearches
import eu.magicsk.transi.data.models.remember
import eu.magicsk.transi.data.models.hasTripExpired
import eu.magicsk.transi.data.models.reopenedTime
import eu.magicsk.transi.data.models.restoredSearch
import eu.magicsk.transi.data.models.withJourneys
import eu.magicsk.transi.data.models.withPlaces
import eu.magicsk.transi.data.models.restorable
import eu.magicsk.transi.data.models.searchRunsAt
import eu.magicsk.transi.data.models.searchId
import eu.magicsk.transi.data.remote.responses.Stop
import eu.magicsk.transi.repository.DataRepository
import eu.magicsk.transi.repository.IdsbkSession
import eu.magicsk.transi.data.models.ServerTripAnswer
import eu.magicsk.transi.timetable.OfflineRoutingEngine
import eu.magicsk.transi.timetable.OfflineNextPage
import eu.magicsk.transi.util.PlannerAnswer
import eu.magicsk.transi.util.PlannerEnd
import eu.magicsk.transi.util.plannerEnd
import eu.magicsk.transi.data.remote.responses.idsbk.StopGps
import eu.magicsk.transi.util.nextPlannedDate
import eu.magicsk.transi.util.mergePlannedJourneys
import eu.magicsk.transi.util.onlineJourneys
import eu.magicsk.transi.util.planFirstPage
import eu.magicsk.transi.util.serverTripQuery
import eu.magicsk.transi.util.FetchSource
import eu.magicsk.transi.util.PagingDates
import eu.magicsk.transi.util.Prefs
import eu.magicsk.transi.util.favoriteStopIds
import eu.magicsk.transi.util.intPref
import eu.magicsk.transi.util.isActualLocation
import eu.magicsk.transi.util.mergeJourneys
import eu.magicsk.transi.util.nearest
import eu.magicsk.transi.util.nextPagingDates
import eu.magicsk.transi.util.pagingDatesFor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

    /** The current search's plan, from its first page on; see [SearchPlan]. */
    private var searchPlan: SearchPlan? = null
    /** The points a reopened search was planned from and to, for its next pages. */
    private var reopened: Pair<StopGps?, StopGps?>? = null

    /** The "From" a new trip got from the setting, until someone picks another. */
    private var filledOrigin: Stop? = null

    /** A reopened "Now" search shown at its old time: its next search runs from now. */
    private var restoredNowSearch = false

    /** A time (a date, or Now) was picked since the shown search was opened or saved, so its recent is out of date. */
    private var timePicked = false

    /** A search waiting for the stops list, the location or a stop; true when it goes into the recents. */
    private var pendingSearch: Boolean? = null
    /** Bumped by every change of criteria and every search; answers to an older one are dropped. */
    private var generation = 0
    /** The search of this generation goes into the recents once it finds journeys; one that finds none never does. */
    private var recordGeneration = -1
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
        timePicked = false
        filledOrigin = newTripOrigin()
        generation++
        pagingSources.clear()
        pendingSearch = null
        setState {
            copy(
                from = filledOrigin,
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
        newTripOrigin()?.let { origin ->
            filledOrigin = origin
            setState { copy(from = origin) }
        }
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
        // Back to the mode its saved search has: that search again, and the other mode's answer still on its way is
        // dropped instead of shown and saved as this one's.
        if (currentSearchMatchesCriteria()) showRecentSearch(current.searchId) else requestSearch()
    }

    fun setDate(value: Instant) {
        restoredNowSearch = false
        timePicked = true
        setState { copy(date = value, customDate = true) }
        requestSearch()
    }

    fun resetDateToNow() {
        restoredNowSearch = false
        timePicked = true
        setState { copy(date = Instant.now(), customDate = false) }
        requestSearch()
    }

    /** The current search once more, as a new one: a "Now" search from now. */
    fun searchAgain() = requestSearch()

    /**
     * Drops the recent search [id]. Shown, it makes way for the page after it first: the next newer search, or the New
     * trip page.
     */
    fun removeRecent(id: String) {
        val index = current.recents.indexOfFirst { it.id == id }
        if (index < 0) return
        if (current.criteria != null && current.searchId == id) {
            val newer = current.recents.getOrNull(index - 1)
            if (newer != null) showRecentSearch(newer.id) else startNewTrip()
        }
        setState { copy(recents = recents.filterNot { it.id == id }) }
        persistRecents()
    }

    /** A recent search with its cached journeys, or searched again. */
    fun showRecentSearch(id: String) {
        val search = current.recents.firstOrNull { it.id == id } ?: return
        // Journeys that expired since the recents loaded are searched again, also while the app kept running.
        val saveDuration = prefs.intPref(Prefs.TRIP_SAVE_DURATION, Prefs.TRIP_SAVE_DURATION_DEFAULT)
        open(search, search.trip.takeUnless { hasTripExpired(search.tripSavedAt, saveDuration, Instant.now()) })
    }

    /** Back on the planner: a New trip whose "From" nobody changed follows the "Start new trips from" setting. */
    fun refreshNewTripOrigin() {
        if (current.criteria != null || current.to != null || current.from != filledOrigin) return
        // Null while waiting for a fix or the stops list: empty until then, rather than the stop it no longer starts from.
        val origin = newTripOrigin()
        if (origin == current.from) return
        filledOrigin = origin
        setState { copy(from = origin) }
    }

    /** Infinite scroll: the last journey of a source on screen loads that source's next page. */
    fun loadMoreIfNeeded(journey: Journey) {
        val journeys = current.journeys ?: return
        if (journey.id == journeys.lastOrNull { it.isRaptor }?.id) fetch(FetchSource.MORE_RAPTOR)
        if (journey.id == journeys.lastOrNull { it.isImhd }?.id) fetch(FetchSource.MORE_IMHD)
        if (journey.id == journeys.lastOrNull { it.isServer || it.isOffline }?.id) fetch(FetchSource.MORE_PLANNED)
    }

    /**
     * The shown search's recent has its mode and time: its own date, or for a "Now" one, now or its old time as reopened.
     * Once a time was picked (also Now) it is out of date until the search is saved again.
     */
    private fun currentSearchMatchesCriteria(): Boolean {
        if (timePicked) return false
        val search = current.recents.firstOrNull { it.id == current.searchId } ?: return false
        val sameTime = if (search.arrivalDepartureCustomDate) current.customDate && search.arrivalDepartureDate == current.date
        else !current.customDate || restoredNowSearch
        return search.arrivalDeparture == current.arrivalDeparture && sameTime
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
            // A search saved before moves up now, keeping its journeys until new ones come; a new one is saved once it
            // finds journeys (cacheJourneys), so a search that found none never fills a page of the recents.
            val saved = next.recents.firstOrNull { it.id == criteria.id }
            if (saved != null) next = next.copy(recents = next.recents.remember(saved))
        }
        generation++
        recordGeneration = if (record) generation else -1
        pagingSources.clear()
        paging = PagingDates(next.date, next.date)
        val moved = next.recents != current.recents
        setState { next.copy(journeys = null, loading = true, loadingMore = false, error = null, generation = generation) }
        if (moved) persistRecents()
        fetch(FetchSource.INITIAL)
    }

    /**
     * A search with its searched time, also one that ran "now" while it has its journeys. Without journeys it searches
     * again, as a new search to [record] when it isn't a recent.
     */
    private fun open(search: RecentTripSearch, trip: List<Journey>?, record: Boolean = false) {
        // Its journeys page on from where they were searched.
        searchPlan = null
        reopened = search.fromPoint to search.toPoint
        val time = search.reopenedTime(trip != null, Instant.now())
        restoredNowSearch = time.restoredNow
        timePicked = false
        generation++
        pagingSources.clear()
        // A search still waiting for a fix or the stops is for criteria no longer shown.
        pendingSearch = null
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
        if (trip == null) requestSearch(record = record)
    }

    /**
     * What every page of a search is planned with: its ends as resolved when it started (the current location where the
     * rider was then), its settings and the stops list, so a rider who moves meanwhile pages on from the same place.
     */
    private class SearchPlan(
        val from: PlannerEnd,
        val to: PlannerEnd,
        val maxTransfers: Int,
        val maxWalk: Int,
        val minChange: Int,
        val stops: List<Stop>,
    )

    /**
     * [search]'s plan, with the current location at [fromPoint] or [toPoint] when known (a reopened search's), else at the
     * last fix; null without both ends, a position for the current location, or a stop near it.
     */
    private fun searchPlan(search: TripPlannerState, fromPoint: StopGps? = null, toPoint: StopGps? = null): SearchPlan? {
        fun end(stop: Stop?, point: StopGps?) = stop?.let { plannerEnd(it, point ?: location, stops, actualLocation.name) }
        return SearchPlan(
            end(search.from, fromPoint) ?: return null,
            end(search.to, toPoint) ?: return null,
            prefs.intPref(Prefs.TRIP_MAX_TRANSFERS, Prefs.TRIP_MAX_TRANSFERS_DEFAULT),
            prefs.intPref(Prefs.TRIP_MAX_WALK_DURATION, Prefs.TRIP_MAX_WALK_DURATION_DEFAULT),
            prefs.intPref(Prefs.TRIP_MIN_CHANGE_DURATION, Prefs.TRIP_MIN_CHANGE_DURATION_DEFAULT),
            stops,
        )
    }

    private fun fetch(source: FetchSource) {
        val search = current
        // A first page plans from where the rider is now; the next pages of the same search from where its first did.
        val plan = if (source == FetchSource.INITIAL) searchPlan(search) else searchPlan ?: reopened?.let { (fromPoint, toPoint) ->
            searchPlan(search, fromPoint, toPoint)
        }
        if (plan == null) {
            if (source == FetchSource.INITIAL) setState { copy(loading = false, error = TripPlannerError.NO_ROUTES) }
            return
        }
        searchPlan = plan
        val from = plan.from
        val to = plan.to
        val plannedDate = paging.planned
        if (source == FetchSource.MORE_PLANNED && plannedDate == null) return
        if (source != FetchSource.INITIAL && !pagingSources.add(source)) return
        val stopsSnapshot = plan.stops
        val fetchGeneration = generation
        if (source != FetchSource.INITIAL) setState { copy(loadingMore = true) }
        val maxTransfers = plan.maxTransfers
        val maxWalk = plan.maxWalk
        val minChange = plan.minChange
        val mode = search.arrivalDeparture
        // A next page continues the offline timetables' list where the last page ended ([OfflineJourneys.next]).
        suspend fun offline(page: Instant?) = offlineRouting.search(
            from.offlineEnd, to.offlineEnd, search.date, mode, maxTransfers, maxWalk, minChange, page?.let(::OfflineNextPage),
            stopsSnapshot,
        )?.let { PlannerAnswer.Planned(it.journeys, it.next.date) }
        suspend fun server(date: Instant, continuing: Boolean) =
            repository.planTripOnServer(serverTripQuery(from, to, date, mode, maxTransfers, maxWalk, minChange, continuing))
        suspend fun online(withRaptor: Boolean, withImhd: Boolean) = onlineJourneys(
            repository, idsbk, from.stop, to.stop,
            raptorDate = if (source == FetchSource.INITIAL) search.date else paging.raptor ?: search.date,
            imhdDate = if (source == FetchSource.INITIAL) search.date else paging.imhd ?: search.date,
            mode, maxWalk, maxTransfers, minChange, stopsSnapshot, withRaptor, withImhd,
        )

        viewModelScope.launch {
            val answer: PlannerAnswer? = when (source) {
                FetchSource.INITIAL -> planFirstPage(
                    offlineFirst = offlineRouting.isReady && prefs.getBoolean(Prefs.OFFLINE_TRIP_PLANNER, false) &&
                        offlineRouting.isLatest && offlineRouting.coversTrains(search.date),
                    offlineReady = offlineRouting.isReady,
                    offline = { offline(page = null) },
                    server = { server(search.date, continuing = false) },
                    online = { online(withRaptor = true, withImhd = true) },
                )
                FetchSource.MORE_RAPTOR -> online(withRaptor = true, withImhd = false)
                FetchSource.MORE_IMHD -> online(withRaptor = false, withImhd = true)
                // A page of our server's or the offline journeys asks the source the last one came from; after a failed
                // one, the same page is asked again when its last journey shows again.
                FetchSource.MORE_PLANNED -> if (search.journeys?.lastOrNull { it.isServer || it.isOffline }?.isServer == true) {
                    (server(requireNotNull(plannedDate), continuing = true) as? ServerTripAnswer.Journeys)
                        ?.let { PlannerAnswer.Planned(it.journeys) }
                } else {
                    offline(page = plannedDate)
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
            null -> emptyList<Journey>()
            is PlannerAnswer.Planned -> {
                paging = paging.copy(
                    planned = answer.next
                        ?: nextPlannedDate(if (initial) current.date else plannedDate, answer.journeys, current.arrivalDeparture, !initial),
                )
                answer.journeys
            }
            is PlannerAnswer.Online -> {
                paging = nextPagingDates(source, paging, answer.raptorAnswered, answer.imhd != null, answer.imhdFound.orEmpty())
                answer.raptor + answer.imhd.orEmpty()
            }
        }.withPlaces(current.from, current.to)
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
        val shown = if (initial) emptyList() else current.journeys.orEmpty()
        // Arrive-by pages of our server and the offline timetables follow arrival order, so a later page lists below;
        // also when the next one failed.
        val planned = answer is PlannerAnswer.Planned || source == FetchSource.MORE_PLANNED
        val journeys = if (planned) mergePlannedJourneys(shown, found, current.arrivalDeparture) else mergeJourneys(shown, found)
        setState { copy(journeys = journeys, loading = false, loadingMore = pagingSources.isNotEmpty(), error = null) }
        cacheJourneys(journeys)
    }

    /**
     * The current search's recent keeps its first journeys, with the time and points they were searched for; a recorded
     * search becomes the newest recent with its criteria as searched.
     */
    private fun cacheJourneys(journeys: List<Journey>) {
        val criteria = current.criteria ?: return
        val plan = searchPlan
        fun RecentTripSearch.saved() = withJourneys(journeys, current.date, Instant.now(), plan?.from?.point, plan?.to?.point)
        val index = current.recents.indexOfFirst { it.id == criteria.id }
        val recents = when {
            recordGeneration == generation -> current.recents.remember(criteria.saved())
            index >= 0 -> current.recents.toMutableList().also { it[index] = it[index].saved() }
            else -> return
        }
        recordGeneration = -1
        // The saved search now has the time on screen.
        timePicked = false
        setState { copy(recents = recents) }
        persistRecents()
    }

    private fun onRecentsLoaded(stored: List<RecentTripSearch>, killedSearch: RecentTripSearch?) {
        val made = current.recents
        val saveDuration = prefs.intPref(Prefs.TRIP_SAVE_DURATION, Prefs.TRIP_SAVE_DURATION_DEFAULT)
        // Searches that never found journeys were saved by earlier versions; only those lack the time they were found.
        val restorable = stored.filter { it.tripSavedAt != null }.restorable(saveDuration, Instant.now())
            .filter { old -> made.none { it.id == old.id } }
        recentsLoaded = true
        setState { copy(recents = (made + restorable).take(RECENT_SEARCH_LIMIT)) }
        if (made.isNotEmpty() || stored.any { it.tripSavedAt == null }) persistRecents()

        // A fresh start opens a new trip, the recents one swipe away. Back after the process was killed: the search that
        // was on screen at its time, with its journeys whatever the save duration.
        if (generation != 0 || current.to != null || killedSearch == null) return
        val restored = restoredSearch(killedSearch, stored)
        // One that was still searching, or found nothing, isn't a recent: it is saved once it finds journeys.
        open(restored, restored.trip, record = current.recents.none { it.cacheID == restored.cacheID })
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
