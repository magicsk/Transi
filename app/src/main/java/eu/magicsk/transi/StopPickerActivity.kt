package eu.magicsk.transi

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContract
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.commit
import dagger.hilt.android.AndroidEntryPoint
import eu.magicsk.transi.databinding.ActivityStopPickerBinding
import eu.magicsk.transi.repository.FollowedTrips
import javax.inject.Inject

/** Picks a stop for Settings; the result is its id, -1 for Actual location. */
@AndroidEntryPoint
class StopPickerActivity : AppCompatActivity() {
    @Inject
    lateinit var followedTrips: FollowedTrips

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val binding = ActivityStopPickerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        TripQuestion.attach(this, followedTrips)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { root, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            root.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = maxOf(bars.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }
        binding.pickerToolbar.setNavigationOnClickListener { finish() }
        if (savedInstanceState == null) {
            supportFragmentManager.commit {
                replace(
                    R.id.pickerContainer,
                    TypeAheadFragment().apply {
                        arguments = Bundle().apply { putString("origin", TypeAheadFragment.ORIGIN_PICKER) }
                    }
                )
            }
        }
    }

    class PickStop : ActivityResultContract<Unit, Int?>() {
        override fun createIntent(context: Context, input: Unit) = Intent(context, StopPickerActivity::class.java)

        override fun parseResult(resultCode: Int, intent: Intent?): Int? =
            intent?.takeIf { resultCode == Activity.RESULT_OK && it.hasExtra(EXTRA_STOP_ID) }?.getIntExtra(EXTRA_STOP_ID, -1)
    }

    companion object {
        const val EXTRA_STOP_ID = "stopId"
    }
}
