package eu.magicsk.transi

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import eu.magicsk.transi.data.models.FollowedTrip
import eu.magicsk.transi.data.models.TripStep
import eu.magicsk.transi.data.models.resolve
import eu.magicsk.transi.repository.FollowedTrips
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The followed trip's question in a dialog over whichever of the app's screens is on top (iOS TripQuestionAlert), with the
 * notification's two answers; it goes once the question is answered or settled by itself. Every activity [attach]es one.
 * The screen started last shows it: one starting takes it over from the one below, which stops only after, and one
 * stopping takes its own down. Answered or put away, it stays away until the app comes on screen again; the trip detail
 * and the notification keep both answers. Main thread only.
 */
class TripQuestion private constructor(private val activity: AppCompatActivity, private val trips: FollowedTrips) : DefaultLifecycleObserver {
    private val id = ++created
    private var dialog: AlertDialog? = null
    /** The ride [dialog] asks about, which a refresh may swap for another while it shows. */
    private var asked: Int? = null
    private var watching: Job? = null

    override fun onStart(owner: LifecycleOwner) {
        // The app came on screen: not another screen over or back to one, nor this one recreated.
        if (started++ == 0 && !recreating) putAway = null
        recreating = false
        top.value = id
        watching = activity.lifecycleScope.launch {
            combine(trips.trip, top) { trip, top -> trip to (top == id) }.collect { (trip, shows) -> if (shows) ask(trip) else dismiss() }
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        started--
        recreating = activity.isChangingConfigurations
        if (top.value == id) top.value = 0
        watching?.cancel()
        watching = null
        dismiss()
    }

    private fun ask(trip: FollowedTrip?) {
        val part = trip?.missed?.part?.takeIf { trip.state.step == TripStep.QUESTION }
        if (trip == null || part == null) {
            dismiss()
            putAway = null
            return
        }
        val title = trip.state.title.resolve(activity)
        val message = trip.state.detail.resolve(activity)
        dialog?.let {
            it.setTitle(title)
            it.setMessage(message)
            asked = part
            return
        }
        // A screen going away would only flash it.
        if (part == putAway || activity.isFinishing) return
        val shown = MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.trip_question_on_it) { _, _ -> LiveUpdatesService.keepFollowingTrip(activity) }
            .setNegativeButton(R.string.trip_question_other_connections) { _, _ -> LiveUpdatesService.confirmMissedTrip(activity) }
            .create()
        // The listener runs after dismiss() returns, so one taken down here has already let go of it.
        shown.setOnDismissListener {
            if (dialog !== shown) return@setOnDismissListener
            dialog = null
            putAway = asked
        }
        shown.show()
        dialog = shown
        asked = part
    }

    private fun dismiss() {
        val shown = dialog ?: return
        dialog = null
        shown.dismiss()
    }

    companion object {
        private var created = 0
        /** The id of the started screen that shows the question; 0 while none is started. */
        private val top = MutableStateFlow(0)
        private var started = 0
        /** The ride asked about whose dialog was answered or put away. */
        private var putAway: Int? = null
        /** The last screen to stop is being recreated for a configuration change. */
        private var recreating = false

        fun attach(activity: AppCompatActivity, trips: FollowedTrips) = activity.lifecycle.addObserver(TripQuestion(activity, trips))
    }
}
