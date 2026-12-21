package eu.magicsk.transi.util

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.StringRes
import androidx.coordinatorlayout.widget.CoordinatorLayout
import com.google.android.material.snackbar.Snackbar
import eu.magicsk.transi.R

/**
 * A short message in a snackbar styled as a toast-like pill (`Widget.Transi.Snackbar`). [anchor] is the control at the
 * bottom of the screen it would cover, so it shows above it; without one it sits above the main screen's bottom bar, if
 * there is one.
 */
fun View.showMessage(@StringRes text: Int, anchor: View? = null, long: Boolean = false) {
    val duration = if (long) Snackbar.LENGTH_LONG else Snackbar.LENGTH_SHORT
    val snackbar = Snackbar.make(this, text, duration)
        .setAnchorView(anchor ?: rootView.findViewById<View>(R.id.navView)?.takeIf { it.isShown })
    // Only as wide as its text, centered; the parent is a CoordinatorLayout or the activity's content FrameLayout.
    val center = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
    when (val params = snackbar.view.layoutParams) {
        is CoordinatorLayout.LayoutParams -> params.gravity = center
        is FrameLayout.LayoutParams -> params.gravity = center
    }
    snackbar.view.layoutParams.width = ViewGroup.LayoutParams.WRAP_CONTENT
    snackbar.show()
}

fun Activity.showMessage(@StringRes text: Int, anchor: View? = null, long: Boolean = false) =
    findViewById<View>(android.R.id.content).showMessage(text, anchor, long)
