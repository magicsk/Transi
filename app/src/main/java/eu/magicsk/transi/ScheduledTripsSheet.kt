package eu.magicsk.transi

import android.os.Bundle
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import dagger.hilt.android.AndroidEntryPoint
import eu.magicsk.transi.adapters.addLineBadges
import eu.magicsk.transi.adapters.dayAndTime
import eu.magicsk.transi.data.models.ScheduledTrip
import eu.magicsk.transi.data.models.lines
import eu.magicsk.transi.databinding.ScheduledTripRowBinding
import eu.magicsk.transi.databinding.SheetScheduledTripsBinding
import eu.magicsk.transi.repository.ScheduledTrips
import eu.magicsk.transi.util.clock
import kotlinx.coroutines.launch
import javax.inject.Inject

/** The scheduled trips, soonest first: each opens its detail and can be cancelled. Closes with the last one. */
@AndroidEntryPoint
class ScheduledTripsSheet : BottomSheetDialogFragment(R.layout.sheet_scheduled_trips) {
    @Inject
    lateinit var scheduledTrips: ScheduledTrips

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = SheetScheduledTripsBinding.bind(view)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                scheduledTrips.dropArrived()
                scheduledTrips.trips.collect { trips ->
                    if (trips.isEmpty()) dismiss()
                    binding.scheduledTripsList.removeAllViews()
                    trips.forEach { addRow(binding, it) }
                }
            }
        }
    }

    private fun addRow(binding: SheetScheduledTripsBinding, trip: ScheduledTrip) {
        val context = requireContext()
        val first = trip.journey.parts.first()
        val last = trip.journey.parts.last()
        val row = ScheduledTripRowBinding.inflate(LayoutInflater.from(context), binding.scheduledTripsList, true)
        val lines = trip.journey.lines().map { it ?: "?" }
        val from = first.startStopName ?: getString(R.string.trip_current_start)
        val to = last.endStopName ?: getString(R.string.trip_current_end)
        val times = getString(R.string.scheduled_trip_times, dayAndTime(context, first.startDeparture), clock(last.endArrival))
        row.scheduledTripLines.addLineBadges(lines)
        row.scheduledTripTimes.text = times
        row.scheduledTripRoute.text = TextUtils.expandTemplate(getText(R.string.trip_detail_route), from, to)
        row.scheduledTripOpen.contentDescription = getString(
            R.string.scheduled_trip_spoken, lines.joinToString(getString(R.string.trip_alternative_lines_separator)), from, to, times,
        )
        row.scheduledTripOpen.setOnClickListener {
            startActivity(TripDetailActivity.intent(context, trip.journey))
            dismiss()
        }
        ViewCompat.replaceAccessibilityAction(
            row.scheduledTripOpen, AccessibilityActionCompat.ACTION_CLICK, getString(R.string.trip_detail_open), null,
        )
        row.scheduledTripCancel.contentDescription = getString(R.string.scheduled_trip_cancel_spoken, from, to, times)
        row.scheduledTripCancel.setOnClickListener { scheduledTrips.cancel(trip) }
    }
}
