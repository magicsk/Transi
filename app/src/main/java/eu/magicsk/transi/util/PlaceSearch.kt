package eu.magicsk.transi.util

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import eu.magicsk.transi.data.remote.responses.Stop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.math.abs

/** The area the planner covers, IDS BK's stops (iOS PlaceSearch.region): under a degree each way, as place ids need. */
private const val CENTER_LAT = 48.34
private const val CENTER_LON = 17.28
private const val SPAN_LAT = 0.8
private const val SPAN_LON = 0.98
private const val MAX_PLACES = 5

/**
 * Addresses and places matching [text] in the planner's area, as planner ends ([placeStop]), from the platform geocoder.
 * None without one, without a connection, or when it fails.
 */
suspend fun findPlaces(context: Context, text: String): List<Stop> {
    if (text.isBlank() || !Geocoder.isPresent()) return emptyList()
    val geocoder = Geocoder(context)
    val south = CENTER_LAT - SPAN_LAT / 2
    val west = CENTER_LON - SPAN_LON / 2
    val north = CENTER_LAT + SPAN_LAT / 2
    val east = CENTER_LON + SPAN_LON / 2
    val addresses = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        suspendCancellableCoroutine { continuation ->
            geocoder.getFromLocationName(text, MAX_PLACES, south, west, north, east, object : Geocoder.GeocodeListener {
                override fun onGeocode(addresses: MutableList<Address>) = continuation.resume(addresses)
                override fun onError(errorMessage: String?) = continuation.resume(emptyList())
            })
        }
    } else {
        withContext(Dispatchers.IO) {
            try {
                @Suppress("DEPRECATION")
                geocoder.getFromLocationName(text, MAX_PLACES, south, west, north, east)
            } catch (_: IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }.orEmpty()
    }
    return addresses
        .filter { it.hasLatitude() && it.hasLongitude() && abs(it.latitude - CENTER_LAT) <= SPAN_LAT / 2 && abs(it.longitude - CENTER_LON) <= SPAN_LON / 2 }
        .mapNotNull { address -> placeName(address)?.let { placeStop(it, address.locality.orEmpty(), address.latitude, address.longitude) } }
        .distinctBy { it.name to it.city }
}

/** A place's own name, else its street and number, else the address's first line. */
private fun placeName(address: Address): String? {
    val street = listOfNotNull(address.thoroughfare, address.subThoroughfare).joinToString(" ").takeIf { it.isNotBlank() }
    val feature = address.featureName?.takeIf { it.isNotBlank() && it != address.subThoroughfare && it != address.thoroughfare }
    return feature ?: street ?: address.getAddressLine(0)
}
