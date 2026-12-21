package eu.magicsk.transi.util

import android.app.Activity
import android.view.View
import androidx.annotation.StringRes
import com.google.android.material.snackbar.Snackbar
import eu.magicsk.transi.R

/**
 * A short message in a snackbar, Material 3's replacement for a toast. [anchor] is the control at the bottom of the
 * screen it would cover, so it shows above it; without one it sits above the main screen's bottom bar, if there is one.
 */
fun View.showMessage(@StringRes text: Int, anchor: View? = null, long: Boolean = false) {
    val duration = if (long) Snackbar.LENGTH_LONG else Snackbar.LENGTH_SHORT
    Snackbar.make(this, text, duration)
        .setAnchorView(anchor ?: rootView.findViewById<View>(R.id.navView)?.takeIf { it.isShown })
        .show()
}

fun Activity.showMessage(@StringRes text: Int, long: Boolean = false) =
    findViewById<View>(android.R.id.content).showMessage(text, long = long)
