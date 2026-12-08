package eu.magicsk.transi.util

import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.isVisible
import androidx.customview.widget.ExploreByTouchHelper
import org.maplibre.android.gestures.MoveGestureDetector
import org.maplibre.android.gestures.RotateGestureDetector
import org.maplibre.android.gestures.ShoveGestureDetector
import org.maplibre.android.gestures.StandardScaleGestureDetector
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap

/**
 * Runs [action] when the user starts moving the map. MapLibre reports a gesture's camera move only from rest, so a pinch
 * during an animated follow would go unnoticed without the gestures' own listeners.
 */
fun MapLibreMap.onUserMove(action: () -> Unit) {
    addOnCameraMoveStartedListener { reason -> if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) action() }
    addOnMoveListener(object : MapLibreMap.OnMoveListener {
        override fun onMoveBegin(detector: MoveGestureDetector) = action()
        override fun onMove(detector: MoveGestureDetector) = Unit
        override fun onMoveEnd(detector: MoveGestureDetector) = Unit
    })
    addOnScaleListener(object : MapLibreMap.OnScaleListener {
        override fun onScaleBegin(detector: StandardScaleGestureDetector) = action()
        override fun onScale(detector: StandardScaleGestureDetector) = Unit
        override fun onScaleEnd(detector: StandardScaleGestureDetector) = Unit
    })
    addOnRotateListener(object : MapLibreMap.OnRotateListener {
        override fun onRotateBegin(detector: RotateGestureDetector) = action()
        override fun onRotate(detector: RotateGestureDetector) = Unit
        override fun onRotateEnd(detector: RotateGestureDetector) = Unit
    })
    addOnShoveListener(object : MapLibreMap.OnShoveListener {
        override fun onShoveBegin(detector: ShoveGestureDetector) = action()
        override fun onShove(detector: ShoveGestureDetector) = Unit
        override fun onShoveEnd(detector: ShoveGestureDetector) = Unit
    })
}

/**
 * The name of a point on the map in a bubble above it, as the Google map's info window: [view] sits at the parent's top
 * start, over the map, and moves with the camera.
 */
class MapCallout(private val map: MapLibreMap, private val view: TextView) {
    /** What the bubble shows, so a screen can tell whether it is still its own. */
    var point: LatLng? = null
        private set
    private var lift = 0f

    init {
        map.addOnCameraMoveListener(::place)
        map.addOnCameraIdleListener(::place)
        view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> place() }
    }

    /** Shows [text] with the bubble's tip [lift] px above [point], the top of its marker. */
    fun show(point: LatLng, text: CharSequence, lift: Float) {
        this.point = point
        this.lift = lift
        view.text = text
        view.isVisible = true
        place()
    }

    fun hide() {
        point = null
        view.isVisible = false
    }

    private fun place() {
        val point = point ?: return
        val screen = map.projection.toScreenLocation(point)
        view.translationX = screen.x - view.width / 2f
        view.translationY = screen.y - lift - view.height
    }
}

/**
 * TalkBack's view of the markers a MapLibre map draws itself, as the Google map offered its markers: a transparent view
 * right over the map that lets every touch through. [targets] lists what is on screen when TalkBack asks.
 */
class MapTalkBackView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    /** A marker on screen; [key] names what it stands for (a stop, a cluster), so its TalkBack item stays the same. */
    class Target(val key: String, val label: CharSequence, val bounds: Rect, val onClick: () -> Unit)

    var targets: () -> List<Target> = { emptyList() }
    private val ids = StableIds()
    private var shown = emptyMap<Int, Target>()

    private val helper = object : ExploreByTouchHelper(this) {
        override fun getVirtualViewAt(x: Float, y: Float): Int =
            shown.entries.lastOrNull { it.value.bounds.contains(x.toInt(), y.toInt()) }?.key ?: INVALID_ID

        override fun getVisibleVirtualViews(virtualViewIds: MutableList<Int>) {
            update()
            virtualViewIds.addAll(shown.keys)
        }

        @Suppress("DEPRECATION") // ExploreByTouchHelper still requires the parent bounds.
        override fun onPopulateNodeForVirtualView(virtualViewId: Int, node: AccessibilityNodeInfoCompat) {
            val target = shown[virtualViewId]
            node.contentDescription = target?.label ?: ""
            node.setBoundsInParent(target?.bounds ?: Rect())
            if (target != null) node.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK)
        }

        override fun onPerformActionForVirtualView(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
            if (action != AccessibilityNodeInfoCompat.ACTION_CLICK) return false
            val target = shown[virtualViewId] ?: return false
            target.onClick()
            return true
        }
    }

    init {
        ViewCompat.setAccessibilityDelegate(this, helper)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    /** After the camera or the markers changed; TalkBack asks for the markers itself when it starts. */
    fun refresh() {
        if (context.getSystemService(AccessibilityManager::class.java)?.isEnabled != true) return
        update()
        helper.invalidateRoot()
    }

    /**
     * Each marker keeps its item while on screen, so a camera move never hands TalkBack's focus to another stop; one
     * that left drops the focus, as its item is gone for good.
     */
    private fun update() {
        val targets = targets().distinctBy { it.key }
        val retired = ids.update(targets.map { it.key })
        shown = targets.associateBy { ids[it.key]!! }
        val focused = helper.accessibilityFocusedVirtualViewId
        if (focused in retired) {
            // Outside the node queries this runs in.
            post { helper.getAccessibilityNodeProvider(this)?.performAction(focused, AccessibilityNodeInfoCompat.ACTION_CLEAR_ACCESSIBILITY_FOCUS, null) }
        }
    }

    override fun dispatchHoverEvent(event: MotionEvent): Boolean = helper.dispatchHoverEvent(event) || super.dispatchHoverEvent(event)
}

/**
 * Virtual view ids that stay with their keys: a key keeps its id while it is listed, and an id whose key left is never
 * given out again, so nothing can inherit an item TalkBack still points at.
 */
class StableIds {
    private var ids = emptyMap<String, Int>()
    private var next = 0

    /** Gives [keys] their ids, the earlier ones where they had one; returns the ids of the keys no longer listed. */
    fun update(keys: Collection<String>): Set<Int> {
        val updated = keys.associateWith { ids[it] ?: next++ }
        val retired = ids.values.toSet() - updated.values.toSet()
        ids = updated
        return retired
    }

    operator fun get(key: String): Int? = ids[key]
}
