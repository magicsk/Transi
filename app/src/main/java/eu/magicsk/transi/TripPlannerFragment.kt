package eu.magicsk.transi

import android.animation.ValueAnimator
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.TextUtils
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.get
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.color.MaterialColors
import com.google.android.material.datepicker.CalendarConstraints
import com.google.android.material.datepicker.DateValidatorPointForward
import com.google.android.material.datepicker.MaterialDatePicker
import com.google.android.material.datepicker.MaterialPickerOnPositiveButtonClickListener
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import dagger.hilt.android.AndroidEntryPoint
import eu.magicsk.transi.adapters.TripPlannerPagerAdapter
import eu.magicsk.transi.adapters.tripPlannerPages
import eu.magicsk.transi.data.models.ArrivalDeparture
import eu.magicsk.transi.data.models.BRATISLAVA
import eu.magicsk.transi.data.models.Journey
import eu.magicsk.transi.data.remote.responses.Stop
import eu.magicsk.transi.data.remote.responses.Stops
import eu.magicsk.transi.databinding.FragmentTripPlannerBinding
import eu.magicsk.transi.repository.DataRepository
import eu.magicsk.transi.repository.FollowedTrips
import eu.magicsk.transi.repository.IdsbkSession
import eu.magicsk.transi.repository.JourneyDelays
import eu.magicsk.transi.repository.ScheduledTrips
import eu.magicsk.transi.data.remote.responses.idsbk.StopGps
import eu.magicsk.transi.util.isActualLocation
import eu.magicsk.transi.util.plannedStopName
import eu.magicsk.transi.util.showMessage
import eu.magicsk.transi.view_models.MainViewModel
import eu.magicsk.transi.view_models.TripPlannerState
import eu.magicsk.transi.view_models.TripPlannerViewModel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@AndroidEntryPoint
class TripPlannerFragment : Fragment(R.layout.fragment_trip_planner) {
    @Inject
    lateinit var followedTrips: FollowedTrips

    @Inject
    lateinit var scheduledTrips: ScheduledTrips

    @Inject
    lateinit var repository: DataRepository

    @Inject
    lateinit var idsbk: IdsbkSession

    private val viewModel: TripPlannerViewModel by activityViewModels()
    private val mainViewModel: MainViewModel by activityViewModels()
    private var stopList = Stops()
    /** The journey followed in the live notification, which the "Current trip" card opens. */
    private var currentTrip: Journey? = null
    private var backStackListener: FragmentManager.OnBackStackChangedListener? = null
    /** From a drag until its swipe settled: the pager stays where the finger put it, whatever the state says meanwhile. */
    private var userSwiping = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = FragmentTripPlannerBinding.bind(view)
        // Both callbacks come during a layout or scroll, when the pages must not change yet.
        val pager = binding.TripPlannerPager
        userSwiping = false
        val pagerAdapter = TripPlannerPagerAdapter(
            onJourneyBound = { journey -> pager.post { viewModel.loadMoreIfNeeded(journey) } },
            onSearch = viewModel::searchAgain,
        )
        pager.adapter = pagerAdapter
        binding.TripPlannerRemoveBtn.setOnClickListener {
            viewModel.state.value?.let { viewModel.removeRecent(it.searchId) }
        }
        binding.TripPlannerSettingsBtn.setOnClickListener {
            startActivity(Intent(requireContext(), SettingsActivity::class.java))
        }
        // The pages beside the one shown are bound before a swipe reaches them.
        pager.offscreenPageLimit = 1
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            // Once a swipe has settled: switching the search while the page still moved redrew the pages mid-animation,
            // and a fling past several pages switched at every one of them.
            override fun onPageScrollStateChanged(scrollState: Int) {
                if (scrollState == ViewPager2.SCROLL_STATE_DRAGGING) userSwiping = true
                if (scrollState != ViewPager2.SCROLL_STATE_IDLE) return
                // The page it settled on, by its search: one saved before the handler runs can move the pages under it.
                val settled = pagerAdapter.pages.getOrNull(pager.currentItem)?.searchId
                pager.post {
                    // The view is gone, or another drag began meanwhile, whose own end decides.
                    if (!pager.isAttachedToWindow || pager.scrollState != ViewPager2.SCROLL_STATE_IDLE) return@post
                    val swiped = userSwiping
                    userSwiping = false
                    val page = pagerAdapter.pages.firstOrNull { it.searchId == settled }
                        ?: pagerAdapter.pages.getOrNull(pager.currentItem) ?: return@post
                    val state = viewModel.state.value ?: return@post
                    when {
                        page.isNewTrip && state.criteria != null -> viewModel.startNewTrip()
                        !page.isNewTrip && page.searchId != state.searchId -> viewModel.showRecentSearch(page.searchId)
                        // Results that came during the swipe may have moved the pages; the pager follows them now.
                        swiped -> render(binding, pagerAdapter, state)
                    }
                }
            }
        })

        // The current search's first vehicles' live delays, while the planner is on screen.
        val delays = JourneyDelays(repository, idsbk, viewLifecycleOwner.lifecycleScope) { pagerAdapter.delays = it }
        var followsDelays = false
        fun followDelays() {
            if (followsDelays) delays.follow(viewModel.state.value?.journeys.orEmpty(), stopList)
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Back from Settings, an untouched new trip starts where the setting now says.
                viewModel.refreshNewTripOrigin()
                followsDelays = true
                try {
                    followDelays()
                    while (true) {
                        delay(DELAYS_REFRESH_MS)
                        delays.update()
                    }
                } finally {
                    followsDelays = false
                    delays.close()
                }
            }
        }

        // The stops and location reach the planner before its state is drawn.
        mainViewModel.stopList.observe(viewLifecycleOwner) { stops ->
            stopList = stops
            viewModel.setStops(stops)
            followDelays()
        }
        mainViewModel.actualLocation.observe(viewLifecycleOwner) {
            viewModel.onLocationAvailable(StopGps(lon = it.longitude, lat = it.latitude))
        }
        viewModel.state.observe(viewLifecycleOwner) {
            render(binding, pagerAdapter, it)
            followDelays()
        }
        binding.TripPlannerCurrentTrip.setOnClickListener {
            currentTrip?.let { startActivity(TripDetailActivity.intent(requireContext(), it)) }
        }
        ViewCompat.replaceAccessibilityAction(
            binding.TripPlannerCurrentTrip, AccessibilityActionCompat.ACTION_CLICK, getString(R.string.trip_current_action), null,
        )
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Only the journey matters here, not the trip's every step.
                followedTrips.trip.map { it?.journey }.distinctUntilChanged().collect { journey ->
                    currentTrip = journey
                    showCurrentTrip(binding)
                }
            }
        }
        binding.TripPlannerScheduledTrips.setOnClickListener {
            if (childFragmentManager.findFragmentByTag(SCHEDULED_TRIPS) == null) ScheduledTripsSheet().show(childFragmentManager, SCHEDULED_TRIPS)
        }
        ViewCompat.replaceAccessibilityAction(
            binding.TripPlannerScheduledTrips, AccessibilityActionCompat.ACTION_CLICK, getString(R.string.scheduled_trips_action), null,
        )
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                scheduledTrips.dropArrived()
                scheduledTrips.trips.collect { showScheduledTrips(binding) }
            }
        }

        binding.editTextFrom.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) openTypeAhead(binding, binding.editTextFrom, ORIGIN_FROM)
        }
        binding.editTextTo.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) openTypeAhead(binding, binding.editTextTo, ORIGIN_TO)
        }
        binding.switchBtn.setOnClickListener { viewModel.swap() }
        binding.timeDateBtn.setOnClickListener { openDatePicker() }
        binding.adPlanBtn.setOnClickListener {
            val arrival = viewModel.state.value?.arrivalDeparture != ArrivalDeparture.ARRIVAL
            viewModel.setArrivalDeparture(if (arrival) ArrivalDeparture.ARRIVAL else ArrivalDeparture.DEPARTURE)
            val message = if (arrival) R.string.trip_planner_set_arrival else R.string.trip_planner_set_departure
            view.showMessage(message, anchor = binding.TripPlannerSearch)
        }

        // Pickers shown before a configuration change come back without their listeners.
        (childFragmentManager.findFragmentByTag(DATE_PICKER) as? MaterialDatePicker<*>)?.let(::listenToDatePicker)
        childFragmentManager.fragments.filterIsInstance<MaterialTimePicker>().forEach { picker ->
            picker.tag?.removePrefix(TIME_PICKER_PREFIX)?.let { listenToTimePicker(picker, LocalDate.parse(it)) }
        }

        val activityFragments = requireActivity().supportFragmentManager
        backStackListener = FragmentManager.OnBackStackChangedListener {
            if (activityFragments.findFragmentById(R.id.tripSearchFragmentLayout) == null && binding.tripSearchFragmentLayout.isVisible) {
                binding.editTextFrom.clearFocus()
                binding.editTextTo.clearFocus()
                WindowCompat.getInsetsController(requireActivity().window, view).hide(WindowInsetsCompat.Type.ime())
                showSearchOverlay(binding, false)
                viewModel.state.value?.let { render(binding, pagerAdapter, it) }
            }
        }.also(activityFragments::addOnBackStackChangedListener)
    }

    override fun onDestroyView() {
        backStackListener?.let(requireActivity().supportFragmentManager::removeOnBackStackChangedListener)
        backStackListener = null
        super.onDestroyView()
    }

    private fun render(binding: FragmentTripPlannerBinding, pagerAdapter: TripPlannerPagerAdapter, state: TripPlannerState) {
        val searching = binding.tripSearchFragmentLayout.isVisible
        // While the type-ahead is open, the fields hold the filter being typed.
        if (!searching) {
            binding.editTextFrom.showText(endLabel(state.from, state.journeys, isFrom = true))
            binding.editTextTo.showText(endLabel(state.to, state.journeys, isFrom = false))
        }
        // Only a saved search's page can be removed, not the New trip page or a search that found nothing.
        binding.TripPlannerRemoveBtn.isVisible = state.criteria != null && state.recents.any { it.id == state.searchId }
        val mode = modeTitle(state)
        binding.adPlanBtn.isSelected = state.arrivalDeparture == ArrivalDeparture.ARRIVAL
        ViewCompat.setStateDescription(binding.adPlanBtn, mode)
        binding.adPlanBtn.tooltipText = mode
        val date = if (state.customDate) state.date.atZone(BRATISLAVA).format(dateButtonFormat) else getString(R.string.trip_planner_now)
        binding.timeDateBtn.contentDescription = getString(R.string.trip_planner_date_description, date)
        binding.timeDateBtn.tooltipText = binding.timeDateBtn.contentDescription

        val pager = binding.TripPlannerPager
        val shown = pagerAdapter.pages.getOrNull(pager.currentItem)?.searchId
        val pages = tripPlannerPages(state)
        pagerAdapter.submit(pages)
        val currentIndex = pages.indexOfFirst { it.isCurrent }
        when {
            // Moving the pager now would pull it back from the page being swiped to; it follows once the swipe settled.
            currentIndex < 0 || userSwiping -> Unit
            // A search from the New trip page takes its place, which moves on: show the search, not the page under it.
            currentIndex == pager.currentItem -> if (pages[currentIndex].searchId != shown) (pager[0] as RecyclerView).scrollToPosition(currentIndex)
            // The page on screen moved with the pages around it: only the position follows.
            pages[currentIndex].searchId == shown -> pager.setCurrentItem(currentIndex, false)
            // Before its first layout a smooth scroll stops at once and leaves the recreated pager on page 0.
            else -> pager.setCurrentItem(currentIndex, ValueAnimator.areAnimatorsEnabled() && pager.isLaidOut)
        }
        val newTrip = pages.getOrNull(currentIndex)?.isNewTrip == true
        showPageDots(binding.TripPlannerPageDots, pages.size, currentIndex.coerceAtLeast(0), searching, newTrip)
    }

    private fun showPageDots(dots: LinearLayout, count: Int, selected: Int, searching: Boolean, newTrip: Boolean) {
        dots.removeAllViews()
        dots.isVisible = count > 1 && !searching
        if (count <= 1) return
        val density = resources.displayMetrics.density
        val selectedColor = MaterialColors.getColor(dots, androidx.appcompat.R.attr.colorPrimary)
        val otherColor = MaterialColors.getColor(dots, com.google.android.material.R.attr.colorOnSurfaceVariant)
        repeat(count) { index ->
            val isSelected = index == selected
            dots.addView(View(dots.context).apply {
                setBackgroundResource(R.drawable.trip_planner_page_dot)
                backgroundTintList = ColorStateList.valueOf(if (isSelected) selectedColor else otherColor)
                alpha = if (isSelected) 1f else 0.3f
                layoutParams = LinearLayout.LayoutParams(
                    ((if (isSelected) 16 else 6) * density).roundToInt(),
                    (6 * density).roundToInt(),
                ).apply { marginStart = (3.5f * density).roundToInt(); marginEnd = marginStart }
            })
        }
        dots.contentDescription = getString(
            if (newTrip) R.string.trip_planner_new_trip_page else R.string.trip_planner_recent_page, selected + 1, count,
        )
    }

    /** iOS CurrentTripButton: "Current trip", "Start → End". */
    private fun showCurrentTrip(binding: FragmentTripPlannerBinding) {
        val parts = currentTrip?.parts
        binding.TripPlannerCurrentTrip.isVisible = parts != null && !binding.tripSearchFragmentLayout.isVisible
        parts ?: return
        val start = parts.first().startStopName ?: getString(R.string.trip_current_start)
        val end = parts.last().endStopName ?: getString(R.string.trip_current_end)
        binding.TripPlannerCurrentTripRoute.text = TextUtils.expandTemplate(getText(R.string.trip_detail_route), start, end)
        binding.TripPlannerCurrentTrip.contentDescription = getString(R.string.trip_current_spoken, start, end)
    }

    private fun showScheduledTrips(binding: FragmentTripPlannerBinding) {
        val count = scheduledTrips.trips.value.size
        binding.TripPlannerScheduledTrips.isVisible = count > 0 && !binding.tripSearchFragmentLayout.isVisible
        val text = getString(R.string.scheduled_trips_count, count)
        binding.TripPlannerScheduledTripsCount.text = text
        binding.TripPlannerScheduledTrips.contentDescription = text
    }

    private fun showSearchOverlay(binding: FragmentTripPlannerBinding, shown: Boolean) {
        binding.tripSearchFragmentLayout.isVisible = shown
        showCurrentTrip(binding)
        showScheduledTrips(binding)
        binding.TripPlannerHeader.isVisible = !shown
        binding.TripPlannerPager.isVisible = !shown
        binding.TripPlannerPageDots.isVisible = !shown && binding.TripPlannerPageDots.childCount > 1
    }

    private fun openTypeAhead(binding: FragmentTripPlannerBinding, field: EditText, origin: String) {
        if (stopList.isEmpty()) {
            field.clearFocus()
            binding.root.showMessage(R.string.no_connection, anchor = binding.TripPlannerSearch)
            return
        }
        val fragments = requireActivity().supportFragmentManager
        if (fragments.backStackEntryCount > 0) {
            // Moving between the fields: the type-ahead reopens for the other one.
            fragments.popBackStackImmediate(TYPE_AHEAD, FragmentManager.POP_BACK_STACK_INCLUSIVE)
            field.requestFocus()
            return
        }
        showSearchOverlay(binding, true)
        val typeAhead = TypeAheadFragment().apply {
            arguments = Bundle().apply {
                putSerializable("stopsList", stopList)
                putBoolean("directions", false)
                putString("origin", origin)
            }
        }
        fragments.beginTransaction().replace(R.id.tripSearchFragmentLayout, typeAhead).addToBackStack(TYPE_AHEAD).commit()
    }

    private fun openDatePicker() {
        val state = viewModel.state.value ?: return
        val picker = MaterialDatePicker.Builder.datePicker()
            .setTitleText(modeTitle(state))
            .setSelection(state.date.atZone(BRATISLAVA).toLocalDate().utcMillis())
            .setCalendarConstraints(
                CalendarConstraints.Builder()
                    .setValidator(DateValidatorPointForward.from(LocalDate.now(BRATISLAVA).minusDays(1).utcMillis()))
                    .build()
            )
            .setNegativeButtonText(R.string.trip_planner_now_action)
            .build()
        picker.show(childFragmentManager, DATE_PICKER)
        listenToDatePicker(picker)
    }

    private fun listenToDatePicker(picker: MaterialDatePicker<*>) {
        picker.clearOnPositiveButtonClickListeners()
        picker.clearOnNegativeButtonClickListeners()
        picker.addOnPositiveButtonClickListener(MaterialPickerOnPositiveButtonClickListener<Any?> { selection ->
            (selection as? Long)?.let { openTimePicker(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()) }
        })
        picker.addOnNegativeButtonClickListener { viewModel.resetDateToNow() }
    }

    private fun openTimePicker(day: LocalDate) {
        val state = viewModel.state.value ?: return
        val time = state.date.atZone(BRATISLAVA)
        val picker = MaterialTimePicker.Builder()
            .setTimeFormat(TimeFormat.CLOCK_24H)
            .setHour(time.hour)
            .setMinute(time.minute)
            .setTitleText(modeTitle(state))
            .setNegativeButtonText(R.string.trip_planner_now_action)
            .build()
        picker.show(childFragmentManager, TIME_PICKER_PREFIX + day)
        listenToTimePicker(picker, day)
    }

    private fun listenToTimePicker(picker: MaterialTimePicker, day: LocalDate) {
        picker.clearOnPositiveButtonClickListeners()
        picker.clearOnNegativeButtonClickListeners()
        picker.addOnPositiveButtonClickListener {
            viewModel.setDate(day.atTime(picker.hour, picker.minute).atZone(BRATISLAVA).toInstant())
        }
        picker.addOnNegativeButtonClickListener { viewModel.resetDateToNow() }
    }

    private fun modeTitle(state: TripPlannerState) = getString(
        if (state.arrivalDeparture == ArrivalDeparture.ARRIVAL) R.string.trip_planner_arrival else R.string.trip_planner_departure
    )

    /** A stop's name; the current location or a place, and the stop a planner that only takes stops planned with. */
    private fun endLabel(end: Stop?, journeys: List<Journey>?, isFrom: Boolean): String {
        val name = when {
            end == null -> return ""
            end.isActualLocation -> getString(R.string.trip_planner_current_location)
            else -> end.name
        }
        return plannedStopName(end, journeys, isFrom)?.let { getString(R.string.trip_planner_end_near_stop, name, it) } ?: name
    }

    private fun EditText.showText(value: String) {
        if (text.toString() != value) setText(value)
    }

    private fun LocalDate.utcMillis() = atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    private companion object {
        const val TYPE_AHEAD = "tripTypeAhead"
        const val DELAYS_REFRESH_MS = 60_000L
        // The type-ahead finds its field by these.
        const val ORIGIN_FROM = "editTextFrom"
        const val ORIGIN_TO = "editTextTo"
        const val DATE_PICKER = "tripDatePicker"
        const val SCHEDULED_TRIPS = "scheduledTrips"
        /** Followed by the picked day, which the time picker needs after a configuration change. */
        const val TIME_PICKER_PREFIX = "tripTimePicker:"
        val dateButtonFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM H:mm")
    }
}
