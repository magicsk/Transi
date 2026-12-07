package eu.magicsk.transi

import android.os.Bundle
import android.view.View
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import eu.magicsk.transi.databinding.FragmentTimetableDetailBinding
import eu.magicsk.transi.databinding.TimetableHourItemBinding
import eu.magicsk.transi.timetable.ARG_DATE
import eu.magicsk.transi.timetable.ARG_DIRECTION_ID
import eu.magicsk.transi.timetable.ARG_DIRECTION_NAME
import eu.magicsk.transi.timetable.ARG_ROUTE_ID
import eu.magicsk.transi.timetable.ARG_SHORT_NAME
import eu.magicsk.transi.timetable.ARG_SOURCE
import eu.magicsk.transi.timetable.ARG_STATION_ID
import eu.magicsk.transi.timetable.ARG_STATION_NAME
import eu.magicsk.transi.timetable.ARG_STOP_CODE
import eu.magicsk.transi.timetable.TimetableSource
import eu.magicsk.transi.timetable.groupByHour
import eu.magicsk.transi.timetable.leftClosedOfflineDatabase
import eu.magicsk.transi.timetable.showTimetableError
import eu.magicsk.transi.util.customizeLineText
import eu.magicsk.transi.view_models.TimetablesViewModel
import kotlinx.coroutines.launch
import java.time.LocalDate

/** A stop's departures of one direction on the chosen day, one row per hour. */
class TimetableDetailFragment : Fragment(R.layout.fragment_timetable_detail) {
    private val viewModel: TimetablesViewModel by activityViewModels()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = FragmentTimetableDetailBinding.bind(view)
        val args = requireArguments()
        val shortName = args.getString(ARG_SHORT_NAME).orEmpty()
        customizeLineText(binding.TimetableDetailLine, shortName, requireContext(), resources)
        binding.TimetableDetailLine.contentDescription = getString(R.string.timetable_line_description, shortName)
        binding.TimetableDetailDirection.text = args.getString(ARG_DIRECTION_NAME)
        // iOS: two lines for a branch's whole name, as many as it takes at the largest text sizes.
        if (resources.configuration.fontScale >= 1.3f) binding.TimetableDetailDirection.maxLines = Int.MAX_VALUE
        binding.TimetableDetailStop.text = args.getString(ARG_STATION_NAME)
        load(binding, args)
    }

    private fun load(binding: FragmentTimetableDetailBinding, args: Bundle) {
        val source = TimetableSource.valueOf(args.getString(ARG_SOURCE)!!)
        if (leftClosedOfflineDatabase(source, viewModel.isOfflineSource)) return
        binding.TimetableDetailLoading.isVisible = true
        viewLifecycleOwner.lifecycleScope.launch {
            val minutes = viewModel.stopTimes(
                routeId = args.getInt(ARG_ROUTE_ID),
                shortName = args.getString(ARG_SHORT_NAME).orEmpty(),
                source = source,
                directionId = args.getInt(ARG_DIRECTION_ID),
                directionName = args.getString(ARG_DIRECTION_NAME).orEmpty(),
                date = LocalDate.ofEpochDay(args.getLong(ARG_DATE)),
                stationId = args.getInt(ARG_STATION_ID),
                stopCode = args.getString(ARG_STOP_CODE),
            )
            binding.TimetableDetailLoading.isVisible = false
            if (minutes == null) {
                showTimetableError(
                    R.string.timetable_error,
                    onRetry = { load(binding, args) },
                    onCancel = { findNavController().popBackStack() },
                )
                return@launch
            }
            binding.TimetableDetailHours.removeAllViews()
            groupByHour(minutes).forEach { hour ->
                val row = TimetableHourItemBinding.inflate(layoutInflater, binding.TimetableDetailHours, true)
                row.TimetableHourItemHour.text = hour.hour
                // Wraps at the spaces: a busy hour used to hide its later departures off the row.
                row.TimetableHourItemMinutes.text = hour.minutes.joinToString("   ")
                // One element per hour, each departure read as a time rather than a bare number.
                val times = hour.minutes.joinToString(", ") { "${hour.hour}:$it" }
                row.root.contentDescription =
                    if (hour.nextDay) getString(R.string.timetable_hour_next_day_description, times) else times
            }
        }
    }
}
