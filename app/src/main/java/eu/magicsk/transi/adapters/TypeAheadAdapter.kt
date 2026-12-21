package eu.magicsk.transi.adapters

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import eu.magicsk.transi.R
import eu.magicsk.transi.data.remote.responses.Stop
import eu.magicsk.transi.databinding.StopsListItemBinding
import eu.magicsk.transi.util.stopTypeIcon

data class StopItem(val stop: Stop, val favorite: Boolean)

class TypeAheadAdapter(
    private val showDirections: Boolean,
    private val onItemClicked: (Stop) -> Unit,
    private val onDirectionClicked: (Stop) -> Unit,
    private val onDirectionLongClicked: () -> Unit,
    private val onFavoriteToggled: (Stop) -> Unit,
) : ListAdapter<StopItem, TypeAheadAdapter.TypeAheadViewHolder>(DIFF) {

    class TypeAheadViewHolder(val binding: StopsListItemBinding) : RecyclerView.ViewHolder(binding.root) {
        var favoriteActionId = View.NO_ID
    }

    fun getStop(position: Int): Stop = getItem(position).stop

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TypeAheadViewHolder {
        val holder = TypeAheadViewHolder(StopsListItemBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        fun stop() = holder.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let { getStop(it) }
        holder.binding.root.setOnClickListener { stop()?.let(onItemClicked) }
        holder.binding.root.setOnLongClickListener { view ->
            val stop = stop()?.takeIf { it.id > 0 } ?: return@setOnLongClickListener false
            PopupMenu(view.context, view).apply {
                menu.add(view.context.getString(favoriteLabel(getItem(holder.bindingAdapterPosition).favorite)))
                    .setOnMenuItemClickListener {
                        onFavoriteToggled(stop)
                        true
                    }
            }.show()
            true
        }
        holder.binding.directionBtn.setOnClickListener { stop()?.let(onDirectionClicked) }
        holder.binding.directionBtn.setOnLongClickListener {
            onDirectionLongClicked()
            true
        }
        return holder
    }

    override fun onBindViewHolder(holder: TypeAheadViewHolder, position: Int) {
        val (stop, favorite) = getItem(position)
        holder.binding.apply {
            val context = root.context
            // A place with its town, as several streets share a name.
            stopName.text = if (stop.type == "place" && stop.city.isNotEmpty()) "${stop.name}, ${stop.city}" else stop.name
            root.contentDescription = if (stop.type == "place") context.getString(R.string.trip_planner_place_spoken, stopName.text) else null
            stopName.isSelected = true
            stopFavorite.isVisible = favorite
            directionBtn.isVisible = showDirections && stop.id > 0
            val (icon, color) = stopTypeIcon(stop.type)
            val tint = ContextCompat.getColor(context, color)
            stopIconDrawable.setImageResource(icon)
            stopIconDrawable.imageTintList = ColorStateList.valueOf(tint)
            stopIconBackground.imageTintList = ColorStateList.valueOf(ColorUtils.setAlphaComponent(tint, 0x33))

            ViewCompat.removeAccessibilityAction(root, holder.favoriteActionId)
            holder.favoriteActionId = if (stop.id > 0) {
                ViewCompat.addAccessibilityAction(root, context.getString(favoriteLabel(favorite))) { _, _ ->
                    onFavoriteToggled(stop)
                    true
                }
            } else {
                View.NO_ID
            }
        }
    }

    companion object {
        fun favoriteLabel(favorite: Boolean) = if (favorite) R.string.table_remove_favorite else R.string.table_favorite

        private val DIFF = object : DiffUtil.ItemCallback<StopItem>() {
            override fun areItemsTheSame(oldItem: StopItem, newItem: StopItem) =
                oldItem.stop.id == newItem.stop.id && oldItem.stop.type == newItem.stop.type

            override fun areContentsTheSame(oldItem: StopItem, newItem: StopItem) = oldItem == newItem
        }
    }
}
