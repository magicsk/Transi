package eu.magicsk.transi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import dagger.hilt.android.AndroidEntryPoint
import eu.magicsk.transi.data.models.hasArrived
import eu.magicsk.transi.repository.ScheduledTrips
import java.time.Instant
import javax.inject.Inject

/** A scheduled trip's alarms, and arming them again after a reboot. */
@AndroidEntryPoint
class ScheduledTripReceiver : BroadcastReceiver() {
    @Inject
    lateinit var scheduledTrips: ScheduledTrips

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) return scheduledTrips.rearm()
        val trip = scheduledTrips.trip(intent.data?.schemeSpecificPart) ?: return
        when {
            // A late alarm.
            trip.journey.hasArrived(Instant.now(), emptyMap()) -> scheduledTrips.cancel(trip)
            intent.action == ScheduledTrips.ACTION_REMIND -> scheduledTrips.remind(trip)
            // Turned off since it was scheduled: a trip that can't show would follow unseen, with no way to end it.
            intent.action == ScheduledTrips.ACTION_START && !NotificationManagerCompat.from(context).areNotificationsEnabled() ->
                scheduledTrips.cancel(trip)
            intent.action == ScheduledTrips.ACTION_START -> try {
                LiveUpdatesService.startTrip(context, trip.journey, scheduled = true)
            } catch (_: RuntimeException) {
                // ForegroundServiceStartNotAllowedException or SecurityException: from the reminder it starts on screen.
                scheduledTrips.remind(trip)
            }
        }
    }
}
