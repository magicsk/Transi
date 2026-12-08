package eu.magicsk.transi

import android.Manifest
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.graphics.createBitmap
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updateMargins
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.color.MaterialColors
import dagger.hilt.android.AndroidEntryPoint
import eu.magicsk.transi.adapters.TripDetailAdapter
import eu.magicsk.transi.adapters.platformSpoken
import eu.magicsk.transi.adapters.tripDetailRows
import eu.magicsk.transi.data.models.Journey
import eu.magicsk.transi.data.models.MapFocus
import eu.magicsk.transi.data.models.SeasonPass
import eu.magicsk.transi.data.models.TicketCatalogue
import eu.magicsk.transi.data.models.TicketCoverage
import eu.magicsk.transi.data.models.TimetableShape
import eu.magicsk.transi.data.models.TripDetailState
import eu.magicsk.transi.data.models.focusPoints
import eu.magicsk.transi.data.models.partPoints
import eu.magicsk.transi.data.models.path
import eu.magicsk.transi.data.models.plannerGson
import eu.magicsk.transi.data.models.shapeEndpoint
import eu.magicsk.transi.data.remote.responses.idsbk.StopGps
import eu.magicsk.transi.databinding.ActivityTripDetailBinding
import eu.magicsk.transi.repository.FollowedTrips
import eu.magicsk.transi.repository.ScheduledTrips
import eu.magicsk.transi.repository.TicketCatalogueProvider
import eu.magicsk.transi.util.DEFAULT_MAP_CENTER
import eu.magicsk.transi.util.MapCallout
import eu.magicsk.transi.util.MapTalkBackView
import eu.magicsk.transi.util.Prefs
import eu.magicsk.transi.util.getLineColor
import eu.magicsk.transi.util.getLineTextColor
import eu.magicsk.transi.util.isDarkTheme
import eu.magicsk.transi.util.onUserMove
import eu.magicsk.transi.util.seasonPass
import eu.magicsk.transi.util.startMaps
import eu.magicsk.transi.util.useTransportTiles
import eu.magicsk.transi.util.vehicleIcon
import eu.magicsk.transi.view_models.TripDetailViewModel
import kotlinx.coroutines.launch
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.LocationComponentOptions
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.maps.SupportMapFragment
import org.maplibre.android.style.expressions.Expression.eq
import org.maplibre.android.style.expressions.Expression.get
import org.maplibre.android.style.expressions.Expression.literal
import org.maplibre.android.style.expressions.Expression.switchCase
import org.maplibre.android.style.expressions.Expression.toColor
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.circleColor
import org.maplibre.android.style.layers.PropertyFactory.circleRadius
import org.maplibre.android.style.layers.PropertyFactory.circleSortKey
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeColor
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeWidth
import org.maplibre.android.style.layers.PropertyFactory.iconAllowOverlap
import org.maplibre.android.style.layers.PropertyFactory.iconAnchor
import org.maplibre.android.style.layers.PropertyFactory.iconIgnorePlacement
import org.maplibre.android.style.layers.PropertyFactory.iconImage
import org.maplibre.android.style.layers.PropertyFactory.lineCap
import org.maplibre.android.style.layers.PropertyFactory.lineColor
import org.maplibre.android.style.layers.PropertyFactory.lineDasharray
import org.maplibre.android.style.layers.PropertyFactory.lineJoin
import org.maplibre.android.style.layers.PropertyFactory.lineWidth
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.android.utils.ColorUtils
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import javax.inject.Inject
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A journey on a full-screen map, with its summary, steps and stops in a persistent sheet (iOS TripDetailView). Its own
 * activity, so the planner underneath keeps its pages and scroll position and the system back gesture previews it.
 */
@AndroidEntryPoint
class TripDetailActivity : AppCompatActivity() {
    @Inject
    lateinit var ticketCatalogue: TicketCatalogueProvider

    @Inject
    lateinit var followedTrips: FollowedTrips

    @Inject
    lateinit var scheduledTrips: ScheduledTrips

    private val viewModel: TripDetailViewModel by viewModels()
    private lateinit var binding: ActivityTripDetailBinding
    private lateinit var behavior: BottomSheetBehavior<View>
    private lateinit var adapter: TripDetailAdapter
    private var map: MapLibreMap? = null
    /** The map's style once loaded, with the route's layers. */
    private var style: Style? = null
    private var callout: MapCallout? = null
    /** What the map was last fitted to; null once the user moved it. */
    private var focus: MapFocus? = MapFocus.Route
    /** The sheet height the map fits above while the sheet moves. */
    private var lastStableState = BottomSheetBehavior.STATE_HALF_EXPANDED
    private var drawnJourney: Journey? = null
    private var drawnShapes = emptyMap<String, TimetableShape>()
    private val pins = mutableListOf<Mark>()
    private val dots = mutableListOf<Mark>()
    /** The pin or dot of the focused stop. */
    private var highlighted: Mark? = null
    private var catalogue: TicketCatalogue? = null
    private var pass: SeasonPass? = null
    private var bars = Insets.NONE

    /**
     * A stop drawn on the map: a pin with its [icon] [lift] px tall, or a dot in [color]; [name] shows above it when
     * selected or tapped, [label] is TalkBack's.
     */
    private class Mark(val point: LatLng, val name: String, val label: String, val lift: Float, val icon: String?, @ColorInt val color: Int)

    override fun onCreate(savedInstanceState: Bundle?) {
        startMaps(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val state = viewModel.state.value
        if (state == null) {
            finish()
            return
        }
        binding = ActivityTripDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)
        TripQuestion.attach(this, followedTrips)
        val parts = state.journey.parts
        binding.tripDetailToolbar.title = TextUtils.expandTemplate(
            getText(R.string.trip_detail_route), parts.first().startStopName.orEmpty(), parts.last().endStopName.orEmpty(),
        )
        binding.tripDetailToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        adapter = TripDetailAdapter(
            onFocus = { focusMap(it, animated = ValueAnimator.areAnimatorsEnabled(), lower = true) },
            onRetry = viewModel::loadStops,
            onToggle = viewModel::toggleExpanded,
            onStartTrip = ::startTrip,
            onEndTrip = { LiveUpdatesService.endTrip(this) },
            onScheduleTrip = { viewModel.state.value?.journey?.let(scheduledTrips::schedule) },
            onCancelSchedule = { viewModel.state.value?.scheduled?.let(scheduledTrips::cancel) },
            onKeepFollowing = { LiveUpdatesService.keepFollowingTrip(this) },
            onConfirmMissed = { LiveUpdatesService.confirmMissedTrip(this) },
            onAlternative = { journey ->
                // iOS opens the connection followed instead in place of this one.
                LiveUpdatesService.startTrip(this, journey)
                startActivity(intent(this, journey))
                finish()
            },
        )
        binding.tripDetailList.adapter = adapter
        binding.tripDetailList.addOnLayoutChangeListener { list, _, _, _, _, _, _, _, _ -> list.post(::updateSheetHeights) }
        binding.tripDetailToolbar.addOnLayoutChangeListener { toolbar, _, _, _, _, _, _, _, _ -> toolbar.post(::updateSheetHeights) }

        behavior = BottomSheetBehavior.from(binding.tripDetailSheet)
        if (savedInstanceState == null) behavior.state = BottomSheetBehavior.STATE_HALF_EXPANDED
        behavior.addBottomSheetCallback(object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(bottomSheet: View, newState: Int) {
                if (newState !in STABLE_STATES) return
                lastStableState = newState
                // Down at the summary, the summary shows, not the rows the list was left scrolled to.
                if (newState == BottomSheetBehavior.STATE_COLLAPSED) binding.tripDetailList.scrollToPosition(0)
                // Fit the map above where the user left the sheet.
                focus?.let { focusMap(it, animated = ValueAnimator.areAnimatorsEnabled()) }
            }

            override fun onSlide(bottomSheet: View, slideOffset: Float) = Unit
        })
        // Every frame: the behavior moves the sheet without a layout, also to its first resting height.
        binding.root.viewTreeObserver.addOnPreDrawListener {
            fadeAttribution()
            true
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            binding.tripDetailToolbar.updatePadding(left = bars.left, top = bars.top, right = bars.right)
            binding.tripDetailList.updatePadding(left = bars.left, right = bars.right)
            binding.tripDetailAttribution.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                updateMargins(left = bars.left, right = bars.right)
            }
            binding.tripDetailLocationButton.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                updateMargins(left = bars.left + dp(8), right = bars.right + dp(8))
            }
            updateSheetHeights()
            insets
        }

        binding.tripDetailTalkBack.targets = ::talkBackTargets
        binding.tripDetailLocationButton.setOnClickListener { showMyLocation() }
        (supportFragmentManager.findFragmentById(R.id.tripDetailMap) as? SupportMapFragment)?.getMapAsync(::onMapReady)
        viewModel.state.observe(this) { it?.let(::render) }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ticketCatalogue.state.collect { state ->
                    catalogue = state.catalogue
                    viewModel.state.value?.let(::render)
                }
            }
        }
        // Its reminder was tapped.
        if (savedInstanceState == null && intent.action == ScheduledTrips.ACTION_START) startTrip()
    }

    override fun onStart() {
        super.onStart()
        if (viewModel.state.value == null) return
        pass = Prefs.get(this).seasonPass()
        ticketCatalogue.load()
        viewModel.start()
        // The app may come on screen here, over a MainActivity that isn't starting: a trip started by its alarm gets the location.
        if (followedTrips.saved() != null) LiveUpdatesService.restoreTrip(this)
    }

    override fun onStop() {
        viewModel.stop()
        super.onStop()
    }

    /**
     * Follows the journey in the trip notification. The walk to each stop and a missed vehicle need the precise location,
     * so the first start asks for it while the app is on screen (that is all a trip needs; no background location). Once
     * granted, the request answers at once without a dialog.
     */
    private fun startTrip() =
        locationRequest.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))

    // The trip starts either way: without the location it shows the steps without distances.
    private val locationRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        viewModel.state.value?.journey?.let { LiveUpdatesService.startTrip(this, it) }
    }

    private fun render(state: TripDetailState) {
        val notificationsOn = NotificationManagerCompat.from(this).areNotificationsEnabled()
        adapter.submitList(tripDetailRows(state, TicketCoverage.of(state.journey, pass, catalogue), notificationsOn))
        val sameJourney = state.journey == drawnJourney
        if (sameJourney && state.shapes == drawnShapes) return
        drawnJourney = state.journey
        drawnShapes = state.shapes
        val style = style ?: return
        // A shape loaded: only the lines change.
        if (sameJourney) return drawLines(style, state.journey)
        drawRoute(style, state.journey)
        if (focus == MapFocus.Route) focusMap(MapFocus.Route, animated = false)
    }

    private fun onMapReady(mapLibreMap: MapLibreMap) {
        map = mapLibreMap
        callout = MapCallout(mapLibreMap, binding.mapCallout.root)
        mapLibreMap.uiSettings.compassGravity = Gravity.TOP or Gravity.START
        // Places the compass below the bar.
        updateSheetHeights()
        // The Google map's 12.5: MapLibre's zoom levels are one less for the same scale.
        mapLibreMap.moveCamera(CameraUpdateFactory.newLatLngZoom(DEFAULT_MAP_CENTER, 11.5))
        // Without a Thunderforest key, a plain background under the route.
        mapLibreMap.useTransportTiles(isDarkTheme(resources), binding.tripDetailAttribution, layers = { routeLayers() }) { loaded ->
            style = loaded
            enableMyLocation(mapLibreMap, loaded)
            drawnJourney?.let { drawRoute(loaded, it) }
            // After the next layout, which places the sheet.
            binding.root.doOnLayout { focus?.let { focusMap(it, animated = false) } }
        }
        // The user moving the map stops fitting it to what the sheet picked.
        mapLibreMap.onUserMove {
            focus = null
            highlightFocusedStop()
        }
        mapLibreMap.addOnCameraIdleListener { binding.tripDetailTalkBack.refresh() }
        mapLibreMap.addOnMapClickListener { onMapClick(mapLibreMap.projection.toScreenLocation(it)) }
    }

    /** The location dot with the Google map's button that shows it, given the permission. */
    private fun enableMyLocation(map: MapLibreMap, style: Style) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) return
        val component = map.locationComponent
        component.activateLocationComponent(
            LocationComponentActivationOptions.builder(this, style)
                // As the Google map's dot: under the stops, and always blue.
                .locationComponentOptions(LocationComponentOptions.builder(this).enableStaleState(false).layerBelow(DOT_LAYER).build())
                .build()
        )
        component.isLocationComponentEnabled = true
        component.renderMode = RenderMode.COMPASS
        binding.tripDetailLocationButton.isVisible = true
    }

    /** As the Google map's button: centers the location, and the map stops fitting what the sheet picked. */
    private fun showMyLocation() {
        val location = map?.locationComponent?.lastKnownLocation
        if (location == null) {
            Toast.makeText(this, R.string.no_location, Toast.LENGTH_SHORT).show()
            return
        }
        focus = null
        highlightFocusedStop()
        map?.animateCamera(CameraUpdateFactory.newLatLng(LatLng(location.latitude, location.longitude)))
    }

    /** The attribution rides on the sheet; it fades out under the bar as the sheet rises to full height over the map. */
    private fun fadeAttribution() {
        val attribution = binding.tripDetailAttribution
        val room = binding.tripDetailSheet.top - binding.tripDetailToolbar.height - attribution.height
        attribution.alpha = (room.toFloat() / attribution.height.coerceAtLeast(1)).coerceIn(0f, 1f)
    }

    /** The sheet's summary height ends just below the summary card's summary, at most 0.8 of the half height. */
    private fun updateSheetHeights() {
        val toolbarHeight = binding.tripDetailToolbar.height
        if (behavior.expandedOffset != toolbarHeight) behavior.expandedOffset = toolbarHeight
        map?.uiSettings?.setCompassMargins(bars.left + dp(8), toolbarHeight + dp(8), bars.right + dp(8), 0)
        val list = binding.tripDetailList
        // The sheet runs under the navigation bar, and fully expanded it ends the bar's height below the screen; its
        // list scrolls clear of both.
        list.updatePadding(bottom = bars.bottom + dp(16) + toolbarHeight)
        // Measured while the list shows its top.
        if (list.canScrollVertically(-1)) return
        val summary = list.findViewHolderForAdapterPosition(0) as? TripDetailAdapter.SummaryHolder ?: return
        val summaryEnd = list.top + summary.itemView.top + summary.binding.tripSummary.bottom
        val peek = min(summaryEnd + dp(12) + bars.bottom, (binding.root.height * behavior.halfExpandedRatio * 0.8f).roundToInt())
        if (peek > 0 && peek != behavior.peekHeight) behavior.setPeekHeight(peek, true)
    }

    // Route

    /** The route's sources and layers, empty until a journey is drawn; pins over dots over rides over walks. */
    private fun Style.Builder.routeLayers() {
        val surface = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSurface)
        withSource(GeoJsonSource(LINES))
        withSource(GeoJsonSource(DOTS))
        withSource(GeoJsonSource(PINS))
        withLayer(
            LineLayer(WALK_LAYER, LINES).withFilter(eq(get(KIND), WALK)).withProperties(
                lineColor(getColor(R.color.table_grey)), lineWidth(5f),
                // Round dots 9 dp apart, in line widths.
                lineDasharray(arrayOf(0f, (5f + 9f) / 5f)), lineCap(Property.LINE_CAP_ROUND), lineJoin(Property.LINE_JOIN_ROUND),
            )
        )
        withLayer(
            LineLayer(CASING_LAYER, LINES).withFilter(eq(get(KIND), RIDE)).withProperties(
                lineColor(surface), lineWidth(9f), lineCap(Property.LINE_CAP_ROUND), lineJoin(Property.LINE_JOIN_ROUND),
            )
        )
        withLayer(
            LineLayer(RIDE_LAYER, LINES).withFilter(eq(get(KIND), RIDE)).withProperties(
                lineColor(toColor(get(COLOR))), lineWidth(5f), lineCap(Property.LINE_CAP_ROUND), lineJoin(Property.LINE_JOIN_ROUND),
            )
        )
        // A ring in the line's color, or a larger filled dot on top while selected.
        val selected = eq(get(SELECTED), literal(true))
        withLayer(
            CircleLayer(DOT_LAYER, DOTS).withProperties(
                circleRadius(switchCase(selected, literal(6f), literal(3f))),
                circleColor(switchCase(selected, toColor(get(COLOR)), literal(ColorUtils.colorToRgbaString(surface)))),
                circleStrokeWidth(switchCase(selected, literal(3f), literal(2f))),
                circleStrokeColor(switchCase(selected, literal(ColorUtils.colorToRgbaString(surface)), toColor(get(COLOR)))),
                circleSortKey(switchCase(selected, literal(1f), literal(0f))),
            )
        )
        withLayer(
            SymbolLayer(PIN_LAYER, PINS).withProperties(
                iconImage(get(ICON)), iconAnchor(Property.ICON_ANCHOR_BOTTOM), iconAllowOverlap(true), iconIgnorePlacement(true),
            )
        )
    }

    private fun drawRoute(style: Style, journey: Journey) {
        drawLines(style, journey)
        pins.forEach { pin -> pin.icon?.let(style::removeImage) }
        pins.clear()
        dots.clear()
        highlighted = null
        callout?.hide()
        val gray = getColor(R.color.table_grey)
        val white = getColor(R.color.white)
        val dark = isDarkTheme(resources)
        val parts = journey.parts
        parts.forEachIndexed { index, part ->
            if (part.isWalk) {
                // A journey that starts or ends on foot has no platform pin there.
                val start = part.startStopGps
                if (index == 0 && start != null) {
                    val name = part.startStopName.orEmpty()
                    addPin(style, start, name, null, R.drawable.ic_directions_walk, gray, white, getString(R.string.trip_detail_pin_start, name))
                }
                val end = part.endStopGps
                if (index == parts.lastIndex && end != null) {
                    val name = part.endStopName.orEmpty()
                    addPin(style, end, name, null, R.drawable.ic_flag, gray, white, getString(R.string.trip_detail_pin_destination, name))
                }
                return@forEachIndexed
            }
            val line = part.routeShortName.orEmpty()
            val color = getColor(getLineColor(line, dark))
            val glyphColor = getColor(getLineTextColor(line))
            // Where a stop has no platform letter, as at train stations.
            val vehicle = vehicleIcon(line)
            part.stops.orEmpty().drop(1).dropLast(1).forEach { stop ->
                val gps = stop.gps ?: return@forEach
                val name = stop.name.orEmpty()
                dots += Mark(gps.latLng, name, name, dp(5).toFloat(), null, color)
            }
            part.startStopGps?.let { gps ->
                val name = part.startStopName.orEmpty()
                val label = getString(R.string.trip_detail_pin_board, line, name) + platformSpoken(part.startStopCode)
                addPin(style, gps, name, part.startStopCode, vehicle, color, glyphColor, label)
            }
            part.endStopGps?.let { gps ->
                val name = part.endStopName.orEmpty()
                val label = getString(R.string.trip_detail_pin_get_off, line, name) + platformSpoken(part.endStopCode)
                addPin(style, gps, name, part.endStopCode, vehicle, color, glyphColor, label)
            }
        }
        style.getSourceAs<GeoJsonSource>(PINS)?.setGeoJson(FeatureCollection.fromFeatures(pins.map { pin ->
            Feature.fromGeometry(pin.point.toPoint()).apply { addStringProperty(ICON, pin.icon) }
        }))
        showDots(style)
        highlightFocusedStop()
        binding.tripDetailTalkBack.refresh()
    }

    private fun showDots(style: Style) {
        style.getSourceAs<GeoJsonSource>(DOTS)?.setGeoJson(FeatureCollection.fromFeatures(dots.mapIndexed { index, dot ->
            Feature.fromGeometry(dot.point.toPoint()).apply {
                // A tap finds the dot by this: the map hands back positions rebuilt from its tiles, not the ones given.
                addNumberProperty(DOT_INDEX, index)
                addStringProperty(COLOR, ColorUtils.colorToRgbaString(dot.color))
                addBooleanProperty(SELECTED, dot === highlighted)
            }
        }))
    }

    /** Walks dotted gray; rides in their line's color over a casing, along the roads and tracks once their shape loaded. */
    private fun drawLines(style: Style, journey: Journey) {
        val dark = isDarkTheme(resources)
        val parts = journey.parts
        val lines = parts.indices.mapNotNull { index ->
            val part = parts[index]
            val points = partPoints(parts, index).takeIf { it.size > 1 } ?: return@mapNotNull null
            if (part.isWalk) return@mapNotNull line(points).apply { addStringProperty(KIND, WALK) }
            val path = part.shapeEndpoint?.let(drawnShapes::get)?.path(part.stops.orEmpty().mapNotNull { it.gps }) ?: points
            line(path).apply {
                addStringProperty(KIND, RIDE)
                addStringProperty(COLOR, ColorUtils.colorToRgbaString(getColor(getLineColor(part.routeShortName.orEmpty(), dark))))
            }
        }
        style.getSourceAs<GeoJsonSource>(LINES)?.setGeoJson(FeatureCollection.fromFeatures(lines))
    }

    private fun line(path: List<StopGps>) = Feature.fromGeometry(LineString.fromLngLats(path.map { Point.fromLngLat(it.lon, it.lat) }))

    private fun addPin(
        style: Style,
        gps: StopGps,
        name: String,
        platform: String?,
        @DrawableRes glyph: Int,
        @ColorInt color: Int,
        @ColorInt glyphColor: Int,
        label: String,
    ) {
        val icon = pinIcon(color, glyphColor, platform, glyph)
        val id = "pin-${pins.size}"
        style.addImage(id, icon)
        pins += Mark(gps.latLng, name, label, icon.height.toFloat(), id, color)
    }

    /** A balloon in the line's colour with the platform letter, or [glyph] without one; its tip on the stop. */
    private fun pinIcon(@ColorInt color: Int, @ColorInt glyphColor: Int, letter: String?, @DrawableRes glyph: Int): Bitmap {
        val density = resources.displayMetrics.density
        val radius = 15 * density
        val stroke = 2 * density
        val size = (2 * (radius + stroke)).roundToInt()
        val height = (size / (1 - PIN_TIP)).roundToInt()
        // Ends at the tip, which the map anchors on the stop.
        val bitmap = createBitmap(size, (height * PIN_ANCHOR).roundToInt())
        val canvas = Canvas(bitmap)
        val cx = size / 2f
        val cy = size / 2f
        val balloon = Path().apply { addCircle(cx, cy, radius, Path.Direction.CW) }
        balloon.op(Path().apply {
            moveTo(cx - radius * 0.6f, cy + radius * 0.75f)
            lineTo(cx, height * PIN_ANCHOR)
            lineTo(cx + radius * 0.6f, cy + radius * 0.75f)
            close()
        }, Path.Op.UNION)
        canvas.drawPath(balloon, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color })
        canvas.drawPath(balloon, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSurface)
            style = Paint.Style.STROKE
            strokeWidth = stroke
        })
        val code = letter?.takeIf { it.isNotEmpty() }
        if (code != null) {
            val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = glyphColor
                textAlign = Paint.Align.CENTER
                textSize = 15 * density
                typeface = resources.getFont(R.font.roboto_bold)
            }
            canvas.drawText(code, cx, cy - (text.ascent() + text.descent()) / 2, text)
        } else {
            AppCompatResources.getDrawable(this, glyph)?.mutate()?.let { icon ->
                icon.setTint(glyphColor)
                val half = (9 * density).roundToInt()
                icon.setBounds(cx.roundToInt() - half, cy.roundToInt() - half, cx.roundToInt() + half, cy.roundToInt() + half)
                icon.draw(canvas)
            }
        }
        return bitmap
    }

    // Focus

    /**
     * Fits [target] into the map above the sheet, after lowering the sheet to half height when [lower] and it is
     * higher. While the full-height sheet covers the map, the map is fitted once the sheet comes down.
     */
    private fun focusMap(target: MapFocus, animated: Boolean, lower: Boolean = false) {
        focus = target
        highlightFocusedStop()
        val map = map ?: return
        val journey = viewModel.state.value?.journey ?: return
        val points = focusPoints(target, journey.parts).takeIf { it.isNotEmpty() } ?: return
        var resting = when (val state = behavior.state) {
            in STABLE_STATES -> state
            else -> lastStableState
        }
        if (lower && resting == BottomSheetBehavior.STATE_EXPANDED) {
            behavior.state = BottomSheetBehavior.STATE_HALF_EXPANDED
            resting = BottomSheetBehavior.STATE_HALF_EXPANDED
        }
        if (resting == BottomSheetBehavior.STATE_EXPANDED) return
        val width = binding.root.width
        val height = binding.root.height
        val top = binding.tripDetailToolbar.height
        val bottom = if (resting == BottomSheetBehavior.STATE_COLLAPSED) behavior.peekHeight else (height * behavior.halfExpandedRatio).roundToInt()
        val room = min(width - bars.left - bars.right, height - top - bottom)
        if (room <= 0) return
        val stops = points.map { it.latLng }
        val center = stops.singleOrNull() ?: LatLngBounds.Builder().includes(stops).build().center
        // Keep at least ~300 m around a stop or a short change.
        val fitted = LatLngBounds.Builder().includes(
            stops + listOf(center.offset(150.0, 0.0), center.offset(-150.0, 0.0), center.offset(0.0, 150.0), center.offset(0.0, -150.0))
        ).build()
        val margin = min(dp(48), room / 4)
        val update = CameraUpdateFactory.newLatLngBounds(fitted, bars.left + margin, top + margin, bars.right + margin, bottom + margin)
        if (animated) map.animateCamera(update) else map.moveCamera(update)
    }

    /** Selects the pin or dot of the stop picked in the sheet, and deselects it once the map shows something else. */
    private fun highlightFocusedStop() {
        // The sheet's stop lists and the journey's ends may place a stop a few meters apart.
        val point = (focus as? MapFocus.StopAt)?.gps?.latLng
        val nearest = point?.let { target ->
            (pins + dots)
                .map { it to it.point.distanceTo(target) }
                .filter { it.second < 30 }
                .minByOrNull { it.second }?.first
        }
        if (nearest == highlighted) return
        val previous = highlighted
        highlighted = nearest
        // A pin shows its name; a dot grows.
        if (previous?.icon != null && callout?.point == previous.point) callout?.hide()
        if (nearest?.icon != null) callout?.show(nearest.point, nearest.name, nearest.lift)
        if (previous?.icon == null || nearest?.icon == null) style?.let(::showDots)
    }

    /** As the Google map's markers: a tapped pin or dot shows its name and comes to the center; elsewhere hides it. */
    private fun onMapClick(screen: PointF): Boolean {
        val map = map ?: return false
        val slop = dp(8).toFloat()
        val area = RectF(screen.x - slop, screen.y - slop, screen.x + slop, screen.y + slop)
        val hit = if (style == null) null else {
            map.queryRenderedFeatures(area, PIN_LAYER).firstNotNullOfOrNull { feature ->
                pins.firstOrNull { it.icon == feature.getStringProperty(ICON) }
            } ?: map.queryRenderedFeatures(area, DOT_LAYER).firstNotNullOfOrNull { feature ->
                feature.getNumberProperty(DOT_INDEX)?.toInt()?.let(dots::getOrNull)
            }
        }
        if (hit == null) callout?.hide() else showMark(hit)
        return hit != null
    }

    private fun showMark(mark: Mark) {
        callout?.show(mark.point, mark.name, mark.lift)
        map?.animateCamera(CameraUpdateFactory.newLatLng(mark.point))
    }

    /** The pins and dots on screen, for TalkBack. */
    private fun talkBackTargets(): List<MapTalkBackView.Target> {
        val map = map ?: return emptyList()
        val view = binding.tripDetailTalkBack
        val screen = Rect(0, 0, view.width, view.height)
        return (dots + pins).mapNotNull { mark ->
            val at = map.projection.toScreenLocation(mark.point)
            val x = at.x.roundToInt()
            val y = at.y.roundToInt()
            val half = if (mark.icon == null) dp(12) else (mark.lift / 2).roundToInt()
            val bounds = if (mark.icon == null) Rect(x - half, y - half, x + half, y + half) else Rect(x - half, y - mark.lift.roundToInt(), x + half, y)
            if (!Rect.intersects(bounds, screen)) return@mapNotNull null
            MapTalkBackView.Target("${mark.label} ${mark.point.latitude},${mark.point.longitude}", mark.label, bounds) { showMark(mark) }
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private val StopGps.latLng get() = LatLng(lat, lon)

    private fun LatLng.toPoint() = Point.fromLngLat(longitude, latitude)

    /** [north] and [east] meters away. */
    private fun LatLng.offset(north: Double, east: Double) =
        LatLng(latitude + north / METERS_PER_DEGREE, longitude + east / (METERS_PER_DEGREE * cos(Math.toRadians(latitude))))

    companion object {
        /** The share of a pin's bitmap below its balloon, down to the tip. */
        private const val PIN_TIP = 0.25f
        private const val PIN_ANCHOR = 0.97f
        private const val METERS_PER_DEGREE = 111_320.0
        private const val LINES = "lines"
        private const val DOTS = "dots"
        private const val PINS = "pins"
        private const val WALK_LAYER = "walks"
        private const val CASING_LAYER = "casings"
        private const val RIDE_LAYER = "rides"
        private const val DOT_LAYER = "dots"
        private const val PIN_LAYER = "pins"
        private const val KIND = "kind"
        private const val WALK = "walk"
        private const val RIDE = "ride"
        private const val COLOR = "color"
        private const val SELECTED = "selected"
        private const val ICON = "icon"
        private const val DOT_INDEX = "index"
        private val STABLE_STATES = setOf(
            BottomSheetBehavior.STATE_COLLAPSED, BottomSheetBehavior.STATE_HALF_EXPANDED, BottomSheetBehavior.STATE_EXPANDED,
        )

        fun intent(context: Context, journey: Journey): Intent = Intent(context, TripDetailActivity::class.java)
            .putExtra(TripDetailViewModel.EXTRA_JOURNEY, plannerGson.toJson(journey))
    }
}
