package com.github.kusl.meshnotes.weather

import com.github.kusl.meshnotes.core.CaptureStatus
import com.github.kusl.meshnotes.core.Ed25519Identity
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.core.OpenMeteo
import com.github.kusl.meshnotes.core.Records
import com.github.kusl.meshnotes.core.Uuid7Generator
import com.github.kusl.meshnotes.core.WeatherLookupException
import com.github.kusl.meshnotes.core.WeatherReading
import com.github.kusl.meshnotes.data.NoteStore
import com.github.kusl.meshnotes.data.Origin
import com.github.kusl.meshnotes.data.WeatherJob
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

/** Open-Meteo over `HttpURLConnection`, always on [Dispatchers.IO]. */
class WeatherClient(private val clock: () -> Long = System::currentTimeMillis) {
    private val log = Logger("Weather")

    /**
     * Weather for the hour of [atMs] at a place; throws on any failure. Socket reads don't stop
     * for coroutine cancellation, so [timeoutMs] bounds the connection itself.
     */
    suspend fun fetch(latitude: Double, longitude: Double, atMs: Long, timeoutMs: Int = 8_000): WeatherReading = runInterruptible(Dispatchers.IO) {
        val request = OpenMeteo.request(latitude, longitude, atMs, clock())
        log.d { "GET ${request.url}" }
        val connection = URL(request.url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", "MeshNotes (https://github.com/kusl/mesh-notes)")
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    if (out.size() > MAX_RESPONSE) throw IOException("Open-Meteo response too large")
                }
                out.toString("UTF-8")
            } ?: ""
            if (status !in 200..299 && !body.contains("\"error\"")) throw IOException("Open-Meteo answered HTTP $status")
            OpenMeteo.parse(body, atMs, clock(), request.source).also {
                log.i { "Weather for ${it.observedAtMs} from ${request.source}: ${OpenMeteo.summary(it)}" }
            }
        } finally {
            connection.disconnect()
        }
    }

    /** As [fetch], but never throws: failures become the matching [CaptureStatus]. */
    suspend fun capture(latitude: Double, longitude: Double, atMs: Long, timeoutMs: Long): WeatherReading = try {
        withTimeoutOrNull(timeoutMs) { fetch(latitude, longitude, atMs, timeoutMs.toInt()) } ?: WeatherReading.missing(CaptureStatus.TIMEOUT)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.w(e) { "Weather lookup failed" }
        WeatherReading.missing(statusFor(e))
    }

    companion object {
        private const val MAX_RESPONSE = 2 * 1024 * 1024

        fun statusFor(e: Exception): CaptureStatus = when (e) {
            is UnknownHostException, is ConnectException -> CaptureStatus.OFFLINE
            is SocketTimeoutException -> CaptureStatus.TIMEOUT
            else -> CaptureStatus.ERROR
        }
    }
}

/**
 * Late weather for this phone's own notes that were written offline, or whose lookup failed:
 * when the phone is online again, fetch the weather of each note's *creation hour* and store it
 * as a signed [com.github.kusl.meshnotes.core.WeatherAnnotation]. The note itself never changes.
 */
class WeatherQueue(
    private val store: NoteStore,
    private val client: WeatherClient,
    private val identity: suspend () -> Ed25519Identity,
    private val ids: Uuid7Generator,
    private val enabled: () -> Boolean,
    private val online: () -> Boolean,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val log = Logger("WeatherQueue")
    private val wake = Channel<Unit>(Channel.CONFLATED)

    fun start() {
        scope.launch {
            while (true) {
                withTimeoutOrNull(RECHECK_MS) { wake.receive() }
                try {
                    drain()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.e(e) { "Late weather pass failed" }
                }
            }
        }
        trigger()
    }

    /** Look now: called on start-up, when the network comes back and after a note is queued. */
    fun trigger() {
        wake.trySend(Unit)
    }

    private suspend fun drain() {
        if (!enabled() || !online()) return
        val jobs = store.dueWeather(clock())
        if (jobs.isEmpty()) return
        log.i { "Looking up late weather for ${jobs.size} notes" }
        for (job in jobs) {
            if (!online()) return
            process(job)
            delay(250) // Be gentle with a free API.
        }
    }

    private suspend fun process(job: WeatherJob) {
        try {
            val weather = client.fetch(job.latitude, job.longitude, job.createdAtMs)
            val me = identity()
            val annotation = Records.signAnnotation(me, ids.next(), job.target, weather)
            store.insert(listOf(annotation), Origin.WRITTEN_HERE)
            store.removeWeather(job.target)
            log.i { "Late weather stored for note ${job.target.uuid}: observed ${weather.observedAtMs}, fetched ${weather.fetchedAtMs}" }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val attempts = job.attempts + 1
            if (attempts >= MAX_ATTEMPTS || (e is WeatherLookupException && attempts >= 3)) {
                log.w(e) { "Giving up on late weather for ${job.target.uuid} after $attempts attempts" }
                store.removeWeather(job.target)
            } else {
                val wait = BACKOFF_MS[minOf(attempts, BACKOFF_MS.size) - 1]
                log.w(e) { "Late weather for ${job.target.uuid} failed (attempt $attempts); retrying in ${wait / 60_000} min" }
                store.weatherAttemptFailed(job, clock() + wait, e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private companion object {
        const val RECHECK_MS = 15 * 60 * 1000L
        const val MAX_ATTEMPTS = 12
        val BACKOFF_MS = longArrayOf(60_000, 5 * 60_000, 30 * 60_000, 2 * 3_600_000, 12 * 3_600_000)
    }
}
