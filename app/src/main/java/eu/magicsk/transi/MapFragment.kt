package eu.magicsk.transi

import android.animation.Animator
import android.animation.AnimatorSet
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import androidx.core.graphics.applyCanvas
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toBitmap
import androidx.core.os.BundleCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnAttach
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetBehavior
import dagger.hilt.android.AndroidEntryPoint
import eu.magicsk.transi.adapters.MHDTableAdapter
import eu.magicsk.transi.data.remote.responses.Stop
import eu.magicsk.transi.databinding.FragmentMapBinding
import eu.magicsk.transi.util.DEFAULT_MAP_CENTER
import eu.magicsk.transi.util.MapCallout
import eu.magicsk.transi.util.MapTalkBackView
import eu.magicsk.transi.util.hasLocationPermission
import eu.magicsk.transi.util.isDarkTheme
import eu.magicsk.transi.util.onUserMove
import eu.magicsk.transi.util.showMessage
import eu.magicsk.transi.util.startMaps
import eu.magicsk.transi.util.useTransportTiles
import eu.magicsk.transi.view_models.MainViewModel
import eu.magicsk.transi.view_models.TableViewModel
import eu.magicsk.transi.view_models.TripPlannerViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.LocationComponentOptions
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.maps.SupportMapFragment
import org.maplibre.android.style.expressions.Expression.get
import org.maplibre.android.style.expressions.Expression.has
import org.maplibre.android.style.expressions.Expression.literal
import org.maplibre.android.style.expressions.Expression.not
import org.maplibre.android.style.expressions.Expression.step
import org.maplibre.android.style.expressions.Expression.stop
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.iconAllowOverlap
import org.maplibre.android.style.layers.PropertyFactory.iconAnchor
import org.maplibre.android.style.layers.PropertyFactory.iconIgnorePlacement
import org.maplibre.android.style.layers.PropertyFactory.iconImage
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The Map tab (iOS MapKitView): Thunderforest transport tiles, clustered stops, following the location, and a sheet
 * with the tapped stop's live board. With [ARG_ORIGIN] it is the stop search's "From map" picker instead: tapping a
 * stop's info window picks it for that search. The stops come from [MainViewModel], so a restored map has them too.
 */
@AndroidEntryPoint
class MapFragment : Fragment(R.layout.fragment_map) {
    private val mainViewModel: MainViewModel by activityViewModels()
    private val tripPlannerViewModel: TripPlannerViewModel by activityViewModels()
    // The sheet's own board, created only in the tab; the Table tab keeps its own.
    private val tableViewModel: TableViewModel by viewModels()

    private var binding: FragmentMapBinding? = null
    private var sheet: BottomSheetBehavior<View>? = null
    private var sheetBack: OnBackPressedCallback? = null
    private var map: MapLibreMap? = null
    /** The map's style once loaded, with the stop layers. */
    private var style: Style? = null
    private var callout: MapCallout? = null
    /** The picker's stop whose name the callout shows. */
    private var calloutStop: Stop? = null
    private var tableAdapter: MHDTableAdapter? = null
    private var shownStops: Map<Int, Stop> = emptyMap()
    // MapLibre may reuse a cluster_id for another group once the stops change, so TalkBack keys carry the stops' revision.
    private var stopsRevision = 0
    private var topInset = 0
    private var boardLive = false

    private var stops: List<Stop> = emptyList()
    private var selectedStop: Stop? = null
    /** The stop whose sheet was open before the view was recreated, shown again once the stops are known. */
    private var restoredStopId: Int? = null
    private var camera: CameraPosition? = null
    private var follow = true

    private val origin get() = arguments?.getString(ARG_ORIGIN)
    private val isPicker get() = origin != null

    override fun onCreate(savedInstanceState: Bundle?) {
        startMaps(requireContext())
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            camera = BundleCompat.getParcelable(savedInstanceState, STATE_CAMERA, CameraPosition::class.java)
            follow = savedInstanceState.getBoolean(STATE_FOLLOW, true)
            restoredStopId = savedInstanceState.getInt(STATE_STOP_ID).takeIf { it > 0 }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        camera?.let { outState.putParcelable(STATE_CAMERA, it) }
        outState.putBoolean(STATE_FOLLOW, follow)
        (selectedStop?.id ?: restoredStopId)?.let { outState.putInt(STATE_STOP_ID, it) }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = FragmentMapBinding.bind(view)
        this.binding = binding
        // Hidden until the tiles have drawn, so the empty surface never shows; then it fades in.
        binding.mapContainer.alpha = 0f
        val sheet = BottomSheetBehavior.from<View>(binding.mapSheet)
        this.sheet = sheet
        // Restored afterwards with the view state when it was open.
        sheet.state = BottomSheetBehavior.STATE_HIDDEN

        binding.mapLocationButton.setOnClickListener {
            when {
                follow -> setFollow(false)
                mainViewModel.actualLocation.value == null ->
                    binding.root.showMessage(R.string.no_location, anchor = binding.mapLocationButton)
                else -> setFollow(true)
            }
        }
        renderFollow()

        mainViewModel.stopList.observe(viewLifecycleOwner) { stops ->
            this.stops = stops
            showStops()
            restoreSheet()
            showRequestedStop()
        }
        mainViewModel.actualLocation.observe(viewLifecycleOwner) { location ->
            // The dot shows the location the rest of the app uses, not one of its own.
            map?.locationComponent?.takeIf { it.isLocationComponentActivated }?.forceLocationUpdate(location)
            if (follow) map?.animateCamera(CameraUpdateFactory.newLatLng(LatLng(location.latitude, location.longitude)))
        }
        // Answered permission prompts and location turned on or off.
        mainViewModel.locationAvailable.observe(viewLifecycleOwner) {
            enableMyLocation()
            renderChrome()
        }

        if (isPicker) {
            // The stop search's keyboard would cover the map.
            requireContext().getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(view.windowToken, 0)
        } else {
            setUpSheet(view, binding, sheet)
        }
        binding.mapTalkBack.targets = ::talkBackTargets
        binding.mapCallout.root.setOnClickListener { calloutStop?.let(::pick) }
        (childFragmentManager.findFragmentById(R.id.mapContainer) as? SupportMapFragment)?.getMapAsync(::onMapReady)
    }

    override fun onViewStateRestored(savedInstanceState: Bundle?) {
        super.onViewStateRestored(savedInstanceState)
        // Saved while sliding away, the sheet would come back collapsed without a stop.
        if (restoredStopId == null) sheet?.state = BottomSheetBehavior.STATE_HIDDEN
        renderChrome()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        restoredStopId = selectedStop?.id ?: restoredStopId
        selectedStop = null
        boardLive = false
        shownStops = emptyMap()
        binding = null
        sheet = null
        sheetBack = null
        map = null
        style = null
        callout = null
        calloutStop = null
        tableAdapter = null
    }

    // The tab runs under the status bar (MainActivity), so the map's controls and the full sheet keep clear of it.
    private fun setUpSheet(view: View, binding: FragmentMapBinding, sheet: BottomSheetBehavior<View>) {
        view.doOnAttach {
            topInset = ViewCompat.getRootWindowInsets(it)
                ?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())?.top ?: 0
            sheet.expandedOffset = topInset
            // Fully expanded, the sheet ends that far below the map; the padding lets the last row scroll into view.
            binding.mapSheetList.updatePadding(bottom = topInset)
            updateMapPadding()
        }
        ViewCompat.setAccessibilityHeading(binding.mapSheetStopName, true)

        val adapter = MHDTableAdapter { departure ->
            selectedStop?.let { DepartureActionsSheet.newInstance(departure, it).show(childFragmentManager, "departureActions") }
        }
        tableAdapter = adapter
        binding.mapSheetList.adapter = adapter
        binding.mapSheetList.layoutManager = LinearLayoutManager(context)
        binding.mapSheetList.itemAnimator?.changeDuration = 0
        tableViewModel.departures.observe(viewLifecycleOwner) { departures ->
            adapter.submitList(departures)
            renderBoardState()
        }
        tableViewModel.vehicles.observe(viewLifecycleOwner) { adapter.vehicles = it }
        tableViewModel.status.observe(viewLifecycleOwner) { renderBoardState() }
        tableViewModel.empty.observe(viewLifecycleOwner) { renderBoardState() }
        mainViewModel.pendingLink.observe(viewLifecycleOwner) { showRequestedStop() }

        binding.mapSheetClose.setOnClickListener { closeSheet() }
        // iOS: switch to the planner and plan to this stop, from Actual location once there is a fix.
        binding.mapSheetDirections.setOnClickListener {
            val stop = selectedStop ?: return@setOnClickListener
            tripPlannerViewModel.planFromActualLocationTo(stop, located = mainViewModel.actualLocation.value != null)
            closeSheet()
            (activity as? MainActivity)?.navigate(DeepLink.Trip)
        }

        // Predictive back slides the sheet away before back leaves the tab.
        val back = object : OnBackPressedCallback(false) {
            override fun handleOnBackStarted(backEvent: BackEventCompat) = sheet.startBackProgress(backEvent)
            override fun handleOnBackProgressed(backEvent: BackEventCompat) = sheet.updateBackProgress(backEvent)
            override fun handleOnBackPressed() = sheet.handleBackInvoked()
            override fun handleOnBackCancelled() = sheet.cancelBackProgress()
        }
        sheetBack = back
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, back)
        sheet.addBottomSheetCallback(object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(bottomSheet: View, newState: Int) {
                if (newState == BottomSheetBehavior.STATE_HIDDEN) onSheetClosed()
            }

            override fun onSlide(bottomSheet: View, slideOffset: Float) = Unit
        })

        // The remaining times tick while the map is on screen.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                syncBoard()
                try {
                    while (true) {
                        delay(10_000)
                        adapter.refresh()
                    }
                } finally {
                    boardLive = false
                    tableViewModel.disconnect()
                }
            }
        }
    }

    // The map is never faded in or out by a tab switch. A tab restored from its saved state brings back the fade it was
    // opened with, and the fragment transaction gives the outgoing map that fade too; an empty animator ends it at once.
    override fun onCreateAnimator(transit: Int, enter: Boolean, nextAnim: Int): Animator? = if (nextAnim != 0) AnimatorSet() else null

    /** Fades the map in once, the first time its tiles have drawn or the fallback runs out. */
    private fun revealMap() {
        val container = binding?.mapContainer ?: return
        if (container.alpha < 1f) container.animate().alpha(1f).setDuration(if (ValueAnimator.areAnimatorsEnabled()) 180L else 0L).start()
    }

    private fun onMapReady(mapLibreMap: MapLibreMap) {
        val binding = binding ?: return
        map = mapLibreMap
        callout = MapCallout(mapLibreMap, binding.mapCallout.root)
        mapLibreMap.uiSettings.compassGravity = Gravity.TOP or Gravity.START
        updateMapPadding()
        mapLibreMap.moveCamera(
            CameraUpdateFactory.newCameraPosition(camera ?: CameraPosition.Builder().target(DEFAULT_MAP_CENTER).zoom(DEFAULT_ZOOM).build())
        )
        // Offline the tiles never finish loading, so the map shows after a second anyway.
        (childFragmentManager.findFragmentById(R.id.mapContainer)?.view as? MapView)?.let { mapView ->
            mapView.addOnDidFinishRenderingMapListener(object : MapView.OnDidFinishRenderingMapListener {
                override fun onDidFinishRenderingMap(fully: Boolean) {
                    if (!fully) return
                    mapView.removeOnDidFinishRenderingMapListener(this)
                    revealMap()
                }
            })
        }
        viewLifecycleOwner.lifecycleScope.launch {
            delay(1000L)
            revealMap()
        }
        mainViewModel.actualLocation.value?.takeIf { follow }?.let {
            mapLibreMap.moveCamera(CameraUpdateFactory.newLatLng(LatLng(it.latitude, it.longitude)))
        }
        mapLibreMap.useTransportTiles(isDarkTheme(resources), binding.mapAttribution, layers = {
            withImage(STOP_ICON, stopIcon())
            CLUSTER_BUCKETS.forEach { withImage(clusterImage(it), clusterIcon(it)) }
            // As the Google map's clusters: four or more stops within about 50 dp, at every zoom but the closest.
            withSource(
                GeoJsonSource(
                    STOPS, GeoJsonOptions().withCluster(true).withClusterRadius(50).withClusterMinPoints(4)
                        .withClusterMaxZoom(20).withMaxZoom(21),
                )
            )
            withLayer(
                SymbolLayer(STOP_LAYER, STOPS).withFilter(not(has(POINT_COUNT))).withProperties(
                    iconImage(STOP_ICON), iconAnchor(Property.ICON_ANCHOR_BOTTOM), iconAllowOverlap(true), iconIgnorePlacement(true),
                )
            )
            val buckets = CLUSTER_BUCKETS.drop(1).map { stop(it, literal(clusterImage(it))) }
            withLayer(
                SymbolLayer(CLUSTER_LAYER, STOPS).withFilter(has(POINT_COUNT)).withProperties(
                    iconImage(step(get(POINT_COUNT), literal(clusterImage(CLUSTER_BUCKETS.first())), *buckets.toTypedArray())),
                    iconAllowOverlap(true), iconIgnorePlacement(true),
                )
            )
        }) { loaded ->
            if (map !== mapLibreMap) return@useTransportTiles
            style = loaded
            enableMyLocation()
            showStops()
            showRequestedStop()
        }
        mapLibreMap.addOnMapClickListener { onMapClick(mapLibreMap.projection.toScreenLocation(it)) }
        mapLibreMap.addOnCameraIdleListener {
            camera = mapLibreMap.cameraPosition
            this.binding?.mapTalkBack?.refresh()
        }
        mapLibreMap.onUserMove { setFollow(false) }
        showRequestedStop()
    }

    /** Below the status bar: the compass, and the center the map follows the location in. */
    private fun updateMapPadding() {
        val map = map ?: return
        val margin = dp(8)
        map.uiSettings.setCompassMargins(margin, topInset + margin, margin, margin)
        map.moveCamera(CameraUpdateFactory.paddingTo(0.0, topInset.toDouble(), 0.0, 0.0))
    }

    // The list is sorted again with every location fix; the markers change only when the stops do.
    private fun showStops() {
        val source = style?.getSourceAs<GeoJsonSource>(STOPS) ?: return
        val shown = stops.filter { it.id > 0 }.associateBy { it.id }
        if (shown.isEmpty() || shown == shownStops) return
        shownStops = shown
        stopsRevision++
        source.setGeoJson(FeatureCollection.fromFeatures(shown.values.map { stop ->
            Feature.fromGeometry(Point.fromLngLat(stop.lng, stop.lat)).apply { addNumberProperty(STOP_ID, stop.id) }
        }))
        binding?.mapTalkBack?.refresh()
    }

    /** A tap on a cluster zooms into it, on a stop selects it (the picker names it first), elsewhere deselects. */
    private fun onMapClick(screen: PointF): Boolean {
        val map = map ?: return false
        if (style == null) return false
        val slop = dp(8).toFloat()
        val area = RectF(screen.x - slop, screen.y - slop, screen.x + slop, screen.y + slop)
        val cluster = map.queryRenderedFeatures(area, CLUSTER_LAYER).firstOrNull()?.geometry() as? Point
        val stop = map.queryRenderedFeatures(area, STOP_LAYER).firstNotNullOfOrNull(::stopOf)
        when {
            cluster != null -> openCluster(cluster)
            stop != null -> tapStop(stop)
            isPicker -> hideCallout()
            // iOS: deselecting the stop closes its sheet.
            else -> closeSheet()
        }
        return true
    }

    // iOS zooms into a cluster to 0.6× its span.
    private fun openCluster(point: Point) {
        val map = map ?: return
        setFollow(false)
        map.animateCamera(
            CameraUpdateFactory.newLatLngZoom(LatLng(point.latitude(), point.longitude()), map.cameraPosition.zoom + CLUSTER_ZOOM_STEP)
        )
    }

    /** As the Google map's markers: in the picker the stop's name shows above it, and tapping the name picks it. */
    private fun tapStop(stop: Stop) {
        if (!isPicker) return select(stop)
        val map = map ?: return
        val point = LatLng(stop.lat, stop.lng)
        calloutStop = stop
        callout?.show(point, stop.name, stopIconHeight().toFloat())
        map.animateCamera(CameraUpdateFactory.newLatLng(point))
    }

    private fun hideCallout() {
        calloutStop = null
        callout?.hide()
    }

    private fun stopOf(feature: Feature): Stop? = feature.getNumberProperty(STOP_ID)?.toInt()?.let(shownStops::get)

    /** The stops and clusters on screen, for TalkBack. */
    private fun talkBackTargets(): List<MapTalkBackView.Target> {
        val map = map ?: return emptyList()
        val view = binding?.mapTalkBack ?: return emptyList()
        if (style == null) return emptyList()
        val screen = RectF(0f, 0f, view.width.toFloat(), view.height.toFloat())
        val iconHeight = stopIconHeight()
        return map.queryRenderedFeatures(screen, CLUSTER_LAYER, STOP_LAYER).mapNotNull { feature ->
            val point = feature.geometry() as? Point ?: return@mapNotNull null
            val at = map.projection.toScreenLocation(LatLng(point.latitude(), point.longitude()))
            val x = at.x.roundToInt()
            val y = at.y.roundToInt()
            val count = feature.getNumberProperty(POINT_COUNT)?.toInt()
            if (count != null) {
                val half = dp(20)
                MapTalkBackView.Target(
                    "cluster $stopsRevision:${feature.getNumberProperty(CLUSTER_ID)}", resources.getQuantityString(R.plurals.map_cluster_stops, count, count),
                    Rect(x - half, y - half, x + half, y + half),
                ) { openCluster(point) }
            } else {
                val stop = stopOf(feature) ?: return@mapNotNull null
                MapTalkBackView.Target("stop ${stop.id}", stop.name, Rect(x - iconHeight / 2, y - iconHeight, x + iconHeight / 2, y)) {
                    tapStop(stop)
                }
            }
        }
    }

    private fun restoreSheet() {
        val id = restoredStopId ?: return
        if (stops.isEmpty()) return
        restoredStopId = null
        stops.firstOrNull { it.id == id }?.let(::showSheet) ?: closeSheet()
    }

    // iOS openedURL "transi://map/{id}": selects that stop and zooms to about 500 m around it.
    private fun showRequestedStop() {
        if (isPicker) return
        val link = mainViewModel.pendingLink.value as? DeepLink.Map ?: return
        val id = link.stopId ?: return
        val map = map ?: return
        if (stops.isEmpty()) return
        mainViewModel.consumeLink(link)
        val stop = stops.firstOrNull { it.id == id } ?: return
        setFollow(false)
        select(stop)
        map.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(stop.lat, stop.lng), DEFAULT_ZOOM))
    }

    /** iOS didSelect: the Table tab changes to the stop too (and stops following the nearest one). */
    private fun select(stop: Stop) {
        mainViewModel.changeTableStop(stop.id)
        showSheet(stop)
    }

    private fun showSheet(stop: Stop) {
        val binding = binding ?: return
        val sheet = sheet ?: return
        selectedStop = stop
        binding.mapSheetStopName.text = stop.name
        tableAdapter?.platformLabels = stop.platform_labels
        tableViewModel.setStop(stop)
        // Also while it slides away, so a stop tapped meanwhile keeps it open.
        if (sheet.state != BottomSheetBehavior.STATE_EXPANDED) sheet.state = BottomSheetBehavior.STATE_HALF_EXPANDED
        syncBoard()
        renderChrome()
    }

    private fun closeSheet() {
        sheet?.state = BottomSheetBehavior.STATE_HIDDEN
        onSheetClosed()
    }

    private fun onSheetClosed() {
        if (selectedStop == null) return
        selectedStop = null
        syncBoard()
        renderChrome()
    }

    // The board is connected only while the sheet is open and the map is on screen.
    private fun syncBoard() {
        val live = selectedStop != null && viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        if (live == boardLive) return
        boardLive = live
        if (live) tableViewModel.connect() else tableViewModel.disconnect()
    }

    private fun renderBoardState() {
        val binding = binding ?: return
        binding.mapSheetLoading.isVisible = tableViewModel.showsLoading
        binding.mapSheetEmpty.isVisible = tableViewModel.showsEmpty
    }

    private fun renderChrome() {
        val binding = binding ?: return
        val open = selectedStop != null
        sheetBack?.isEnabled = open
        // The sheet covers the button, as on iOS.
        binding.mapLocationButton.isVisible = !open && requireContext().hasLocationPermission()
    }

    private fun setFollow(value: Boolean) {
        if (follow == value) return
        follow = value
        if (value) {
            mainViewModel.actualLocation.value?.let {
                map?.animateCamera(CameraUpdateFactory.newLatLng(LatLng(it.latitude, it.longitude)))
            }
        }
        renderFollow()
    }

    private fun renderFollow() {
        val button = binding?.mapLocationButton ?: return
        button.setImageResource(if (follow) R.drawable.ic_my_location else R.drawable.ic_location)
        ViewCompat.setStateDescription(
            button, getString(if (follow) R.string.map_following_location else R.string.map_not_following_location)
        )
    }

    /** The location dot, fed by the app's own location updates. */
    private fun enableMyLocation() {
        val map = map ?: return
        val style = style ?: return
        if (!requireContext().hasLocationPermission()) return
        val component = map.locationComponent
        if (!component.isLocationComponentActivated) {
            component.activateLocationComponent(
                LocationComponentActivationOptions.builder(requireContext(), style).useDefaultLocationEngine(false)
                    // As the Google map's dot: under the stops, and always blue, as the app's fixes may come rarely while
                    // standing still.
                    .locationComponentOptions(
                        LocationComponentOptions.builder(requireContext()).enableStaleState(false).layerBelow(STOP_LAYER).build()
                    )
                    .build()
            )
        }
        // Lint does not see the check above as a permission check, so the call handles the exception explicitly.
        try {
            component.isLocationComponentEnabled = true
        } catch (_: SecurityException) {
            // Revoked between the check and the call: the location dot stays off.
            return
        }
        // With the heading, as the Google map's dot.
        component.renderMode = RenderMode.COMPASS
        mainViewModel.actualLocation.value?.let(component::forceLocationUpdate)
    }

    private fun pick(stop: Stop) {
        val fragments = parentFragmentManager
        when (origin) {
            "editTextFrom" -> {
                fragments.popBackStack("tripTypeAhead", FragmentManager.POP_BACK_STACK_INCLUSIVE)
                tripPlannerViewModel.setSelectedFromStop(stop)
            }

            "editTextTo" -> {
                fragments.popBackStack("tripTypeAhead", FragmentManager.POP_BACK_STACK_INCLUSIVE)
                tripPlannerViewModel.setSelectedToStop(stop)
            }

            else -> {
                fragments.popBackStack("typeAhead", FragmentManager.POP_BACK_STACK_INCLUSIVE)
                mainViewModel.changeTableStop(stop.id)
            }
        }
    }

    // Mutated: tinting the shared drawable state would tint every other ic_marker too. The app's red, not the wallpaper
    // color, in the tone that stands out on the light or the dark tiles.
    private fun stopIcon(): Bitmap = ContextCompat.getDrawable(requireContext(), R.drawable.ic_marker)!!.mutate().let { drawable ->
        val red = if (isDarkTheme(resources)) R.color.md_theme_dark_primary else R.color.md_theme_light_primary
        drawable.setTint(ContextCompat.getColor(requireContext(), red))
        drawable.toBitmap()
    }

    private fun stopIconHeight() = ContextCompat.getDrawable(requireContext(), R.drawable.ic_marker)?.intrinsicHeight ?: dp(48)

    /**
     * The Google map's cluster: a circle in a color from blue to red by size, in a translucent white ring, with the
     * count or its bucket ("10+").
     */
    private fun clusterIcon(bucket: Int): Bitmap {
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15f, resources.displayMetrics)
            typeface = Typeface.DEFAULT_BOLD
        }
        val label = if (bucket < CLUSTER_BUCKETS[CLUSTER_PLUS]) bucket.toString() else "$bucket+"
        val metrics = text.fontMetrics
        val size = (max(text.measureText(label), metrics.descent - metrics.ascent) + 2 * dp(11)).roundToInt()
        val center = size / 2f
        // Its hue runs from 220° at no stops to 0° at 300 and more.
        val share = (300 - min(bucket, 300)) / 300f
        return createBitmap(size, size).applyCanvas {
            drawCircle(center, center, center, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x80FFFFFF.toInt() })
            drawCircle(center, center, center - dp(3), Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.HSVToColor(floatArrayOf(share * share * 220f, 1f, 0.6f))
            })
            drawText(label, center, center - (metrics.ascent + metrics.descent) / 2, text)
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    companion object {
        /** The stop search that opened the map as a picker: "editText", "editTextFrom" or "editTextTo". */
        const val ARG_ORIGIN = "origin"
        private const val STATE_CAMERA = "camera"
        private const val STATE_FOLLOW = "follow"
        private const val STATE_STOP_ID = "stopId"
        // About 500 m across a phone in portrait, iOS's default region (MapLibre's zoom is one less than Google's).
        private const val DEFAULT_ZOOM = 15.3
        // iOS zooms into a cluster to 0.6× its span: log2(1 / 0.6).
        private const val CLUSTER_ZOOM_STEP = 0.74
        private const val STOPS = "stops"
        private const val STOP_LAYER = "stops"
        private const val CLUSTER_LAYER = "clusters"
        private const val STOP_ICON = "stop"
        private const val STOP_ID = "id"
        private const val POINT_COUNT = "point_count"
        private const val CLUSTER_ID = "cluster_id"
        /** The smallest stop counts each cluster image stands for: the exact count up to 9, then "10+" and so on. */
        private val CLUSTER_BUCKETS = listOf(4, 5, 6, 7, 8, 9, 10, 20, 50, 100, 200, 500, 1000)
        private val CLUSTER_PLUS = CLUSTER_BUCKETS.indexOf(10)
        private fun clusterImage(bucket: Int) = "cluster-$bucket"
    }
}
