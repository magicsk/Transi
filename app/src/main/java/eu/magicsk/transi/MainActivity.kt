package eu.magicsk.transi

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.navigation.NavController
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavOptions
import androidx.navigation.ui.NavigationUI
import androidx.navigation.ui.setupWithNavController
import dagger.hilt.android.AndroidEntryPoint
import eu.magicsk.transi.databinding.ActivityMainBinding
import eu.magicsk.transi.repository.FollowedTrips
import eu.magicsk.transi.repository.ScheduledTrips
import eu.magicsk.transi.timetable.TimetableDatabase
import eu.magicsk.transi.util.Prefs
import eu.magicsk.transi.util.UpdateAlert
import eu.magicsk.transi.util.hasLocationPermission
import eu.magicsk.transi.util.hasPreciseLocationPermission
import eu.magicsk.transi.util.isNewerVersion
import eu.magicsk.transi.util.WhatsNewSheet
import eu.magicsk.transi.view_models.MainViewModel
import eu.magicsk.transi.view_models.ReleaseInfoViewModel
import javax.inject.Inject
import kotlin.math.max

@AndroidEntryPoint
@SuppressLint("MissingPermission")
class MainActivity : AppCompatActivity() {
    @Inject
    lateinit var timetableDatabase: TimetableDatabase

    @Inject
    lateinit var followedTrips: FollowedTrips

    @Inject
    lateinit var scheduledTrips: ScheduledTrips

    private val releaseInfoViewModel: ReleaseInfoViewModel by viewModels()
    private val mainViewModel: MainViewModel by viewModels()
    private var _binding: ActivityMainBinding? = null
    private val binding get() = _binding!!
    private lateinit var locationManager: LocationManager
    private lateinit var navController: NavController
    // Until the first permission prompt is answered the table neither follows the location nor falls back to the default stop.
    private var locationPermissionPending = false

    // LocationListenerCompat gives the callbacks it leaves out the bodies that the framework needs before API 30.
    private inner class Listener : LocationListenerCompat {
        override fun onLocationChanged(location: Location) {
            mainViewModel.setActualLocation(location)
        }

        // Only whether there is a location: the requests stay registered and resume by themselves. Requesting again here
        // looped, as a request to a disabled provider is answered with this callback at once.
        override fun onProviderDisabled(provider: String) = publishLocationAvailable()
        override fun onProviderEnabled(provider: String) = publishLocationAvailable()
    }

    private fun publishLocationAvailable() {
        if (locationPermissionPending) return
        mainViewModel.setLocationAvailable(hasLocationPermission() && LocationManagerCompat.isLocationEnabled(locationManager))
    }

    private val locationListener = Listener()
    // Its own listener: requesting again with the same one would replace the fused request instead of adding to it.
    private val approximateGpsListener = Listener()

    private val locationProvider
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) LocationManager.FUSED_PROVIDER else LocationManager.GPS_PROVIDER

    // iOS locationManagerDidChangeAuthorization: follow the location when allowed, otherwise show the default stop.
    private fun updateLocation() {
        if (locationPermissionPending) return
        publishLocationAvailable()
        if (!hasLocationPermission() || locationProvider !in locationManager.allProviders) return
        // The freshest fix any provider still has, so the nearest stop shows before the first update.
        locationManager.getProviders(true).mapNotNull { locationManager.getLastKnownLocation(it) }.maxByOrNull { it.elapsedRealtimeNanos }
            ?.let { mainViewModel.setActualLocation(it) }
        // High accuracy, like iOS kCLLocationAccuracyBest: a balanced fused request never turns on GPS, so phones with
        // Wi-Fi and cell location (Google Location Accuracy) off, emulators and mock GPS apps never got a fix.
        val request = LocationRequestCompat.Builder(LOCATION_INTERVAL_MS)
            .setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY)
            .setMinUpdateDistanceMeters(50f)
            .build()
        val executor = ContextCompat.getMainExecutor(this)
        LocationManagerCompat.requestLocationUpdates(locationManager, locationProvider, request, executor, locationListener)
        // With approximate location only, Android turns a fused request into a low power one every 10 minutes that never
        // turns on GPS, so phones with Google Location Accuracy off got no fix. GPS updates come coarsened as well.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasPreciseLocationPermission() &&
            LocationManager.GPS_PROVIDER in locationManager.allProviders
        ) {
            LocationManagerCompat.requestLocationUpdates(
                locationManager, LocationManager.GPS_PROVIDER, request, executor, approximateGpsListener,
            )
        }
    }

    override fun onStart() {
        super.onStart()
        updateLocation()
        timetableDatabase.retryIfFailed()
        // A trip followed when the process ended goes on (iOS restore()); one the system restarted gets the location back.
        if (followedTrips.saved() != null) LiveUpdatesService.restoreTrip(this)
        scheduledTrips.rearm()
    }

    override fun onStop() {
        super.onStop()
        LocationManagerCompat.removeUpdates(locationManager, locationListener)
        LocationManagerCompat.removeUpdates(locationManager, approximateGpsListener)
    }

    private fun createChannel(channelId: String, channelName: String, description: String) {
        val notificationChannel = NotificationChannel(
            channelId,
            channelName,
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            setShowBadge(false)
        }

        notificationChannel.description = description

        val notificationManager = getSystemService(
            NotificationManager::class.java
        )
        notificationManager.createNotificationChannel(notificationChannel)
    }

    // The only activity back stack entries are the stop search overlays opened by MainFragment and TripPlannerFragment.
    private fun closeSearch() {
        supportFragmentManager.popBackStackImmediate("typeAhead", FragmentManager.POP_BACK_STACK_INCLUSIVE)
        supportFragmentManager.popBackStackImmediate("tripTypeAhead", FragmentManager.POP_BACK_STACK_INCLUSIVE)
    }


    override fun onCreate(savedInstanceState: Bundle?) {
        // Exported for transi:// links: nothing here reads extras, and dropping them keeps NavController
        // from following the deep-link destination and arguments extras it would otherwise trust.
        intent.replaceExtras(null as Bundle?)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && reroutesLink(intent.action, intent.flags, isTaskRoot)) {
            // Finishing first, so CLEAR_TOP skips this instance and finds the task's own MainActivity.
            finish()
            startActivity(
                Intent(Intent.ACTION_VIEW, intent.data, this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
            return
        }
        val versionName = BuildConfig.VERSION_NAME
        // A fresh install has no update to describe; checked before MainViewModel can cache a stops version.
        val prefs = Prefs.get(this)
        Prefs.migrateTripSaveDuration(prefs)
        if (!prefs.contains(Prefs.CHANGELOG_VERSION) && !prefs.contains(Prefs.STOPS_VERSION)) {
            prefs.edit { putString(Prefs.CHANGELOG_VERSION, versionName) }
        }
        // The offline question comes first; the update dialog and What's New wait for a later launch instead of stacking on it.
        val offlineOnboardingShown = OfflineOnboardingSheet.showIfNeeded(this, savedInstanceState == null)
        releaseInfoViewModel.releaseInfo.observe(this) { releaseInfo ->
            if (offlineOnboardingShown) return@observe
            val version = releaseInfo?.tag_name?.removePrefix("v")
            val apk = releaseInfo?.assets?.firstOrNull { it.name?.endsWith(".apk", ignoreCase = true) == true }
            val downloadUrl = apk?.browser_download_url
            if (!version.isNullOrEmpty() && isNewerVersion(version, versionName) && downloadUrl != null &&
                !releaseInfoViewModel.updateOffered && supportFragmentManager.findFragmentByTag("updateAlert") == null
            ) {
                releaseInfoViewModel.updateOffered = true
                UpdateAlert.newInstance(version, releaseInfo.body.orEmpty(), downloadUrl, apk.size, apk.digest)
                    .show(supportFragmentManager, "updateAlert")
            } else if (version == versionName) {
                // ponytail: only the latest release is fetched, so builds behind it get its notes in the Update dialog instead
                WhatsNewSheet.showOnce(this, releaseInfo.body)
            }
        }
        _binding = ActivityMainBinding.inflate(layoutInflater)
        val view = binding.root
        setContentView(view)
        TripQuestion.attach(this, followedTrips)
        val navHostFragment =
            supportFragmentManager.findFragmentById(R.id.navHostFragment) as NavHostFragment
        navController = navHostFragment.navController
        ViewCompat.setOnApplyWindowInsetsListener(view) { root, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            // While the keyboard is open the bottom navigation hides and the root padding clears the keyboard,
            // whose inset already includes the navigation bar (a floating keyboard reports none, hence max).
            root.updatePadding(
                left = bars.left,
                right = bars.right,
                bottom = if (imeVisible) max(insets.getInsets(WindowInsetsCompat.Type.ime()).bottom, bars.bottom) else 0
            )
            // The top margin is the status bar strip; statusBarBackground fills it. The map runs under the status bar
            // and pads its own controls (MapFragment).
            statusBarInset = bars.top
            applyHostTopMargin()
            binding.navView.isVisible = !imeVisible
            binding.navView.updatePadding(bottom = bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        val closeSearchOnBack = onBackPressedDispatcher.addCallback(this, supportFragmentManager.backStackEntryCount > 0) {
            closeSearch()
        }
        supportFragmentManager.addOnBackStackChangedListener {
            closeSearchOnBack.isEnabled = supportFragmentManager.backStackEntryCount > 0
        }
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager

        // Applied when the screens swap, in that same frame. Applying it on the destination change moves the outgoing screen
        // by the status bar until the incoming one is ready; waiting for the next insets pass shifts the new one. A predictive
        // back gesture reports the change when it starts and commits it, with the new destination, only when it completes.
        navHostFragment.childFragmentManager.addOnBackStackChangedListener(object : FragmentManager.OnBackStackChangedListener {
            override fun onBackStackChanged() = applyHostTopMargin()
            override fun onBackStackChangeCommitted(fragment: Fragment, pop: Boolean) = applyHostTopMargin()
        })
        binding.navView.setupWithNavController(navController)
        binding.navView.setOnItemSelectedListener { item ->
            if (supportFragmentManager.backStackEntryCount > 0) closeSearch()
            // The map is a surface: the default fade tears it for a frame, so it is entered and left without animation.
            val toMap = item.itemId == R.id.navigationMap
            val fromMap = navController.currentDestination?.id == R.id.navigationMap
            if (toMap || fromMap) {
                val options = NavOptions.Builder()
                    .setLaunchSingleTop(true)
                    .setRestoreState(true)
                    .setPopUpTo(navController.graph.findStartDestination().id, inclusive = false, saveState = true)
                    .build()
                runCatching { navController.navigate(item.itemId, null, options) }
            } else {
                NavigationUI.onNavDestinationSelected(item, navController)
            }
            true
        }


        // Followed departures post to LiveUpdatesService's own channels now.
        getSystemService(NotificationManager::class.java).deleteNotificationChannel("virtual_table_notifier")
        createChannel(
            getString(R.string.trip_planner_notification_channel_id),
            getString(R.string.trip_planner_notification_channel_name),
            getString(R.string.trip_planner_notification_channel_description)
        )

        val locationPermissionRequest = registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) {
            locationPermissionPending = false
            updateLocation()
        }


        // Departure and trip notifications are posted later from long presses; ask for the permission up front.
        val notificationPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            emptyArray()
        }
        if (savedInstanceState == null) {
            locationPermissionPending = !hasLocationPermission()
            locationPermissionRequest.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ) + notificationPermission
            )
            openLink(intent)
        }
    }

    private var statusBarInset = 0

    // The map runs under the status bar and pads its own controls (MapFragment); the other screens sit below it.
    private fun applyHostTopMargin() {
        val mapShown = navController.currentDestination?.id == R.id.navigationMap
        binding.navHostFragment.updateLayoutParams<ViewGroup.MarginLayoutParams> { topMargin = if (mapShown) 0 else statusBarInset }
    }

    override fun onNewIntent(intent: Intent) {
        intent.replaceExtras(null as Bundle?)
        super.onNewIntent(intent)
        setIntent(intent)
        openLink(intent)
    }

    // A task relaunched from Recents gets its original intent again, so its link was already followed.
    private fun openLink(intent: Intent) {
        if (intent.action != Intent.ACTION_VIEW || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        navigate(parseDeepLink(intent.dataString))
    }

    /** The one way to switch tabs from links and from screens (iOS pendingNavigation): the tab plus what it should show. */
    fun navigate(link: DeepLink) {
        val tab = when (link) {
            DeepLink.Trip -> R.id.navigationTripPlanner
            DeepLink.ActiveTrip -> {
                // Just the planner once the trip is no longer followed.
                followedTrips.journey?.let { startActivity(TripDetailActivity.intent(this, it)) }
                R.id.navigationTripPlanner
            }
            is DeepLink.Table -> {
                link.stopId?.let(mainViewModel::changeTableStop)
                R.id.navigationTable
            }
            is DeepLink.Timetable -> R.id.navigationTimetables
            is DeepLink.Map -> R.id.navigationMap
            DeepLink.Invalid -> {
                // One dialog however many bad links arrive.
                if (supportFragmentManager.findFragmentByTag(UNABLE_TO_NAVIGATE) == null) {
                    UnableToNavigateDialog().show(supportFragmentManager, UNABLE_TO_NAVIGATE)
                }
                return
            }
        }
        if (supportFragmentManager.backStackEntryCount > 0) closeSearch()
        // Selecting the current tab again would recreate its screen.
        if (binding.navView.selectedItemId != tab) binding.navView.selectedItemId = tab
        // A line opens from the list, so a line screen restored with the tab makes way for it first.
        if (link is DeepLink.Timetable && link.line != null) navController.popBackStack(R.id.navigationTimetables, false)
        // The tab carries out the rest once its screen can.
        mainViewModel.pendingLink.value = link
    }

    private companion object {
        const val UNABLE_TO_NAVIGATE = "unableToNavigate"
        const val LOCATION_INTERVAL_MS = 5_000L
    }
}
