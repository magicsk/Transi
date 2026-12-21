package eu.magicsk.transi.adapters

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.Animatable
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.google.android.material.shape.ShapeAppearanceModel
import eu.magicsk.transi.R
import eu.magicsk.transi.data.models.MHDTableData
import eu.magicsk.transi.data.models.MHDTableVehicle
import eu.magicsk.transi.data.models.clockText
import eu.magicsk.transi.data.models.delayColor
import eu.magicsk.transi.data.models.delayText
import eu.magicsk.transi.data.models.indexOfDeparture
import eu.magicsk.transi.data.models.remainingMinutes
import eu.magicsk.transi.data.models.remainingText
import eu.magicsk.transi.data.remote.responses.PlatformLabel
import eu.magicsk.transi.databinding.TableListItemBinding
import eu.magicsk.transi.util.customizeLineText
import eu.magicsk.transi.util.dpToPx

class MHDTableAdapter(
    private val onLongClick: (MHDTableData) -> Unit,
) : ListAdapter<MHDTableData, MHDTableAdapter.MHDTableViewHolder>(DIFF) {
    class MHDTableViewHolder(val binding: TableListItemBinding) : RecyclerView.ViewHolder(binding.root) {
        @DrawableRes
        var nowIndicator = 0
    }

    var platformLabels: List<PlatformLabel>? = null
        set(value) {
            field = value
            refresh()
        }
    var vehicles: Map<String, MHDTableVehicle> = emptyMap()
        set(value) {
            field = value
            refresh()
        }
    private val expanded = mutableSetOf<String>()
    private var board: RecyclerView? = null

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        board = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        if (board === recyclerView) board = null
    }

    override fun submitList(list: List<MHDTableData>?) = submitList(list, null)

    // RecyclerView keeps the row that was first where it was, so a departure that moves above it (a delay re-sorts the
    // board) or arrives above it would be laid out off screen, hiding the soonest departures. A board showing its first
    // row keeps showing it; one scrolled further down stays where it was.
    override fun submitList(list: List<MHDTableData>?, commitCallback: Runnable?) {
        val atTop = board?.canScrollVertically(-1) == false
        super.submitList(list) {
            if (atTop) board?.scrollToPosition(0)
            commitCallback?.run()
        }
    }

    /** Rebinds every row in place: remaining times, corners, platforms and vehicles. */
    fun refresh() = notifyItemRangeChanged(0, itemCount, REFRESH)

    /** Expands the listed departure [id] of [stopId]; its position, or -1 when it is not listed. */
    fun expand(stopId: Int, id: String): Int {
        val position = currentList.indexOfDeparture(stopId, id)
        if (position >= 0 && expanded.add(id)) notifyItemChanged(position)
        return position
    }

    override fun onCurrentListChanged(previousList: MutableList<MHDTableData>, currentList: MutableList<MHDTableData>) {
        expanded.retainAll(currentList.map { it.id }.toSet())
        // The first and last rows round their outer corners.
        refresh()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MHDTableViewHolder {
        val holder = MHDTableViewHolder(TableListItemBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        val card = holder.binding.MHDTableListLayout
        card.setOnClickListener {
            val position = holder.bindingAdapterPosition
            if (position == RecyclerView.NO_POSITION) return@setOnClickListener
            val item = getItem(position)
            if (!expanded.remove(item.id)) expanded.add(item.id)
            bind(holder, item, position, animate = true)
        }
        card.setOnLongClickListener {
            val position = holder.bindingAdapterPosition
            if (position != RecyclerView.NO_POSITION) onLongClick(getItem(position))
            position != RecyclerView.NO_POSITION
        }
        ViewCompat.replaceAccessibilityAction(
            card, AccessibilityActionCompat.ACTION_LONG_CLICK, parent.context.getString(R.string.table_departure_actions), null
        )
        return holder
    }

    override fun onBindViewHolder(holder: MHDTableViewHolder, position: Int) {
        bind(holder, getItem(position), position, animate = false)
    }

    private fun bind(holder: MHDTableViewHolder, item: MHDTableData, position: Int, animate: Boolean) {
        holder.binding.apply {
            val context = root.context
            val online = item.type == "online"
            val isExpanded = item.id in expanded
            val vehicle = vehicles[item.busID]?.takeIf { online }

            val large = 25f.dpToPx(context).toFloat()
            val small = 3f.dpToPx(context).toFloat()
            val top = if (position == 0) large else small
            val bottom = if (position == itemCount - 1) large else small
            MHDTableListLayout.shapeAppearanceModel = ShapeAppearanceModel.builder()
                .setTopLeftCornerSize(top).setTopRightCornerSize(top)
                .setBottomLeftCornerSize(bottom).setBottomRightCornerSize(bottom)
                .build()

            customizeLineText(MHDTableListLineNum, item.line, context, root.resources)
            // Setting the same text again would restart the marquee on every refresh.
            if (MHDTableListHeadsign.text.toString() != item.headsign) MHDTableListHeadsign.text = item.headsign
            MHDTableListHeadsign.isSelected = true
            MHDTableListLastStopSmall.text = item.lastStopName
            MHDTableListLastStopSmall.isVisible = item.lastStopName != "none" && !isExpanded
            MHDTableListStuck.isVisible = item.stuck
            bindRemainingTime(holder, item, context)
            MHDTableListPlatform.text =
                platformLabels?.firstOrNull { it.id.toIntOrNull() == item.platform }?.label.orEmpty()

            MHDTableListDeparture.text = context.getString(R.string.departureTime, clockText(context, item.departureTime))
            MHDTableListLastStop.isVisible = online && item.lastStopName != "none"
            MHDTableListLastStop.text = item.lastStopName
            MHDTableListVehicleText.text = vehicle?.let {
                context.getString(R.string.vehicleText, it.type, item.busID.drop(2))
            }.orEmpty()
            MHDTableListAC.isVisible = vehicle?.ac == 1
            MHDTableListDelayIcon.imageTintList =
                ColorStateList.valueOf(ContextCompat.getColor(context, delayColor(item.delay, item.type)))
            val (delayRes, delayMinutes) = delayText(item.delay, item.type)
            MHDTableListDelayText.text = context.getString(delayRes, delayMinutes)

            // iOS VehicleImage: img 0 means the feed has no picture, and imhd.sk would send a generic bus outline.
            if (vehicle != null && isExpanded && vehicle.img > 0) {
                val folder = if (vehicle.imgt == 0) "vm" else "vs"
                // imhd.sk ignores the slug after the id; naming the series, as iOS does, keeps one cached copy per series
                // rather than one per vehicle.
                val name = "$folder-${vehicle.img.toString().padStart(4, '0')}"
                Glide.with(MHDTableListVehicleImg)
                    .load("https://imhd.sk/ba/media/$folder/${vehicle.img.toString().padStart(8, '0')}/$name")
                    .into(MHDTableListVehicleImg)
                MHDTableListVehicleImg.isVisible = true
            } else {
                Glide.with(MHDTableListVehicleImg).clear(MHDTableListVehicleImg)
                MHDTableListVehicleImg.isVisible = false
            }
            MHDTableListDetailLayout.setExpanded(isExpanded, animate)
            ViewCompat.replaceAccessibilityAction(
                MHDTableListLayout, AccessibilityActionCompat.ACTION_CLICK,
                context.getString(if (isExpanded) R.string.table_hide_details else R.string.table_show_details), null
            )
        }
    }

    // "now" is a pulsing pair of dots, outlined when the time is only scheduled; reduced motion keeps them still.
    private fun bindRemainingTime(holder: MHDTableViewHolder, item: MHDTableData, context: Context) {
        val time = holder.binding.MHDTableListTime
        val now = System.currentTimeMillis()
        val minutes = remainingMinutes(item.departureTime, now)
        val online = item.type == "online"
        val text = remainingText(context, item.departureTime, item.type, now)
        if (minutes == null) {
            val indicator = if (online) R.drawable.ic_filled_now else R.drawable.ic_outline_now
            if (holder.nowIndicator != indicator) {
                holder.nowIndicator = indicator
                val drawable = ResourcesCompat.getDrawable(context.resources, indicator, context.theme)
                (time.compoundDrawablesRelative[0] as? Animatable)?.stop()
                time.text = ""
                // A compound drawable keeps its intrinsic size; as a background it stretched to the text line height.
                time.setCompoundDrawablesRelativeWithIntrinsicBounds(drawable, null, null, null)
                if (ValueAnimator.areAnimatorsEnabled()) (drawable as? Animatable)?.start()
            }
            time.contentDescription = text
        } else {
            if (holder.nowIndicator != 0) {
                // Setting them relayouts the row, even when there are none.
                (time.compoundDrawablesRelative[0] as? Animatable)?.stop()
                time.setCompoundDrawablesRelative(null, null, null, null)
                holder.nowIndicator = 0
            }
            time.text = text
            time.contentDescription = null
        }
    }

    companion object {
        private val REFRESH = Any()

        private val DIFF = object : DiffUtil.ItemCallback<MHDTableData>() {
            override fun areItemsTheSame(oldItem: MHDTableData, newItem: MHDTableData) = oldItem.id == newItem.id
            override fun areContentsTheSame(oldItem: MHDTableData, newItem: MHDTableData) = oldItem == newItem
        }
    }
}
