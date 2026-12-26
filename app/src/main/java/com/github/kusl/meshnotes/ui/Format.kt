package com.github.kusl.meshnotes.ui

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** Dates and numbers for people, in the phone's language and time zone. */
object Format {
    private val zone: ZoneId get() = ZoneId.systemDefault()
    private val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
    private val dateTime = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
    private val full = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)

    /** "14:03" today, otherwise "8 Dec 2026, 14:03". */
    fun short(millis: Long): String {
        val at = Instant.ofEpochMilli(millis).atZone(zone)
        return if (at.toLocalDate() == LocalDate.now(zone)) at.format(time) else at.format(dateTime)
    }

    /** "8 Dec 2026, 14:03:22 (Europe/Berlin)". */
    fun full(millis: Long): String = "${Instant.ofEpochMilli(millis).atZone(zone).format(full)} (${zone.id})"

    /** ISO 8601 in UTC, as stored. */
    fun utc(millis: Long): String = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(millis))

    /** "3 min ago", "2 h ago", "5 d ago". */
    fun ago(millis: Long, now: Long = System.currentTimeMillis()): String {
        val s = ((now - millis) / 1000).coerceAtLeast(0)
        return when {
            s < 45 -> "just now"
            s < 3_600 -> "${(s + 30) / 60} min ago"
            s < 86_400 -> "${s / 3_600} h ago"
            else -> "${s / 86_400} d ago"
        }
    }

    fun until(millis: Long, now: Long = System.currentTimeMillis()): String {
        val s = (millis - now) / 1000
        return when {
            s < 45 -> "in a moment"
            s < 3_600 -> "in ${(s + 30) / 60} min"
            else -> "in ${(s + 1_800) / 3_600} h"
        }
    }

    fun number(value: Double, decimals: Int = 2): String = String.format(Locale.getDefault(), "%.${decimals}f", value)

    fun coordinates(latitude: Double, longitude: Double): String = String.format(Locale.ROOT, "%.5f, %.5f", latitude, longitude)

    fun bytes(n: Int): String = when {
        n < 1_000 -> "$n bytes"
        n < 1_000_000 -> String.format(Locale.getDefault(), "%.1f KB", n / 1_000.0)
        else -> String.format(Locale.getDefault(), "%.1f MB", n / 1_000_000.0)
    }
}
