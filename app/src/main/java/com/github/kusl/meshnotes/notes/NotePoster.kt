package com.github.kusl.meshnotes.notes

import com.github.kusl.meshnotes.capture.SnapshotCapturer
import com.github.kusl.meshnotes.core.CaptureStatus
import com.github.kusl.meshnotes.core.LocationReading
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.core.NetworkKind
import com.github.kusl.meshnotes.core.NoteBody
import com.github.kusl.meshnotes.core.Records
import com.github.kusl.meshnotes.core.Uuid7Generator
import com.github.kusl.meshnotes.core.VerifiedNote
import com.github.kusl.meshnotes.core.WeatherReading
import com.github.kusl.meshnotes.data.NoteStore
import com.github.kusl.meshnotes.data.Origin
import com.github.kusl.meshnotes.data.Settings
import com.github.kusl.meshnotes.identity.IdentityManager
import com.github.kusl.meshnotes.weather.WeatherClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Context gathered while the user was still typing, so posting doesn't wait for a GPS fix. */
data class Prefetch(val location: LocationReading, val atMs: Long, val weather: WeatherReading?)

sealed interface PostResult {
    data class Posted(val note: VerifiedNote, val weatherQueued: Boolean) : PostResult
    data class Failed(val message: String) : PostResult
}

/**
 * Writes a note: one snapshot of context, signed, stored. Metadata is best effort and never
 * stops a note; the identity key and the signature are not: without them nothing is saved.
 */
class NotePoster(
    private val identity: IdentityManager,
    private val ids: Uuid7Generator,
    private val capturer: SnapshotCapturer,
    private val weather: WeatherClient,
    private val store: NoteStore,
    private val settings: () -> Settings,
    private val onWeatherQueued: () -> Unit,
) {
    private val log = Logger("NotePoster")

    suspend fun post(rawText: String, prefetch: Prefetch?): PostResult {
        val text = rawText.trim()
        if (text.isEmpty()) return PostResult.Failed("Write something first.")
        if (text.length > Records.MAX_TEXT_LENGTH) return PostResult.Failed("A note holds at most ${Records.MAX_TEXT_LENGTH} characters.")

        val me = try {
            identity.require()
        } catch (e: Exception) {
            log.e(e) { "No identity key: the note was not saved" }
            return PostResult.Failed("Your identity key isn't available, so the note can't be signed and wasn't saved. ${e.message ?: ""}".trim())
        }

        val id = ids.next()
        val now = id.timestampMillis
        val body = coroutineScope {
            val location = async {
                prefetch?.let { p -> p.location.takeIf { it.captured && now - p.atMs < PREFETCH_MAX_AGE_MS } }
                    ?: capturer.location(LOCATION_TIMEOUT_MS)
            }
            val sensors = async { capturer.sensors(SENSOR_TIMEOUT_MS) }
            val battery = capturer.battery()
            val network = capturer.network()
            val loc = location.await()
            // Weather fetched while typing counts if it was for this same fix and this note's hour.
            val prefetched = prefetch?.let { p -> p.weather?.takeIf { w -> w.captured && p.location == loc && w.observedAtMs == nearestHour(now) } }
            val weatherReading = when {
                !settings().weatherLookup -> WeatherReading.missing(CaptureStatus.DISABLED_IN_SETTINGS)
                !loc.captured -> WeatherReading.missing(CaptureStatus.NOT_ASKED)
                prefetched != null -> prefetched
                network.kind == NetworkKind.OFFLINE -> WeatherReading.missing(CaptureStatus.OFFLINE)
                else -> weather.capture(loc.latitude!!, loc.longitude!!, now, WEATHER_TIMEOUT_MS)
            }
            NoteBody(text, loc, sensors.await(), battery, network, weatherReading)
        }

        val signed = try {
            Records.signNote(me, id, body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.e(e) { "Signing failed: the note was not saved" }
            return PostResult.Failed("The note couldn't be signed, so it wasn't saved. ${e.message ?: ""}".trim())
        }
        try {
            store.insert(listOf(signed), Origin.WRITTEN_HERE)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.e(e) { "Storing note ${signed.note.id} failed" }
            return PostResult.Failed("The note couldn't be saved: ${e.message}")
        }

        val queue = body.location.captured && body.weather.status in LATE_WEATHER_STATUSES
        if (queue) {
            store.enqueueWeather(signed.key, body.location.latitude!!, body.location.longitude!!, now)
            onWeatherQueued()
        }
        log.i {
            "Posted note ${signed.note.id}: ${body.capturedCount} readings captured, location ${body.location.status}, " +
                "weather ${body.weather.status}${if (queue) " (queued for later)" else ""}"
        }
        return PostResult.Posted(signed, queue)
    }

    companion object {
        const val LOCATION_TIMEOUT_MS = 2_500L
        const val SENSOR_TIMEOUT_MS = 1_500L
        const val WEATHER_TIMEOUT_MS = 2_500L
        const val PREFETCH_MAX_AGE_MS = 5 * 60 * 1000L
        val LATE_WEATHER_STATUSES = setOf(CaptureStatus.OFFLINE, CaptureStatus.TIMEOUT, CaptureStatus.ERROR)

        /** The start of the hour nearest [ms], which is what Open-Meteo's hourly data is keyed by. */
        fun nearestHour(ms: Long): Long = Math.round(ms / 3_600_000.0) * 3_600_000
    }
}
