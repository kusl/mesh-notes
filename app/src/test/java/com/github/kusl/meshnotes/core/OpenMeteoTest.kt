package com.github.kusl.meshnotes.core

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class OpenMeteoTest {

    private fun ms(iso: String) = Instant.parse(iso).toEpochMilli()

    @Test
    fun `recent notes use the forecast API for their own hour`() {
        val at = ms("2026-12-01T10:20:00Z")
        val now = ms("2026-12-09T08:00:00Z")
        val r = OpenMeteo.request(52.520008, 13.404954, at, now)
        assertEquals(OpenMeteo.SOURCE_FORECAST, r.source)
        assertTrue(r.url, r.url.startsWith("https://api.open-meteo.com/v1/forecast?latitude=52.5200&longitude=13.4050"))
        assertTrue(r.url, r.url.contains("&past_days=9&forecast_days=1"))
        assertTrue(r.url, r.url.contains("hourly=temperature_2m,"))
        assertTrue(r.url, r.url.contains("&timezone=GMT&timeformat=unixtime"))
        assertTrue(OpenMeteo.request(0.0, 0.0, now, now).url.contains("past_days=1&"))
    }

    @Test
    fun `older notes use the archive API on their own date`() {
        val now = ms("2026-12-09T08:00:00Z")
        val edge = ms("2026-09-08T12:00:00Z") // 92 days before
        assertEquals(OpenMeteo.SOURCE_ARCHIVE, OpenMeteo.request(1.0, 2.0, edge, now).source)
        assertEquals(OpenMeteo.SOURCE_FORECAST, OpenMeteo.request(1.0, 2.0, edge + 86_400_000, now).source)
        val r = OpenMeteo.request(-33.8688, 151.2093, ms("2024-03-05T00:20:00Z"), now)
        assertTrue(r.url, r.url.startsWith("https://archive-api.open-meteo.com/v1/archive?latitude=-33.8688&longitude=151.2093"))
        assertTrue(r.url, r.url.contains("&start_date=2024-03-04&end_date=2024-03-05"))
    }

    private val sample = """
        {"latitude":52.52,"longitude":13.41,"utc_offset_seconds":0,
         "hourly_units":{"time":"unixtime","temperature_2m":"°C"},
         "hourly":{
           "time":[1764583200,1764586800,1764590400,1764594000],
           "temperature_2m":[1.5,2.25,null,4.0],
           "apparent_temperature":[-1.0,-0.5,null,1.0],
           "relative_humidity_2m":[90,88,null,80],
           "pressure_msl":[1012.1,1012.4,null,1013.0],
           "precipitation":[0.0,0.2,null,0.0],
           "cloud_cover":[100,75,null,20],
           "wind_speed_10m":[12.3,10.1,null,5.5],
           "wind_direction_10m":[250,245,null,240],
           "weather_code":[3,61,null,1]
         }}
    """.trimIndent()

    @Test
    fun `the nearest hour with data is chosen`() {
        // 2025-12-01T10:20Z: hours are 10:00, 11:00, 12:00 (all null) and 13:00.
        val at = 1_764_584_400_000L
        val w = OpenMeteo.parse(sample, at, fetchedAtMs = 99, source = OpenMeteo.SOURCE_FORECAST)
        assertEquals(CaptureStatus.CAPTURED, w.status)
        assertEquals(1_764_583_200_000L, w.observedAtMs)
        assertEquals(99L, w.fetchedAtMs)
        assertEquals(1.5, w.temperatureC!!, 0.0)
        assertEquals(90.0, w.relativeHumidityPct!!, 0.0)
        assertEquals(3, w.weatherCode)
        assertEquals(OpenMeteo.SOURCE_FORECAST, w.source)
        // Closer to the all-null 12:00 hour: falls back to 11:00 or 13:00, whichever is nearer.
        val w2 = OpenMeteo.parse(sample, 1_764_590_400_000L + 600_000, 1, OpenMeteo.SOURCE_FORECAST)
        assertEquals(1_764_594_000_000L, w2.observedAtMs)
        assertEquals(String.format("%.1f °C", 4.0) + ", Mainly clear", OpenMeteo.summary(w2))
    }

    @Test
    fun `errors and far-off hours are reported`() {
        expect("Open-Meteo: Latitude must be in range") {
            OpenMeteo.parse("""{"error":true,"reason":"Latitude must be in range"}""", 0, 0, "x")
        }
        expect("near that time") { OpenMeteo.parse(sample, 1_764_583_200_000L - 3 * 3_600_000, 0, "x") }
        expect("Unreadable") { OpenMeteo.parse("<html>", 0, 0, "x") }
        expect("No hourly data") { OpenMeteo.parse("{}", 0, 0, "x") }
    }

    @Test
    fun `MiniJson reads what Open-Meteo writes`() {
        val v = MiniJson.parse(""" {"a":[1,-2.5e3,true,false,null,"x\"ü\n"],"b":{}} """) as Map<*, *>
        assertEquals(listOf(1.0, -2500.0, true, false, null, "x\"ü\n"), v["a"])
        assertEquals(emptyMap<String, Any?>(), v["b"])
        for (bad in listOf("{", "[1,]", "{\"a\" 1}", "tru", "1 2", "\"abc")) {
            try {
                MiniJson.parse(bad)
                fail(bad)
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun `weather codes read as words`() {
        assertEquals("Clear sky", OpenMeteo.describe(0))
        assertEquals("Thunderstorm with hail", OpenMeteo.describe(99))
        assertEquals("Weather code 42", OpenMeteo.describe(42))
        assertNull(OpenMeteo.summary(WeatherReading.missing(CaptureStatus.OFFLINE)))
    }

    private fun expect(fragment: String, block: () -> Unit) {
        try {
            block()
            fail("Expected a failure mentioning \"$fragment\"")
        } catch (e: WeatherLookupException) {
            assertTrue(e.message, e.message!!.contains(fragment))
        }
    }
}
