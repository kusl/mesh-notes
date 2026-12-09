package com.github.kusl.meshnotes.core

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs

class WeatherLookupException(message: String) : Exception(message)

/**
 * Open-Meteo lookups for the hour a note was written, never "now": a note posted offline gets
 * the weather of its own creation hour when the phone is next online.
 *
 * Notes from the last 92 days use the forecast API with `past_days` (it keeps 92 days of past
 * hourly data); older ones use the archive API for that date. Times are requested as Unix
 * seconds in UTC, and the hour nearest the note's UUIDv7 timestamp is chosen.
 */
object OpenMeteo {
    const val FORECAST_URL = "https://api.open-meteo.com/v1/forecast"
    const val ARCHIVE_URL = "https://archive-api.open-meteo.com/v1/archive"
    const val SOURCE_FORECAST = "open-meteo-forecast"
    const val SOURCE_ARCHIVE = "open-meteo-archive"
    const val FORECAST_PAST_DAYS = 92

    /** The matched hour must be this close to the note, or there is no answer. */
    private const val MAX_DISTANCE_MS = 90 * 60 * 1000L

    val HOURLY = listOf(
        "temperature_2m", "apparent_temperature", "relative_humidity_2m", "pressure_msl", "precipitation",
        "cloud_cover", "wind_speed_10m", "wind_direction_10m", "weather_code",
    )

    data class Request(val url: String, val source: String)

    fun request(latitude: Double, longitude: Double, atMs: Long, nowMs: Long): Request {
        val noteDay = utcDate(atMs)
        val today = utcDate(nowMs)
        val daysAgo = ChronoUnit.DAYS.between(noteDay, today)
        val common = "latitude=${coordinate(latitude)}&longitude=${coordinate(longitude)}" +
            "&hourly=${HOURLY.joinToString(",")}&timezone=GMT&timeformat=unixtime"
        return if (daysAgo < FORECAST_PAST_DAYS) {
            // One extra past day covers a note just after midnight UTC whose nearest hour is yesterday's.
            val pastDays = (daysAgo + 1).coerceIn(1, FORECAST_PAST_DAYS.toLong())
            Request("$FORECAST_URL?$common&past_days=$pastDays&forecast_days=1", SOURCE_FORECAST)
        } else {
            val from = utcDate(atMs - 3_600_000)
            val to = utcDate(atMs + 3_600_000)
            Request("$ARCHIVE_URL?$common&start_date=$from&end_date=$to", SOURCE_ARCHIVE)
        }
    }

    // LocalDate.ofInstant is Java 9; this form works on Android 8.0's java.time.
    private fun utcDate(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atOffset(ZoneOffset.UTC).toLocalDate()

    private fun coordinate(value: Double) = String.format(Locale.ROOT, "%.4f", value)

    /** Picks the hour nearest [atMs] from an Open-Meteo hourly response. */
    fun parse(json: String, atMs: Long, fetchedAtMs: Long, source: String): WeatherReading {
        val root = try {
            MiniJson.parse(json) as? Map<*, *>
        } catch (e: IllegalArgumentException) {
            throw WeatherLookupException("Unreadable response: ${e.message}")
        } ?: throw WeatherLookupException("Unexpected response")
        if (root["error"] == true) throw WeatherLookupException("Open-Meteo: ${root["reason"] ?: "error"}")
        val hourly = root["hourly"] as? Map<*, *> ?: throw WeatherLookupException("No hourly data")
        val times = (hourly["time"] as? List<*>)?.map { (it as? Number)?.toLong() } ?: throw WeatherLookupException("No times")

        fun column(name: String): List<Double?> = (hourly[name] as? List<*>)?.map { (it as? Number)?.toDouble()?.takeIf(Double::isFinite) }
            ?: List(times.size) { null }

        val columns = HOURLY.associateWith(::column)
        val best = times.indices
            .filter { i -> times[i] != null && columns.values.any { it.getOrNull(i) != null } }
            .minByOrNull { abs(times[it]!! * 1000 - atMs) }
            ?: throw WeatherLookupException("No weather data for that time")
        val observedAtMs = times[best]!! * 1000
        if (abs(observedAtMs - atMs) > MAX_DISTANCE_MS) throw WeatherLookupException("No weather data near that time")

        fun v(name: String) = columns.getValue(name).getOrNull(best)
        return WeatherReading(
            status = CaptureStatus.CAPTURED,
            observedAtMs = observedAtMs,
            fetchedAtMs = fetchedAtMs,
            temperatureC = v("temperature_2m"),
            apparentTemperatureC = v("apparent_temperature"),
            relativeHumidityPct = v("relative_humidity_2m"),
            pressureHpa = v("pressure_msl"),
            precipitationMm = v("precipitation"),
            cloudCoverPct = v("cloud_cover"),
            windSpeedKmh = v("wind_speed_10m"),
            windDirectionDeg = v("wind_direction_10m"),
            weatherCode = v("weather_code")?.toInt()?.takeIf { it >= 0 },
            source = source,
        )
    }

    /** WMO weather interpretation codes, as Open-Meteo documents them. */
    fun describe(code: Int?): String = when (code) {
        null -> "Weather"
        0 -> "Clear sky"
        1 -> "Mainly clear"
        2 -> "Partly cloudy"
        3 -> "Overcast"
        45, 48 -> "Fog"
        51, 53, 55 -> "Drizzle"
        56, 57 -> "Freezing drizzle"
        61, 63, 65 -> "Rain"
        66, 67 -> "Freezing rain"
        71, 73, 75 -> "Snow"
        77 -> "Snow grains"
        80, 81, 82 -> "Rain showers"
        85, 86 -> "Snow showers"
        95 -> "Thunderstorm"
        96, 99 -> "Thunderstorm with hail"
        else -> "Weather code $code"
    }

    /** "12.3 °C, Partly cloudy" for the feed. */
    fun summary(weather: WeatherReading): String? {
        if (!weather.captured) return null
        val temp = weather.temperatureC?.let { String.format(Locale.getDefault(), "%.1f °C", it) }
        return listOfNotNull(temp, describe(weather.weatherCode).takeIf { weather.weatherCode != null }).joinToString(", ").ifEmpty { "Weather" }
    }
}

/** A small strict JSON reader, enough for Open-Meteo: objects become maps, numbers doubles. */
object MiniJson {
    fun parse(text: String): Any? {
        val p = Parser(text)
        val value = p.value(0)
        p.skipWhitespace()
        require(p.i == text.length) { "Trailing characters at ${p.i}" }
        return value
    }

    private class Parser(val s: String) {
        var i = 0

        fun skipWhitespace() {
            while (i < s.length && s[i] in " \t\r\n") i++
        }

        fun value(depth: Int): Any? {
            require(depth < 64) { "Nested too deeply" }
            skipWhitespace()
            require(i < s.length) { "Unexpected end" }
            return when (val c = s[i]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c.isDigit()) num() else throw IllegalArgumentException("Unexpected '$c' at $i")
            }
        }

        private fun literal(word: String, v: Any?): Any? {
            require(s.startsWith(word, i)) { "Bad literal at $i" }
            i += word.length
            return v
        }

        private fun obj(depth: Int): Map<String, Any?> {
            i++
            val out = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (i < s.length && s[i] == '}') {
                i++
                return out
            }
            while (true) {
                skipWhitespace()
                require(i < s.length && s[i] == '"') { "Expected a key at $i" }
                val key = str()
                skipWhitespace()
                require(i < s.length && s[i] == ':') { "Expected ':' at $i" }
                i++
                out[key] = value(depth + 1)
                skipWhitespace()
                require(i < s.length) { "Unexpected end" }
                when (s[i++]) {
                    ',' -> continue
                    '}' -> return out
                    else -> throw IllegalArgumentException("Expected ',' or '}' at ${i - 1}")
                }
            }
        }

        private fun arr(depth: Int): List<Any?> {
            i++
            val out = ArrayList<Any?>()
            skipWhitespace()
            if (i < s.length && s[i] == ']') {
                i++
                return out
            }
            while (true) {
                out += value(depth + 1)
                skipWhitespace()
                require(i < s.length) { "Unexpected end" }
                when (s[i++]) {
                    ',' -> continue
                    ']' -> return out
                    else -> throw IllegalArgumentException("Expected ',' or ']' at ${i - 1}")
                }
            }
        }

        private fun str(): String {
            i++
            val sb = StringBuilder()
            while (true) {
                require(i < s.length) { "Unterminated string" }
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        require(i < s.length) { "Unterminated escape" }
                        when (val e = s[i++]) {
                            '"', '\\', '/' -> sb.append(e)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                require(i + 4 <= s.length) { "Bad unicode escape" }
                                sb.append(s.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> throw IllegalArgumentException("Bad escape \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun num(): Double {
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            return s.substring(start, i).toDoubleOrNull() ?: throw IllegalArgumentException("Bad number at $start")
        }
    }
}
