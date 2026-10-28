package eu.magicsk.transi

import android.os.Bundle
import android.text.InputType
import android.text.SpannableString
import android.text.format.Formatter
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SeekBarPreference
import androidx.preference.SwitchPreferenceCompat
import com.google.android.material.color.MaterialColors
import com.google.android.material.datepicker.MaterialDatePicker
import com.google.android.material.datepicker.MaterialPickerOnPositiveButtonClickListener
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import eu.magicsk.transi.data.models.BRATISLAVA
import eu.magicsk.transi.data.models.SeasonPass
import eu.magicsk.transi.data.remote.responses.Stop
import eu.magicsk.transi.repository.TicketCatalogueProvider
import eu.magicsk.transi.timetable.TimetableDatabase
import eu.magicsk.transi.timetable.TimetableDownloadState
import eu.magicsk.transi.timetable.showWhileViewExists
import eu.magicsk.transi.timetable.text
import eu.magicsk.transi.util.Prefs
import eu.magicsk.transi.util.favoriteStopIds
import eu.magicsk.transi.util.readCachedStops
import eu.magicsk.transi.util.seasonPass
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val PASS_DATE_PICKER = "pass_valid_from_picker"

@AndroidEntryPoint
class SettingsFragment : PreferenceFragmentCompat() {
    @Inject
    lateinit var timetableDatabase: TimetableDatabase

    @Inject
    lateinit var ticketCatalogueProvider: TicketCatalogueProvider

    /** The cached stops list, read once off the main thread for the rows that name stops. */
    private val cachedStops by lazy {
        val context = requireContext().applicationContext
        lifecycleScope.async { withContext(Dispatchers.IO) { readCachedStops(context) }.orEmpty() }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = Prefs.FILE
        // One XML per section, in the iOS order.
        val sections = listOf(
            R.xml.prefs_general,
            R.xml.prefs_live_updates,
            R.xml.prefs_notification_triggers,
            R.xml.prefs_timetables,
            R.xml.prefs_trip_planner,
            R.xml.prefs_scheduled_trips,
            R.xml.prefs_my_pass,
            R.xml.prefs_developer,
        )
        setPreferencesFromResource(sections.first(), rootKey)
        sections.drop(1).forEach(::addPreferencesFromResource)
        bindGeneral()
        bindLiveUpdates()
        bindTimetables()
        bindTripPlanner()
        bindMyPass()
        bindDeveloper()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        showAsCards()
    }

    override fun onDisplayPreferenceDialog(preference: Preference) {
        if (!showMaterialPreferenceDialog(preference)) super.onDisplayPreferenceDialog(preference)
    }

    // The threshold's title shows it as iOS does ("X min Y sec"); dragging snaps to the iOS stepper's 30 s steps.
    private fun bindLiveUpdates() {
        val threshold = requireNotNull(findPreference<SeekBarPreference>(Prefs.LIVE_ACTIVITY_THRESHOLD))
        fun showTitle(seconds: Int) {
            val minutes = getString(R.string.pref_live_updates_threshold_minutes, seconds / 60)
            val rest = resources.getQuantityString(R.plurals.pref_live_updates_threshold_seconds, seconds % 60, seconds % 60)
            val value = when {
                seconds % 60 == 0 -> minutes
                seconds < 60 -> rest
                else -> getString(R.string.pref_live_updates_threshold_minutes_seconds, minutes, rest)
            }
            threshold.title = getString(R.string.pref_live_updates_threshold, value)
        }
        showTitle(threshold.value)
        threshold.setOnPreferenceChangeListener { _, newValue ->
            val seconds = newValue as? Int ?: return@setOnPreferenceChangeListener false
            val step = (seconds + 15) / 30 * 30
            // Stores the step instead; rejecting the raw value moves the bar back to it.
            if (step != seconds) threshold.value = step
            showTitle(step)
            step == seconds
        }
    }

    // The switch summary follows the download state.
    private fun bindTimetables() {
        val offline = requireNotNull(findPreference<SwitchPreferenceCompat>(Prefs.OFFLINE_TIMETABLES))
        val delete = requireNotNull(findPreference<Preference>("timetable_delete_database"))
        offline.isChecked = timetableDatabase.isOfflineEnabled
        offline.setOnPreferenceChangeListener { _, enabled ->
            timetableDatabase.setOfflineEnabled(enabled == true)
            true
        }
        val deleteTitle = getString(R.string.timetable_delete_database)
        val errorColor = MaterialColors.getColor(requireContext(), androidx.appcompat.R.attr.colorError, deleteTitle)
        // setTitle ignores a title equal in text to the current one, spans included, hence the reset.
        delete.title = null
        delete.title = SpannableString(deleteTitle).apply {
            setSpan(ForegroundColorSpan(errorColor), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        delete.setOnPreferenceClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                // Says how much space deleting frees, when anything is downloaded.
                val size = withContext(Dispatchers.IO) { timetableDatabase.sizeOnDisk() }
                val message = if (size > 0) {
                    getString(R.string.settings_delete_database_message_size, Formatter.formatShortFileSize(requireContext(), size))
                } else {
                    getString(R.string.settings_delete_database_message)
                }
                showWhileViewExists(
                    MaterialAlertDialogBuilder(requireContext(), R.style.ThemeOverlay_Transi_DestructiveDialog)
                        .setIcon(R.drawable.ic_delete)
                        .setTitle(R.string.settings_delete_database_title)
                        .setMessage(message)
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.timetable_delete) { _, _ ->
                            timetableDatabase.delete()
                            offline.isChecked = false
                        }
                )
            }
            true
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                timetableDatabase.state.collect { state ->
                    offline.summary = state.text(requireContext()) ?: getString(
                        if (state == TimetableDownloadState.Ready) R.string.timetable_db_ready else R.string.offline_timetables_summary
                    )
                }
            }
        }
    }

    // The default stop summary and its stop picker.
    private fun bindGeneral() {
        val preference = requireNotNull(findPreference<Preference>(Prefs.DEFAULT_STOP_ID))
        val prefs = Prefs.get(requireContext())
        var stops: List<Stop>? = null
        fun updateSummary() {
            val stopId = prefs.getInt(Prefs.DEFAULT_STOP_ID, -1)
            preference.summary = when {
                stopId <= 0 -> getString(R.string.table_actual_location)
                else -> stops?.let { list -> list.firstOrNull { it.id == stopId }?.name ?: getString(R.string.pref_unknown_stop) }
            }
        }
        val picker = registerForActivityResult(StopPickerActivity.PickStop()) { stopId ->
            if (stopId != null) {
                prefs.edit { putInt(Prefs.DEFAULT_STOP_ID, stopId) }
                updateSummary()
            }
        }
        preference.setOnPreferenceClickListener {
            picker.launch(Unit)
            true
        }
        updateSummary()
        lifecycleScope.launch {
            stops = cachedStops.await()
            updateSummary()
        }
    }

    /** "My pass": the pass length, its first day (a Bratislava day), its zones and whether it was bought with a bank card. */
    private fun bindMyPass() {
        val prefs = Prefs.get(requireContext())
        val days = requireNotNull(findPreference<ListPreference>(Prefs.PASS_DAYS))
        val validFrom = requireNotNull(findPreference<Preference>(Prefs.PASS_VALID_FROM))
        val validUntil = requireNotNull(findPreference<Preference>("pass_valid_until"))
        val zones = requireNotNull(findPreference<Preference>(Prefs.PASS_ZONES))
        val passRows = listOf(
            validFrom, validUntil, zones,
            requireNotNull(findPreference<Preference>(Prefs.PASS_BANK_CARD)),
            requireNotNull(findPreference<Preference>("pass_footer")),
        )
        fun update() {
            val pass = prefs.seasonPass()
            passRows.forEach { it.isVisible = pass != null }
            if (pass == null) return
            validFrom.summary = SeasonPass.formatDay(pass.start)
            validUntil.summary = SeasonPass.formatDay(pass.lastDay)
        }

        days.entries = arrayOf<CharSequence>(getString(R.string.pass_none)) +
            SeasonPass.DURATIONS.map { resources.getQuantityString(R.plurals.pass_days, it, it) }
        days.entryValues = arrayOf<CharSequence>("0") + SeasonPass.DURATIONS.map(Int::toString)
        days.value = prefs.getInt(Prefs.PASS_DAYS, 0).toString()
        days.setOnPreferenceChangeListener { _, value ->
            val selected = (value as? String)?.toIntOrNull() ?: return@setOnPreferenceChangeListener false
            prefs.edit {
                putInt(Prefs.PASS_DAYS, selected)
                // A new pass starts today; clearing it forgets the date.
                if (selected == 0) {
                    putLong(Prefs.PASS_VALID_FROM, 0)
                } else if (prefs.getLong(Prefs.PASS_VALID_FROM, 0) == 0L) {
                    putLong(Prefs.PASS_VALID_FROM, LocalDate.now(BRATISLAVA).atStartOfDay(BRATISLAVA).toEpochSecond())
                }
            }
            update()
            true
        }

        // Read when the row is shown, so it is current after coming back from PassZonesFragment.
        zones.summaryProvider = Preference.SummaryProvider<Preference> { row ->
            val pass = prefs.seasonPass()
            when {
                pass == null -> null
                pass.networkWide -> row.context.getString(R.string.pass_zones_all)
                pass.zones.isEmpty() -> row.context.getString(R.string.pass_none)
                else -> pass.zones.sorted().joinToString(", ")
            }
        }

        fun listen(picker: MaterialDatePicker<*>) {
            picker.addOnPositiveButtonClickListener(MaterialPickerOnPositiveButtonClickListener<Any?> { selection ->
                val millis = selection as? Long ?: return@MaterialPickerOnPositiveButtonClickListener
                // The picker's days are UTC midnights; the pass starts at that day's Bratislava midnight.
                val day = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
                prefs.edit { putLong(Prefs.PASS_VALID_FROM, day.atStartOfDay(BRATISLAVA).toEpochSecond()) }
                update()
            })
        }
        (childFragmentManager.findFragmentByTag(PASS_DATE_PICKER) as? MaterialDatePicker<*>)?.let(::listen)
        validFrom.setOnPreferenceClickListener {
            val pass = prefs.seasonPass() ?: return@setOnPreferenceClickListener false
            val firstDay = pass.start.atZone(BRATISLAVA).toLocalDate()
            val picker = MaterialDatePicker.Builder.datePicker()
                .setTitleText(R.string.pass_valid_from)
                .setSelection(firstDay.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
                .build()
            listen(picker)
            picker.show(childFragmentManager, PASS_DATE_PICKER)
            true
        }

        update()
        ticketCatalogueProvider.load()
    }

    // The seek bars show their value in their titles.
    private fun bindTripPlanner() {
        showValueInTitle(Prefs.TRIP_MAX_WALK_DURATION, R.string.trip_planner_max_walk)
        showValueInTitle(Prefs.TRIP_MAX_TRANSFERS, R.string.trip_planner_max_transfers)
        showValueInTitle(Prefs.TRIP_MIN_CHANGE_DURATION, R.string.trip_planner_min_change)
        bindNewTripOrigin()
        requireNotNull(findPreference<SwitchPreferenceCompat>(Prefs.OFFLINE_TRIP_PLANNER)).setOnPreferenceChangeListener { _, enabled ->
            if (enabled == true && timetableDatabase.enableForTripPlanner()) {
                findPreference<SwitchPreferenceCompat>(Prefs.OFFLINE_TIMETABLES)?.isChecked = true
            }
            true
        }
    }

    /** Current location or one of the favorite stops, by name; a stop no longer a favorite reads as Current location. */
    private fun bindNewTripOrigin() {
        val origin = requireNotNull(findPreference<ListPreference>(Prefs.TRIP_NEW_TRIP_ORIGIN))
        val location = getString(R.string.trip_planner_current_location)
        origin.summaryProvider = Preference.SummaryProvider<ListPreference> { it.entry ?: location }
        val favorites = favoriteStopIds(requireContext())
        lifecycleScope.launch {
            val stops = cachedStops.await()
            val favoriteStops = favorites.mapNotNull { id -> stops.firstOrNull { it.id == id } }
            origin.entries = (listOf(location) + favoriteStops.map { it.name }).toTypedArray()
            origin.entryValues = (listOf(Prefs.TRIP_NEW_TRIP_ORIGIN_LOCATION) + favoriteStops.map { it.id }).map(Int::toString).toTypedArray()
            // Setting the provider again redraws the summary with the stop's name.
            origin.summaryProvider = origin.summaryProvider
        }
    }

    private fun showValueInTitle(key: String, @StringRes format: Int) {
        val preference = requireNotNull(findPreference<SeekBarPreference>(key))
        preference.title = getString(format, preference.value)
        preference.setOnPreferenceChangeListener { _, newValue ->
            preference.title = getString(format, newValue as? Int ?: preference.value)
            true
        }
    }

    private fun bindDeveloper() {
        val apiUrl = requireNotNull(findPreference<EditTextPreference>(Prefs.MAGIC_API_URL_OVERRIDE))
        val reset = requireNotNull(findPreference<Preference>("magic_api_url_reset"))
        apiUrl.summaryProvider = Preference.SummaryProvider<EditTextPreference> {
            it.text.takeUnless { url -> url.isNullOrEmpty() } ?: getString(R.string.settings_api_url_default)
        }
        apiUrl.setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI }
        apiUrl.setOnPreferenceChangeListener { _, newValue ->
            val url = newValue.toString()
            val parsed = url.toHttpUrlOrNull()
            // Release builds block cleartext, so only debug builds accept http:// (local servers).
            val valid = url.isEmpty() || (parsed != null && (parsed.isHttps || BuildConfig.DEBUG))
            if (valid) {
                reset.isVisible = url.isNotEmpty()
            } else {
                Toast.makeText(requireContext(), R.string.settings_api_url_invalid, Toast.LENGTH_SHORT).show()
            }
            valid
        }
        reset.isVisible = !apiUrl.text.isNullOrEmpty()
        reset.setOnPreferenceClickListener {
            apiUrl.text = ""
            it.isVisible = false
            true
        }
    }
}
