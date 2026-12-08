package eu.magicsk.transi.adapters

import android.app.NotificationManager
import android.content.Context
import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.text.htmlEncode
import androidx.core.text.parseAsHtml
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import eu.magicsk.transi.R
import eu.magicsk.transi.TripDetailActivity
import eu.magicsk.transi.data.models.BRATISLAVA
import eu.magicsk.transi.data.models.Journey
import eu.magicsk.transi.data.models.Part
import eu.magicsk.transi.data.models.delayColor
import eu.magicsk.transi.data.models.delayMinutes
import eu.magicsk.transi.data.models.delayText
import eu.magicsk.transi.data.models.minutesBetween
import eu.magicsk.transi.databinding.TripPlannerListBinding
import eu.magicsk.transi.databinding.TripPlannerListStepTransitBinding
import eu.magicsk.transi.databinding.TripPlannerListStepWalkingBinding
import eu.magicsk.transi.databinding.TripPlannerLoadingMoreBinding
import eu.magicsk.transi.databinding.TripPlannerPageBinding
import eu.magicsk.transi.util.clock
import eu.magicsk.transi.util.customizeLineText
import eu.magicsk.transi.util.getLineColor
import eu.magicsk.transi.util.isDarkTheme
import eu.magicsk.transi.util.sendNotification
import eu.magicsk.transi.view_models.TripPlannerError
import eu.magicsk.transi.view_models.TripPlannerState
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** One page of results: a recent search's cached journeys, the current search with its loading state, or a new trip. */
data class TripPlannerPage(
    val searchId: String,
    val journeys: List<Journey>?,
    val isCurrent: Boolean,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val error: TripPlannerError? = null,
    val generation: Int = 0,
) {
    val isNewTrip get() = searchId == NEW_TRIP_PAGE
}

private const val NEW_TRIP_PAGE = "new"

/**
 * The pages for [state]: the recent searches oldest to newest, the current search while it is not a recent yet, then the
 * New trip page, which is current until a search has both ends. A search gets its page as soon as it has both stops, so
 * the pager is on it before the recents move up under it.
 */
fun tripPlannerPages(state: TripPlannerState): List<TripPlannerPage> {
    val newTrip = TripPlannerPage(NEW_TRIP_PAGE, null, isCurrent = state.criteria == null)
    val recentPages = state.recents.asReversed().map {
        if (newTrip.isCurrent || it.id != state.searchId) TripPlannerPage(it.id, it.trip, isCurrent = false)
        else TripPlannerPage(it.id, state.journeys, isCurrent = true, state.loading, state.loadingMore, state.error, state.generation)
    }
    if (newTrip.isCurrent || recentPages.any { it.isCurrent }) return recentPages + newTrip
    val current = TripPlannerPage(
        state.searchId, state.journeys, isCurrent = true, state.loading, state.loadingMore, state.error, state.generation,
    )
    return recentPages + current + newTrip
}

/**
 * The results pager, one page per recent search and the New trip page. [onJourneyBound] drives the current page's
 * infinite scroll; [onSearch] searches again where a search found nothing.
 */
class TripPlannerPagerAdapter(
    private val onJourneyBound: (Journey) -> Unit,
    private val onSearch: () -> Unit,
) : RecyclerView.Adapter<TripPlannerPagerAdapter.PageHolder>() {
    var pages: List<TripPlannerPage> = emptyList()
        private set

    /** The current page's live delays of the first vehicles, seconds by journey id, null while unknown. */
    var delays: Map<String, Int?> = emptyMap()
        set(value) {
            field = value
            val current = pages.indexOfFirst { it.isCurrent }
            if (current >= 0) notifyItemChanged(current, REBIND)
        }

    fun submit(newPages: List<TripPlannerPage>) {
        val oldPages = pages
        pages = newPages
        DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = oldPages.size
            override fun getNewListSize() = newPages.size
            override fun areItemsTheSame(oldPosition: Int, newPosition: Int) =
                oldPages[oldPosition].searchId == newPages[newPosition].searchId

            override fun areContentsTheSame(oldPosition: Int, newPosition: Int) =
                oldPages[oldPosition] == newPages[newPosition]

            // Keeps the page's holder, so more journeys append in place instead of cross-fading to another holder.
            override fun getChangePayload(oldPosition: Int, newPosition: Int) = REBIND
        }).dispatchUpdatesTo(this)
    }

    class PageHolder(val binding: TripPlannerPageBinding) : RecyclerView.ViewHolder(binding.root) {
        val journeys = TripPlannerAdapter()
        var shownResults: String? = null

        init {
            binding.TripPlannerList.layoutManager = LinearLayoutManager(binding.root.context)
            binding.TripPlannerList.adapter = journeys
        }
    }

    override fun getItemCount() = pages.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        PageHolder(TripPlannerPageBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: PageHolder, position: Int) {
        val page = pages[position]
        val binding = holder.binding
        holder.journeys.onJourneyBound = if (page.isCurrent) onJourneyBound else null
        val rows: List<TripPlannerRow> = page.journeys.orEmpty().map { journey ->
            val followed = page.isCurrent && journey.id in delays
            TripPlannerRow.JourneyRow(journey, followed, if (followed) delays[journey.id] else null)
        } +
            if (page.loadingMore) listOf(TripPlannerRow.LoadingMore) else emptyList()
        // New results start at the top; a recent's cached ones that became current page on as if just shown.
        val results = "${page.searchId}:${page.generation}"
        val newResults = holder.shownResults != results
        holder.shownResults = results
        holder.journeys.submitList(rows) {
            if (!newResults) return@submitList
            binding.TripPlannerList.scrollToPosition(0)
            if (page.isCurrent) holder.journeys.notifyItemRangeChanged(0, holder.journeys.itemCount, REBIND)
        }

        binding.TripPlannerStatus.isVisible = page.journeys.isNullOrEmpty() && !page.loading
        val (icon, title) = when {
            page.isNewTrip -> R.drawable.ic_trip_planner to R.string.trip_planner_new_trip
            page.error == TripPlannerError.NO_ROUTES -> R.drawable.ic_warning to R.string.trip_planner_no_routes
            page.error == TripPlannerError.NO_CONNECTION -> R.drawable.ic_warning to R.string.no_connection
            page.error == TripPlannerError.NO_LOCATION -> R.drawable.ic_location_disabled to R.string.no_location
            else -> R.drawable.ic_trip_planner to R.string.trip_planner_empty
        }
        binding.TripPlannerStatusIcon.setImageResource(icon)
        binding.TripPlannerStatusTitle.setText(title)
        val message = when {
            page.isNewTrip -> R.string.trip_planner_new_trip_message
            page.error == TripPlannerError.NO_ROUTES -> R.string.trip_planner_no_routes_message
            else -> null
        }
        binding.TripPlannerStatusMessage.isVisible = message != null
        message?.let(binding.TripPlannerStatusMessage::setText)
        // Another try, at another time or once back online; without a fix there is nothing to search from.
        binding.TripPlannerStatusSearch.isVisible = !page.isNewTrip && page.error != TripPlannerError.NO_LOCATION
        binding.TripPlannerStatusSearch.setOnClickListener { onSearch() }
        binding.TripPlannerLoading.isVisible = page.loading
    }

    private companion object {
        /** Rebinds the rows in place, without the change animation. */
        val REBIND = Any()
    }
}

sealed interface TripPlannerRow {
    /** [followsDelay]: the first ride shows its vehicle's live delay, [delay] seconds once known. */
    data class JourneyRow(val journey: Journey, val followsDelay: Boolean = false, val delay: Int? = null) : TripPlannerRow
    data object LoadingMore : TripPlannerRow
}

/** A page's journeys, then a spinner while more load. */
class TripPlannerAdapter : ListAdapter<TripPlannerRow, RecyclerView.ViewHolder>(RowDiff) {
    var onJourneyBound: ((Journey) -> Unit)? = null

    class JourneyHolder(val binding: TripPlannerListBinding) : RecyclerView.ViewHolder(binding.root)
    class LoadingHolder(binding: TripPlannerLoadingMoreBinding) : RecyclerView.ViewHolder(binding.root)

    override fun getItemViewType(position: Int) = if (getItem(position) is TripPlannerRow.LoadingMore) LOADING else JOURNEY

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == LOADING) {
            LoadingHolder(TripPlannerLoadingMoreBinding.inflate(inflater, parent, false))
        } else {
            JourneyHolder(TripPlannerListBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val row = getItem(position) as? TripPlannerRow.JourneyRow ?: return
        if (holder is JourneyHolder) bind(holder.binding, row)
        onJourneyBound?.invoke(row.journey)
    }

    private fun bind(binding: TripPlannerListBinding, row: TripPlannerRow.JourneyRow) {
        val journey = row.journey
        val firstRide = journey.parts.indexOfFirst { !it.isWalk }
        val context = binding.root.context
        binding.TripPlannerJourneyHeader.text = journeyHeader(context, journey)
        val parts = binding.TripPlannerJourneyParts
        val inflater = LayoutInflater.from(context)
        // The steps already in the card are filled in again: inflating new ones on every bind made swiping between
        // searches and each live delay stutter.
        journey.parts.forEachIndexed { index, part ->
            val shown = parts.getChildAt(index)?.tag
            if (part.isWalk) {
                val step = shown as? TripPlannerListStepWalkingBinding
                    ?: TripPlannerListStepWalkingBinding.inflate(inflater, parts, false).also { parts.placeStep(index, it.root, it) }
                bindWalk(step, part, last = index == journey.parts.lastIndex)
            } else {
                val step = shown as? TripPlannerListStepTransitBinding
                    ?: TripPlannerListStepTransitBinding.inflate(inflater, parts, false).also { parts.placeStep(index, it.root, it) }
                bindTransit(step, part, showsDelay = index == firstRide && row.followsDelay, row.delay)
            }
        }
        if (parts.childCount > journey.parts.size) parts.removeViews(journey.parts.size, parts.childCount - journey.parts.size)

        val card = binding.TripPlannerCard
        card.setOnClickListener { context.startActivity(TripDetailActivity.intent(context, journey)) }
        ViewCompat.replaceAccessibilityAction(
            card, AccessibilityActionCompat.ACTION_CLICK, context.getString(R.string.trip_detail_open), null
        )
        card.setOnLongClickListener {
            notifyJourney(context, journey)
            true
        }
        ViewCompat.replaceAccessibilityAction(
            card, AccessibilityActionCompat.ACTION_LONG_CLICK, context.getString(R.string.trip_planner_notify), null
        )
    }

    /** Puts [view] at [index], in place of a step of the other kind, with [step] as its tag for the next bind. */
    private fun ViewGroup.placeStep(index: Int, view: View, step: Any) {
        view.tag = step
        if (index < childCount) removeViewAt(index)
        addView(view, index)
    }

    private fun bindWalk(row: TripPlannerListStepWalkingBinding, part: Part, last: Boolean) {
        row.TripPlannerListStepWalkingText.text = walkText(row.root.context, part)
        val sameStop = part.startStopName == part.endStopName
        row.TripPlannerListStepWalkingPlatform.showPlatform(part.endStopCode.takeUnless { sameStop || last })
    }

    private fun bindTransit(row: TripPlannerListStepTransitBinding, part: Part, showsDelay: Boolean, delay: Int?) {
        val context = row.root.context
        row.TripPlannerListStepDelay.visibility = when {
            !showsDelay -> View.GONE
            delay == null -> View.INVISIBLE
            else -> View.VISIBLE
        }
        if (delay != null) {
            // Worded and colored as on the board.
            val minutes = delayMinutes(delay)
            val (text, value) = delayText(minutes, "online")
            row.TripPlannerListStepDelay.text = context.getString(text, value)
            row.TripPlannerListStepDelay.setTextColor(ContextCompat.getColor(context, delayColor(minutes, "online")))
        } else {
            // Its widest wording, so the headsign doesn't move once the delay is known.
            row.TripPlannerListStepDelay.text = context.getString(R.string.delay, "10")
        }
        val error = context.getString(R.string.error)
        val line = part.routeShortName ?: error
        customizeLineText(row.TripPlannerListStepLineNum, line, context, context.resources)
        row.TripPlannerListStepLineArrow.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(context, getLineColor(line, isDarkTheme(context.resources))))
        row.TripPlannerListStepHeadsign.text = part.tripHeadsign ?: error
        row.TripPlannerListStepHeadsign.isSelected = true
        row.TripPlannerListStepDepartureTime.text = clock(part.startDeparture)
        row.TripPlannerListStepDepartureStop.text = part.startStopName ?: error
        row.TripPlannerListStepDepartureStop.isSelected = true
        row.TripPlannerListStepDeparturePlatform.showPlatform(part.startStopCode)
        row.TripPlannerListStepArrivalTime.text = clock(part.endArrival)
        row.TripPlannerListStepArrivalStop.text = part.endStopName ?: error
        row.TripPlannerListStepArrivalStop.isSelected = true
        row.TripPlannerListStepArrivalPlatform.showPlatform(part.endStopCode)
    }

    private fun TextView.showPlatform(code: String?) {
        text = code
        isVisible = code != null
    }

    private companion object {
        const val JOURNEY = 0
        const val LOADING = 1
    }
}

private object RowDiff : DiffUtil.ItemCallback<TripPlannerRow>() {
    override fun areItemsTheSame(oldItem: TripPlannerRow, newItem: TripPlannerRow) =
        if (oldItem is TripPlannerRow.JourneyRow && newItem is TripPlannerRow.JourneyRow) {
            oldItem.journey.id == newItem.journey.id
        } else {
            oldItem == newItem
        }

    override fun areContentsTheSame(oldItem: TripPlannerRow, newItem: TripPlannerRow) = oldItem == newItem
}

private val dayFormat = DateTimeFormatter.ofPattern("EEE d MMM")

/** The Bratislava day of [date]: null today, "Tomorrow", "Yesterday", else like "Wed 7 Oct". */
fun dayUnlessToday(context: Context, date: Instant): String? {
    val today = LocalDate.now(BRATISLAVA)
    return when (val day = date.atZone(BRATISLAVA).toLocalDate()) {
        today -> null
        today.plusDays(1) -> context.getString(R.string.trip_planner_tomorrow)
        today.minusDays(1) -> context.getString(R.string.trip_planner_yesterday)
        else -> day.format(dayFormat)
    }
}

/** "17:15", or "Tomorrow 17:15" when it isn't today. */
fun dayAndTime(context: Context, date: Instant): String {
    val time = clock(date)
    return dayUnlessToday(context, date)?.let { context.getString(R.string.trip_planner_day_time, it, time) } ?: time
}

/** "{day if not today} HH:mm | {minutes} min | N zone(s)", without zones where none is known (trains). */
private fun journeyHeader(context: Context, journey: Journey): String {
    val first = journey.parts.firstOrNull()
    val last = journey.parts.lastOrNull()
    if (first == null || last == null) return context.getString(R.string.error)
    val zones = journey.zones?.size ?: 0
    // "0 zones" would read as free.
    if (zones == 0) {
        return context.getString(
            R.string.trip_planner_journey_header_no_zones,
            dayAndTime(context, first.startDeparture),
            minutesBetween(first.startDeparture, last.endArrival),
        )
    }
    return context.getString(
        R.string.trip_planner_journey_header,
        dayAndTime(context, first.startDeparture),
        minutesBetween(first.startDeparture, last.endArrival),
        context.resources.getQuantityString(R.plurals.trip_planner_zones, zones, zones),
    )
}

/** "{N} min to {platform X | stop name}". */
private fun walkText(context: Context, part: Part): String {
    val minutes = minutesBetween(part.startDeparture, part.endArrival)
    return if (part.startStopName == part.endStopName) {
        context.getString(
            R.string.trip_planner_walk_to_platform,
            minutes,
            part.endStopCode ?: context.getString(R.string.trip_planner_unknown_platform),
        )
    } else {
        context.getString(R.string.trip_planner_walk_to, minutes, part.endStopName ?: context.getString(R.string.error))
    }
}

/** Long press: the journey step by step in a notification, with a share action. */
private fun notifyJourney(context: Context, journey: Journey) {
    val first = journey.parts.firstOrNull() ?: return
    val last = journey.parts.last()
    val error = context.getString(R.string.error)
    val title = context.getString(R.string.trip_notification_title, first.startStopName ?: error, last.endStopName ?: error)
    fun html(text: String?) = (text ?: error).htmlEncode()
    val steps = journey.parts.joinToString("<br>") { part ->
        if (part.isWalk) {
            "🚶\t\t<b>${html(walkText(context, part))}</b>"
        } else {
            "<b>${html(part.routeShortName)}</b> ▶ <b>${html(part.tripHeadsign)}</b>" +
                "<br>\t\t\t${clock(part.startDeparture)} ${html(part.startStopName)}" +
                "<br>\t\t\t${clock(part.endArrival)} ${html(part.endStopName)}"
        }
    }
    val minutes = minutesBetween(first.startDeparture, last.endArrival)
    val duration = if (minutes >= 60) {
        context.getString(R.string.tripDurationH, (minutes / 60).toString(), (minutes % 60).toString())
    } else {
        context.getString(R.string.tripDuration, minutes.toString())
    }
    context.getSystemService(NotificationManager::class.java).sendNotification(
        title,
        context.getString(R.string.trip_notification_body, duration, clock(first.startDeparture), clock(last.endArrival)),
        steps.parseAsHtml(),
        context.getString(R.string.trip_share_body, html(title), steps).parseAsHtml(),
        true,
        context.getString(R.string.trip_planner_notification_channel_id),
        1,
        false,
        context,
        shareAction = true,
    )
}
