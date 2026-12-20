package dev.schrammel.protego_parentis.context

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import dev.schrammel.protego_parentis.model.DeviceContext
import dev.schrammel.protego_parentis.model.DeviceTag
import dev.schrammel.protego_parentis.model.Place
import dev.schrammel.protego_parentis.model.PlaceDwell
import dev.schrammel.protego_parentis.model.PlaceReading

/** Which of the context sources this phone is currently able to read. */
data class ContextCapabilities(
    /**
     * Whether fine location is granted — the one permission that gates both
     * the SSID (Android only discloses it to a location-holding app) and the
     * saved-places check. One field rather than two identical ones: under the
     * current permission model they can never disagree, and carrying them
     * separately read as two independent capabilities when they aren't.
     */
    val canReadLocation: Boolean,
    val canReadNearbyDevices: Boolean,
)

/**
 * Turns the phone's surroundings into the resolved [DeviceContext] the rules see.
 *
 * This is the only place in the app that touches a coordinate, an SSID or a
 * Bluetooth address, and none of them leave it. A location becomes "inside these
 * places" and is discarded; the rules engine downstream is structurally unable to
 * log or transmit a position because it never receives one.
 *
 * Every source fails closed. If a permission is missing the value is simply
 * absent, which makes conditions evaluate to false — a revoked permission can
 * never turn a block into an allowance by accident.
 */
class ContextProvider(context: Context) {

    private val appContext = context.applicationContext

    fun capabilities(): ContextCapabilities = ContextCapabilities(
        canReadLocation = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION),
        canReadNearbyDevices = hasPermission(Manifest.permission.BLUETOOTH_CONNECT),
    )

    fun current(places: List<Place>): DeviceContext {
        val capabilities = capabilities()
        val knownPlaces = placesIfKnown(places)
        return DeviceContext(
            wifiSsid = wifiSsid(),
            nearbyDevices = nearbyDevices(),
            insidePlaces = knownPlaces.orEmpty(),
            batteryPercent = BatteryReader.percent(appContext),
            locationKnown = knownPlaces != null,
            nearbyDevicesKnown = capabilities.canReadNearbyDevices,
        )
    }

    // ---------- Wi-Fi ----------

    /**
     * The connected network's name, or null.
     *
     * Android only reveals the SSID to apps holding a location permission, because
     * a network name is itself a location signal. Without it the value is null and
     * every Wi-Fi rule simply does not apply.
     */
    private fun wifiSsid(): String? {
        if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) return null

        return runCatching {
            val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
                ?: return null
            val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
                ?: return null
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null

            val info = capabilities.transportInfo as? WifiInfo ?: return null
            // The platform wraps the name in quotes, and reports this placeholder
            // when it will not tell us.
            info.ssid
                ?.trim('"')
                ?.takeIf { it.isNotBlank() && it != UNKNOWN_SSID }
        }.getOrElse {
            Log.d(TAG, "Could not read the network name", it)
            null
        }
    }

    // ---------- places ----------

    /**
     * Which saved places the phone is currently inside.
     *
     * Uses the last known fix rather than requesting a new one: rules are checked
     * every few minutes, and waking the GPS on that cadence would be a serious
     * battery cost for a question that rarely changes. A stale fix means a rule
     * lags rather than misfires.
     */
    private fun insidePlaces(places: List<Place>): Set<dev.schrammel.protego_parentis.model.PlaceId> =
        placesIfKnown(places).orEmpty()

    /**
     * [insidePlaces], but null when the phone cannot say where it is: no
     * permission, or no fix younger than [MAX_LOCATION_AGE_MILLIS].
     *
     * The places the phone counts as inside once confirmed, not what the
     * newest fix alone says: arriving or leaving takes two fixes at least a
     * minute apart (see [PlaceDwell]), so driving past a place is neither.
     *
     * The rules can treat "don't know" as "not there"; announcing arrivals
     * cannot. A phone lying still at home overnight, with nothing else asking
     * for a location, ages out of its last fix, and reading that as "outside
     * every place" told the parents their child had left home, and later that
     * they had arrived again, without anyone moving.
     */
    @SuppressLint("MissingPermission")
    fun placesIfKnown(places: List<Place>): Set<dev.schrammel.protego_parentis.model.PlaceId>? {
        if (places.isEmpty()) return emptySet()
        if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) return null

        val location = lastKnownLocation() ?: return null

        val reading = PlaceReading(
            inside = places.filter { place -> within(location, place) }.mapTo(mutableSetOf()) { it.id },
            fixTimeMillis = location.time,
        )
        return PlaceDwellStore(appContext).advance(reading, places.mapTo(mutableSetOf()) { it.id }).confirmed
    }

    private fun lastKnownLocation(): Location? =
        newestFix()
            // A fix from before the staleness bound is worse than no fix at all: it
            // would report "inside" or "outside" a place from a position that may no
            // longer be true, which is a misfire rather than the lag this function's
            // own doc comment promises.
            ?.takeIf { System.currentTimeMillis() - it.time <= MAX_LOCATION_AGE_MILLIS }

    /**
     * The newest fix the phone has, however old: network, GPS, the passive
     * provider (whatever any other app last obtained) and our own last
     * request. Network first in spirit: far cheaper, and accurate enough for
     * a place with the minimum radius the model enforces (100m).
     */
    @SuppressLint("MissingPermission")
    private fun newestFix(): Location? = runCatching {
        val manager = appContext.getSystemService(LocationManager::class.java) ?: return null
        listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { provider ->
                runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
            }
            .plus(listOfNotNull(ownFix))
            .maxByOrNull { it.time }
    }.getOrElse {
        Log.d(TAG, "Could not read a location", it)
        null
    }

    /**
     * Asks for one low-power fix of our own when the newest is stale (#290).
     *
     * Places used to be judged only from fixes other apps happened to ask
     * for, and a quiet phone often had none from the last half hour: a place
     * rule then read "not there" — lifting "block games at school" at school.
     * The caller only asks while a rule or the arrival alerts use places, and
     * [PlaceFixPolicy] limits it to one network (not GPS) fix per quarter
     * hour, or one a minute while a place is confirming. Returns at once; the
     * answer is used from the next pass.
     */
    @SuppressLint("MissingPermission")
    fun refreshPlacesFixIfStale() {
        if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) return
        val now = SystemClock.elapsedRealtime()
        val fixAge = newestFix()?.let { System.currentTimeMillis() - it.time }
        val sinceRequest = lastRequestElapsed?.let { now - it }
        val confirming = PlaceDwellStore(appContext).current().awaitingConfirmation
        if (!PlaceFixPolicy.shouldRequest(fixAge, sinceRequest, confirming)) return
        runCatching {
            val manager = appContext.getSystemService(LocationManager::class.java) ?: return
            if (!manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) return
            lastRequestElapsed = now
            manager.getCurrentLocation(LocationManager.NETWORK_PROVIDER, null, { it.run() }) { location ->
                if (location != null) ownFix = location
            }
        }.onFailure { Log.d(TAG, "Could not ask for a place fix", it) }
    }

    private fun within(location: Location, place: Place): Boolean {
        val results = FloatArray(1)
        Location.distanceBetween(
            location.latitude,
            location.longitude,
            place.latitude,
            place.longitude,
            results,
        )
        // The fix's own accuracy is added to the radius, capped, so a poor fix does
        // not repeatedly drop the phone out of a place it has not left — but an
        // unbounded accuracy figure (common indoors/urban on a network fix) can no
        // longer widen the radius without limit and report "inside" from far away.
        val accuracy = location.accuracy.coerceAtMost(MAX_ACCURACY_METRES)
        return results[0] <= place.radiusMetres + accuracy
    }

    // ---------- nearby devices ----------

    /**
     * Paired Bluetooth devices that are currently connected.
     *
     * Connection rather than a proximity scan, deliberately. Continuous BLE
     * scanning is a heavy battery cost and a far broader permission, and for the
     * case this exists for — "is a parent's phone with them" — a paired,
     * connected device is a good enough and much cheaper proxy.
     */
    @SuppressLint("MissingPermission")
    private fun nearbyDevices(): Set<DeviceTag> {
        if (!hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) return emptySet()

        return runCatching {
            val manager = appContext.getSystemService(BluetoothManager::class.java)
                ?: return emptySet()
            val adapter = manager.adapter ?: return emptySet()
            if (!adapter.isEnabled) return emptySet()

            // GATT is Bluetooth LE only; a car, a headset or a phone connected
            // the ordinary way is known only from BluetoothConnections (#289).
            manager.getConnectedDevices(BluetoothProfile.GATT)
                .plus(manager.getConnectedDevices(BluetoothProfile.GATT_SERVER))
                .mapNotNullTo(mutableSetOf()) { device ->
                    device.address?.let(::DeviceTag)
                }
                .plus(BluetoothConnections.connected().map(::DeviceTag))
        }.getOrElse {
            Log.d(TAG, "Could not read connected devices", it)
            emptySet()
        }
    }

    // ---------- plumbing ----------

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) ==
            PackageManager.PERMISSION_GRANTED

    private companion object {
        const val TAG = "DementorContext"

        /** What Android reports when it will not disclose the network name. */
        const val UNKNOWN_SSID = "<unknown ssid>"

        /** Beyond this age a last-known fix is treated as no fix at all. */
        const val MAX_LOCATION_AGE_MILLIS = 30 * 60 * 1000L

        /** Process-wide, like the fix itself: every tick builds its own provider. */
        @Volatile
        var ownFix: Location? = null

        @Volatile
        var lastRequestElapsed: Long? = null

        /** The most a fix's own accuracy may widen a place's radius by. */
        const val MAX_ACCURACY_METRES = 150f
    }
}
