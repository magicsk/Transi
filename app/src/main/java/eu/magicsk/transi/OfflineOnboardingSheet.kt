package eu.magicsk.transi

import android.content.SharedPreferences
import android.os.Bundle
import android.view.View
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import dagger.hilt.android.AndroidEntryPoint
import eu.magicsk.transi.databinding.OfflineOnboardingSheetBinding
import eu.magicsk.transi.timetable.TimetableDatabase
import eu.magicsk.transi.timetable.text
import eu.magicsk.transi.util.Prefs
import kotlinx.coroutines.launch
import javax.inject.Inject

/** First-launch question whether to use offline timetables and the offline trip planner; the switches are the Settings ones. */
@AndroidEntryPoint
class OfflineOnboardingSheet : BottomSheetDialogFragment(R.layout.offline_onboarding_sheet) {
    @Inject
    lateinit var timetableDatabase: TimetableDatabase

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val prefs = Prefs.get(requireContext())
        // Done once shown, so swiping, back or Continue all count and a rotation never shows it again.
        prefs.edit { putBoolean(Prefs.OFFLINE_ONBOARDING_DONE, true) }
        requireDialog().setTitle(R.string.offline_onboarding_title)
        (requireDialog() as BottomSheetDialog).behavior.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }

        val binding = OfflineOnboardingSheetBinding.bind(view)
        ViewCompat.setAccessibilityHeading(binding.offlineOnboardingTitle, true)
        binding.offlineOnboardingTimetables.isChecked = timetableDatabase.isOfflineEnabled
        binding.offlineOnboardingTripPlanner.isChecked = prefs.getBoolean(Prefs.OFFLINE_TRIP_PLANNER, false)
        binding.offlineOnboardingTimetables.setOnCheckedChangeListener { _, checked ->
            // Also fires when the planner switch turns this on, or when the view state is restored.
            if (checked != timetableDatabase.isOfflineEnabled) timetableDatabase.setOfflineEnabled(checked)
            // The offline planner needs the timetables: it goes off with them.
            if (!checked) binding.offlineOnboardingTripPlanner.isChecked = false
        }
        binding.offlineOnboardingTripPlanner.setOnCheckedChangeListener { _, checked ->
            prefs.edit { putBoolean(Prefs.OFFLINE_TRIP_PLANNER, checked) }
            if (checked && timetableDatabase.enableForTripPlanner()) binding.offlineOnboardingTimetables.isChecked = true
        }
        binding.offlineOnboardingContinue.setOnClickListener { dismiss() }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                timetableDatabase.state.collect { state ->
                    val text = state.text(requireContext())
                    binding.offlineOnboardingStatus.text = text
                    binding.offlineOnboardingStatus.isVisible = text != null
                }
            }
        }
    }

    companion object {
        private const val TAG = "offlineOnboarding"

        /** Whether to show the sheet: once, and only while both offline settings are off. Null when it is already done. */
        fun shouldShow(done: Boolean, offlineTimetables: Boolean, offlineTripPlanner: Boolean): Boolean? =
            if (done) null else !offlineTimetables && !offlineTripPlanner

        private fun shouldShow(prefs: SharedPreferences) = shouldShow(
            done = prefs.getBoolean(Prefs.OFFLINE_ONBOARDING_DONE, false),
            offlineTimetables = prefs.getBoolean(Prefs.OFFLINE_TIMETABLES, false),
            offlineTripPlanner = prefs.getBoolean(Prefs.OFFLINE_TRIP_PLANNER, false),
        )

        /**
         * Shows the sheet on a first launch ([firstCreate]) that needs it; true while it is showing, including after a rotation,
         * so the update dialog and What's New wait for a later launch instead of stacking on it.
         */
        fun showIfNeeded(activity: FragmentActivity, firstCreate: Boolean): Boolean {
            val fragmentManager = activity.supportFragmentManager
            if (fragmentManager.findFragmentByTag(TAG) != null) return true
            if (!firstCreate) return false
            val prefs = Prefs.get(activity)
            return when (shouldShow(prefs)) {
                null -> false
                false -> {
                    prefs.edit { putBoolean(Prefs.OFFLINE_ONBOARDING_DONE, true) }
                    false
                }
                true -> {
                    OfflineOnboardingSheet().show(fragmentManager, TAG)
                    true
                }
            }
        }
    }
}
