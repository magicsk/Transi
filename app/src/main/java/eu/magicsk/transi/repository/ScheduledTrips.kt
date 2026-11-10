package eu.magicsk.transi.repository

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import eu.magicsk.transi.MainActivity
import eu.magicsk.transi.R
import eu.magicsk.transi.ScheduledTripReceiver
import eu.magicsk.transi.TripDetailActivity
import eu.magicsk.transi.data.models.Journey
import eu.magicsk.transi.data.models.ScheduledTrip
import eu.magicsk.transi.data.models.decodeScheduledTrips
import eu.magicsk.transi.data.models.encodeScheduledTrips
import eu.magicsk.transi.data.models.hasArrived
import eu.magicsk.transi.data.models.reminderText
import eu.magicsk.transi.data.models.resolve
import eu.magicsk.transi.data.models.scheduledTripReminderMinutes
import eu.magicsk.transi.util.Prefs
import eu.magicsk.transi.util.intPref
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The scheduled trips, soonest first (iOS TripScheduleController): their saved copy, their alarms ([ScheduledTripReceiver]
 * starts the trip or posts the reminder) and their reminders. LiveUpdatesService removes one when it starts following
 * its journey. Use on the main thread.
 */
@Singleton
class ScheduledTrips @Inject constructor(@ApplicationContext private val context: Context) {
    private val prefs = Prefs.get(context)
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val current = MutableStateFlow(decodeScheduledTrips(prefs.getString(Prefs.SCHEDULED_TRIPS, null)))

    val trips: StateFlow<List<ScheduledTrip>> = current.asStateFlow()

    fun trip(id: String?): ScheduledTrip? = current.value.firstOrNull { it.id == id }

    fun trip(journey: Journey): ScheduledTrip? = current.value.firstOrNull { it.journey.sameRidesKey == journey.sameRidesKey }

    /** Schedules [journey] with the times from Settings, which it keeps if they change later. */
    fun schedule(journey: Journey) {
        if (trip(journey) != null) return
        val departure = journey.parts.first().startDeparture
        val (start, reminder) = leadMinutes(context)
        fun before(minutes: Int) = departure.minusSeconds(minutes * 60L)
        val trip = ScheduledTrip(UUID.randomUUID().toString(), journey, start?.let(::before), reminder?.let(::before))
        save(current.value + trip)
        arm(trip)
    }

    /** Removes [trip] with its alarms and its reminder. */
    fun cancel(trip: ScheduledTrip) {
        save(current.value.filter { it.id != trip.id })
        alarms.cancel(alarm(trip, ACTION_START))
        alarms.cancel(alarm(trip, ACTION_REMIND))
        notifications.cancel(trip.id, REMINDER_NOTIFICATION_ID)
    }

    /** Drops the trips that have arrived, as timetabled. */
    fun dropArrived() {
        val now = Instant.now()
        current.value.filter { it.journey.hasArrived(now, emptyMap()) }.forEach(::cancel)
    }

    /** Drops the trips that have arrived and arms the others' alarms again, which only reboots and force stops lose; an alarm already due fires at once. */
    fun rearm() {
        dropArrived()
        current.value.forEach(::arm)
    }

    /**
     * Posts the reminder of [trip], whose tap starts it from the screen so the location can be asked for. Also what a start
     * the system refused falls back to, which then isn't tried again.
     */
    fun remind(trip: ScheduledTrip) {
        val now = Instant.now()
        // Only stored before a journey without a ride could no longer be scheduled: dropped, so its alarm doesn't come back.
        val text = trip.journey.reminderText(now) ?: return cancel(trip)
        val start = opening(trip, ACTION_START)
        val body = text.body.resolve(context)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_REMINDERS, context.getString(R.string.scheduled_trip_reminders_channel), NotificationManager.IMPORTANCE_HIGH)
                .apply { description = context.getString(R.string.scheduled_trip_reminders_channel_description) },
        )
        notifications.notify(
            trip.id, REMINDER_NOTIFICATION_ID,
            NotificationCompat.Builder(context, CHANNEL_REMINDERS)
                .setSmallIcon(R.drawable.ic_bus)
                .setContentTitle(text.title.resolve(context))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(start)
                .addAction(0, context.getString(R.string.trip_start), start)
                .addAction(0, context.getString(R.string.scheduled_trip_view), opening(trip, ACTION_VIEW))
                // Pointless once the journey has arrived; removed earlier when the trip starts or is cancelled.
                .setTimeoutAfter(Duration.between(now, trip.journey.parts.last().endArrival).toMillis())
                .build(),
        )
        val updated = trip.copy(startsAt = trip.startsAt?.takeIf { it > now }, remindsAt = null)
        save(current.value.map { if (it.id == trip.id) updated else it })
    }

    private fun save(trips: List<ScheduledTrip>) {
        current.value = trips.sortedBy { it.journey.parts.first().startDeparture }
        prefs.edit { putString(Prefs.SCHEDULED_TRIPS, encodeScheduledTrips(current.value)) }
    }

    private fun arm(trip: ScheduledTrip) {
        trip.startsAt?.let { arm(it, alarm(trip, ACTION_START)) }
        trip.remindsAt?.let { arm(it, alarm(trip, ACTION_REMIND)) }
    }

    // Armed before the permission was revoked, the start comes late and the receiver posts the reminder instead.
    private fun arm(at: Instant, operation: PendingIntent) {
        if (canArmExactly(context)) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.toEpochMilli(), operation)
        } else {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.toEpochMilli(), operation)
        }
    }

    private fun alarm(trip: ScheduledTrip, action: String) = PendingIntent.getBroadcast(
        context, 0, Intent(context, ScheduledTripReceiver::class.java).setAction(action).setData(uri(trip)),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** The trip's detail above the app, as [TripDetailActivity] handles [action]. */
    private fun opening(trip: ScheduledTrip, action: String) = PendingIntent.getActivities(
        context, 0,
        arrayOf(
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            TripDetailActivity.intent(context, trip.journey).setAction(action).setData(uri(trip)),
        ),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun uri(trip: ScheduledTrip) = Uri.fromParts("scheduled-trip", trip.id, null)

    companion object {
        const val ACTION_START = "eu.magicsk.transi.action.START_SCHEDULED_TRIP"
        const val ACTION_REMIND = "eu.magicsk.transi.action.REMIND_SCHEDULED_TRIP"
        private const val ACTION_VIEW = "eu.magicsk.transi.action.VIEW_SCHEDULED_TRIP"
        private const val CHANNEL_REMINDERS = "trip_reminders"
        // LiveUpdatesService uses 2 and from 100, the planner's journey 1.
        private const val REMINDER_NOTIFICATION_ID = 3

        /**
         * How many minutes before departure a trip scheduled now starts and reminds, from Settings. The start is null when
         * it can't be armed exactly: the trip then only starts from its reminder.
         */
        fun leadMinutes(context: Context): Pair<Int?, Int?> {
            val prefs = Prefs.get(context)
            val armed = canArmExactly(context)
            val start = prefs.intPref(Prefs.TRIP_START_MINUTES, Prefs.TRIP_SCHEDULE_MINUTES_DEFAULT)
            val reminder = scheduledTripReminderMinutes(prefs.intPref(Prefs.TRIP_REMINDER_MINUTES, Prefs.TRIP_SCHEDULE_MINUTES_DEFAULT), start, armed)
            return start.takeIf { armed } to reminder
        }

        /** Refused only on Android 12L and lower, whose users can revoke exact alarms: the trip then only starts from its reminder. */
        private fun canArmExactly(context: Context) =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S || context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    }
}
