package eu.magicsk.transi.util

import android.content.Context
import android.text.method.LinkMovementMethod
import android.widget.TextView
import androidx.core.view.isVisible
import com.google.android.material.color.MaterialColors
import eu.magicsk.transi.BuildConfig
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import org.maplibre.android.MapLibre
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.offline.OfflineManager
import org.maplibre.android.style.layers.BackgroundLayer
import org.maplibre.android.style.layers.PropertyFactory.backgroundColor
import org.maplibre.android.style.layers.PropertyFactory.rasterFadeDuration
import org.maplibre.android.style.layers.RasterLayer
import org.maplibre.android.style.sources.RasterSource
import org.maplibre.android.style.sources.TileSet

/** Where the maps open before they know better: central Bratislava. */
val DEFAULT_MAP_CENTER = LatLng(48.145, 17.107)

private const val HOST = "tile.thunderforest.com"
/** Thunderforest's closest tiles; the map stops there, as the Google map did (MapLibre's zoom is one less). */
private const val TILE_MAX_ZOOM = 22
// The tiles are 512 px (@2x) shown 256 dp wide, as on the Google map.
private const val TILE_SIZE = 256
// ponytail: a fixed 150 MB of tiles kept across launches (MapLibre's default is 50 MB); a setting if anyone asks.
private const val TILE_CACHE_BYTES = 150L * 1024 * 1024

private var mapsStarted = false

/**
 * Starts MapLibre; before the first map view inflates. The tile URLs carry no API key, so MapLibre's logs and its tile
 * cache never hold it: the client adds it to Thunderforest's requests. MapLibre keeps the tiles in its database across
 * launches, draws a stored one at once and revalidates it once Thunderforest's max-age passed.
 */
fun startMaps(context: Context) {
    if (mapsStarted) return
    mapsStarted = true
    val app = context.applicationContext
    MapLibre.getInstance(app)
    val key = BuildConfig.THUNDERFOREST_API_KEY
    HttpRequestUtil.setOkHttpClient(
        OkHttpClient.Builder()
            // As many parallel tile requests as MapLibre's own client.
            .dispatcher(Dispatcher().apply { maxRequestsPerHost = 20 })
            .addInterceptor { chain ->
                val request = chain.request()
                if (key.isEmpty() || request.url.host != HOST) return@addInterceptor chain.proceed(request)
                chain.proceed(request.newBuilder().url(request.url.newBuilder().addQueryParameter("apikey", key).build()).build())
            }
            .build(),
    )
    OfflineManager.getInstance(app).setMaximumAmbientCacheSize(TILE_CACHE_BYTES, null)
}

/**
 * Thunderforest transport tiles as on iOS (dark at night), with [attribution] shown as their terms require; without an
 * API key just the theme's background under the app's own layers. MapLibre's logo and info button stay hidden, as
 * [attribution] is the credit. [layers] adds the screen's sources and layers; [onStyle] runs once it all loaded.
 */
fun MapLibreMap.useTransportTiles(dark: Boolean, attribution: TextView, layers: Style.Builder.() -> Unit, onStyle: (Style) -> Unit) {
    uiSettings.isLogoEnabled = false
    uiSettings.isAttributionEnabled = false
    setMaxZoomPreference(TILE_MAX_ZOOM - 1.0)
    val background = MaterialColors.getColor(attribution, com.google.android.material.R.attr.colorSurfaceContainer)
    val style = Style.Builder().withLayer(BackgroundLayer("background").withProperties(backgroundColor(background)))
    if (BuildConfig.THUNDERFOREST_API_KEY.isNotEmpty()) {
        val tiles = TileSet("2.2.0", "https://$HOST/${if (dark) "transport-dark" else "transport"}/{z}/{x}/{y}@2x.png")
        tiles.maxZoom = TILE_MAX_ZOOM.toFloat()
        // Until a sharper tile arrives MapLibre keeps drawing the closest loaded one scaled, so zooming never shows
        // blanks; without a fade the sharper tile replaces it at once, as on the Google map.
        style.withSource(RasterSource("tiles", tiles, TILE_SIZE))
            .withLayer(RasterLayer("tiles", "tiles").withProperties(rasterFadeDuration(0f)))
        attribution.movementMethod = LinkMovementMethod.getInstance()
        attribution.isVisible = true
    }
    style.layers()
    setStyle(style, onStyle)
}
