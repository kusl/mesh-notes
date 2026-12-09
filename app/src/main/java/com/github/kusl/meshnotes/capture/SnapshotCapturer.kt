package com.github.kusl.meshnotes.capture

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.github.kusl.meshnotes.core.BatteryReading
import com.github.kusl.meshnotes.core.CaptureStatus
import com.github.kusl.meshnotes.core.LocationReading
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.core.NetworkKind
import com.github.kusl.meshnotes.core.NetworkReading
import com.github.kusl.meshnotes.core.SensorKind
import com.github.kusl.meshnotes.core.SensorReading
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One best-effort, point-in-time snapshot of the phone's context. Nothing here ever throws or
 * blocks for long: a missing permission, a switched-off service, absent hardware or a slow fix
 * each becomes an explicit [CaptureStatus], and the note is saved anyway. Sensors are sampled
 * once, then unregistered; there are no background streams.
 */
class SnapshotCapturer(private val context: Context) {
    private val log = Logger("Capture")
    private val sensorManager: SensorManager? = context.getSystemService(SensorManager::class.java)
    private val locationManager: LocationManager? = context.getSystemService(LocationManager::class.java)
    private val connectivity: ConnectivityManager? = context.getSystemService(ConnectivityManager::class.java)

    fun hasLocationPermission(): Boolean =
        granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION)

    fun locationServicesOn(): Boolean = locationManager?.let(LocationManagerCompat::isLocationEnabled) == true

    private fun granted(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /** Sensors this phone has, of those a note records. */
    fun availableSensors(): Set<SensorKind> = SensorKind.entries.filterTo(HashSet()) { kind ->
        val type = if (kind == SensorKind.ORIENTATION) Sensor.TYPE_ROTATION_VECTOR else androidType(kind)
        sensorManager?.getDefaultSensor(type) != null
    }

    // ---- Location ----

    /** The best location within [timeoutMs]: a fresh fix if one arrives, else a recent last-known one. */
    suspend fun location(timeoutMs: Long): LocationReading {
        if (!hasLocationPermission()) return LocationReading.missing(CaptureStatus.PERMISSION_DENIED)
        val lm = locationManager ?: return LocationReading.missing(CaptureStatus.UNAVAILABLE)
        if (!LocationManagerCompat.isLocationEnabled(lm)) return LocationReading.missing(CaptureStatus.SERVICES_DISABLED)
        val providers = enabledProviders(lm)
        if (providers.isEmpty()) return LocationReading.missing(CaptureStatus.UNAVAILABLE)
        return try {
            val fresh = withTimeoutOrNull(timeoutMs) { firstFix(lm, providers) }
            val fix = fresh ?: lastKnown(lm, providers)?.takeIf { System.currentTimeMillis() - it.time < MAX_LAST_KNOWN_AGE_MS }
            if (fix == null) {
                log.i { "No location fix within $timeoutMs ms from $providers" }
                LocationReading.missing(CaptureStatus.TIMEOUT)
            } else {
                toReading(fix).also { log.d { "Location from ${fix.provider}, ±${fix.accuracy} m${if (fresh == null) " (last known)" else ""}" } }
            }
        } catch (e: SecurityException) {
            log.w(e) { "Location permission was withdrawn" }
            LocationReading.missing(CaptureStatus.PERMISSION_DENIED)
        } catch (e: Exception) {
            log.e(e) { "Location failed" }
            LocationReading.missing(CaptureStatus.ERROR)
        }
    }

    private fun enabledProviders(lm: LocationManager): List<String> {
        val candidates = buildList {
            if (Build.VERSION.SDK_INT >= 31) add(LocationManager.FUSED_PROVIDER)
            if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }
        val all = lm.allProviders
        return candidates.filter { it in all && runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
    }

    /** Asks every enabled provider at once and takes whichever answers first. */
    private suspend fun firstFix(lm: LocationManager, providers: List<String>): Location? = coroutineScope {
        val winner = CompletableDeferred<Location?>()
        val jobs = providers.map { provider -> launch { currentLocation(lm, provider)?.let { winner.complete(it) } } }
        launch {
            jobs.forEach { it.join() }
            winner.complete(null)
        }
        winner.await().also { jobs.forEach { j -> j.cancel() } }
    }

    @SuppressLint("MissingPermission") // Checked by location() before this runs.
    @Suppress("DEPRECATION") // requestSingleUpdate is the only one-shot API before Android 11.
    private suspend fun currentLocation(lm: LocationManager, provider: String): Location? = suspendCancellableCoroutine { cont ->
        if (Build.VERSION.SDK_INT >= 30) {
            val signal = CancellationSignal()
            cont.invokeOnCancellation { signal.cancel() }
            lm.getCurrentLocation(provider, signal, ContextCompat.getMainExecutor(context)) { location ->
                if (cont.isActive) cont.resume(location)
            }
        } else {
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    if (cont.isActive) cont.resume(location)
                }

                @Deprecated("Deprecated in Java")
                override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {
                }

                override fun onProviderEnabled(provider: String) {}

                override fun onProviderDisabled(provider: String) {
                    if (cont.isActive) cont.resume(null)
                }
            }
            cont.invokeOnCancellation { lm.removeUpdates(listener) }
            lm.requestSingleUpdate(provider, listener, Looper.getMainLooper())
        }
    }

    @SuppressLint("MissingPermission")
    private fun lastKnown(lm: LocationManager, providers: List<String>): Location? =
        providers.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }

    private fun toReading(fix: Location) = LocationReading(
        status = CaptureStatus.CAPTURED,
        latitude = fix.latitude,
        longitude = fix.longitude,
        accuracyM = if (fix.hasAccuracy()) fix.accuracy.toDouble() else null,
        altitudeM = if (fix.hasAltitude()) fix.altitude else null,
        speedMps = if (fix.hasSpeed()) fix.speed.toDouble() else null,
        bearingDeg = if (fix.hasBearing()) fix.bearing.toDouble() else null,
        fixTimeMs = fix.time.takeIf { it > 0 },
        provider = fix.provider,
    )

    // ---- Sensors ----

    /** One sample from every sensor a note records, in parallel, each within [timeoutMs]. */
    suspend fun sensors(timeoutMs: Long): List<SensorReading> = coroutineScope {
        val direct = SensorKind.entries.filter { it != SensorKind.ORIENTATION }.map { kind -> async { sample(kind, timeoutMs) } }.awaitAll()
        direct + orientation(direct.first { it.code == SensorKind.ROTATION_VECTOR.code })
    }

    private suspend fun sample(kind: SensorKind, timeoutMs: Long): SensorReading {
        val manager = sensorManager ?: return SensorReading.of(kind, CaptureStatus.UNAVAILABLE)
        val sensor = manager.getDefaultSensor(androidType(kind)) ?: return SensorReading.of(kind, CaptureStatus.UNAVAILABLE)
        if (kind == SensorKind.STEP_COUNTER && Build.VERSION.SDK_INT >= 29 && !granted(Manifest.permission.ACTIVITY_RECOGNITION)) {
            return SensorReading.of(kind, CaptureStatus.PERMISSION_DENIED)
        }
        return try {
            val event = withTimeoutOrNull(timeoutMs) { firstEvent(manager, sensor) }
                ?: return SensorReading.of(kind, CaptureStatus.TIMEOUT)
            val values = event.first.take(kind.axes.size).map(Float::toDouble).filter(Double::isFinite)
            if (values.isEmpty()) SensorReading.of(kind, CaptureStatus.ERROR) else SensorReading(kind.code, CaptureStatus.CAPTURED, values, event.second)
        } catch (e: Exception) {
            log.w(e) { "${kind.label} failed" }
            SensorReading.of(kind, CaptureStatus.ERROR)
        }
    }

    /** The first event's values and accuracy; the listener is removed as soon as it arrives. */
    private suspend fun firstEvent(manager: SensorManager, sensor: Sensor): Pair<FloatArray, Int> = suspendCancellableCoroutine { cont ->
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                manager.unregisterListener(this)
                if (cont.isActive) cont.resume(event.values.copyOf() to event.accuracy)
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        cont.invokeOnCancellation { manager.unregisterListener(listener) }
        if (!manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)) {
            if (cont.isActive) cont.resumeWith(Result.failure(IllegalStateException("registerListener refused")))
        }
    }

    /** Azimuth, pitch and roll in degrees, derived from the rotation vector sample. */
    private fun orientation(rotation: SensorReading): SensorReading {
        if (!rotation.captured || rotation.values.size < 3) return SensorReading.of(SensorKind.ORIENTATION, rotation.status)
        val matrix = FloatArray(9)
        SensorManager.getRotationMatrixFromVector(matrix, rotation.values.map(Double::toFloat).toFloatArray())
        val angles = SensorManager.getOrientation(matrix, FloatArray(3))
        return SensorReading(SensorKind.ORIENTATION.code, CaptureStatus.CAPTURED, angles.map { Math.toDegrees(it.toDouble()) }, rotation.accuracy)
    }

    private fun androidType(kind: SensorKind): Int = when (kind) {
        SensorKind.ACCELEROMETER -> Sensor.TYPE_ACCELEROMETER
        SensorKind.GYROSCOPE -> Sensor.TYPE_GYROSCOPE
        SensorKind.MAGNETOMETER -> Sensor.TYPE_MAGNETIC_FIELD
        SensorKind.LIGHT -> Sensor.TYPE_LIGHT
        SensorKind.ROTATION_VECTOR, SensorKind.ORIENTATION -> Sensor.TYPE_ROTATION_VECTOR
        SensorKind.PRESSURE -> Sensor.TYPE_PRESSURE
        SensorKind.STEP_COUNTER -> Sensor.TYPE_STEP_COUNTER
        SensorKind.AMBIENT_TEMPERATURE -> Sensor.TYPE_AMBIENT_TEMPERATURE
        SensorKind.RELATIVE_HUMIDITY -> Sensor.TYPE_RELATIVE_HUMIDITY
    }

    // ---- Battery and network ----

    fun battery(): BatteryReading = try {
        val manager = context.getSystemService(BatteryManager::class.java)
        val percent = manager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: Int.MIN_VALUE
        if (manager == null || percent !in 0..100) BatteryReading(CaptureStatus.UNAVAILABLE) else BatteryReading(CaptureStatus.CAPTURED, percent, manager.isCharging)
    } catch (e: Exception) {
        log.w(e) { "Battery failed" }
        BatteryReading(CaptureStatus.ERROR)
    }

    fun network(): NetworkReading = try {
        val cm = connectivity ?: return NetworkReading(CaptureStatus.UNAVAILABLE)
        val caps = cm.activeNetwork?.let(cm::getNetworkCapabilities)
        val kind = when {
            caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> NetworkKind.OFFLINE
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkKind.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkKind.CELLULAR
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkKind.ETHERNET
            else -> NetworkKind.OTHER
        }
        NetworkReading(CaptureStatus.CAPTURED, kind)
    } catch (e: SecurityException) {
        NetworkReading(CaptureStatus.PERMISSION_DENIED)
    } catch (e: Exception) {
        log.w(e) { "Network state failed" }
        NetworkReading(CaptureStatus.ERROR)
    }

    fun isOnline(): Boolean = network().kind.let { it != null && it != NetworkKind.OFFLINE }

    private companion object {
        const val MAX_LAST_KNOWN_AGE_MS = 10 * 60 * 1000L
    }
}
