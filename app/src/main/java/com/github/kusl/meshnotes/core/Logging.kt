package com.github.kusl.meshnotes.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/** Log levels, with Android's `android.util.Log` priorities. */
enum class LogLevel(val priority: Int, val letter: Char) {
    VERBOSE(2, 'V'),
    DEBUG(3, 'D'),
    INFO(4, 'I'),
    WARN(5, 'W'),
    ERROR(6, 'E'),
}

/** Where log lines go: logcat on a phone, the in-app recent log, or nowhere in tests. */
fun interface LogSink {
    fun write(level: LogLevel, tag: String, message: String, error: Throwable?)
}

/**
 * The app's logging switchboard. Lines go to logcat and to [RecentLogs], which Settings can show,
 * copy and export for a bug report. Logging is deliberately thorough: this is not a privacy-focused app.
 *
 * Debug builds log from [LogLevel.DEBUG] up, release builds from [LogLevel.INFO] up. Messages are
 * lambdas, so a message below the threshold is never even built.
 */
object Logs {
    @Volatile
    var minLevel: LogLevel = LogLevel.DEBUG

    private val sinks = CopyOnWriteArrayList<LogSink>()

    fun install(sink: LogSink) {
        sinks += sink
    }

    fun uninstallAll() = sinks.clear()

    fun isLoggable(level: LogLevel): Boolean = level >= minLevel && sinks.isNotEmpty()

    fun write(level: LogLevel, tag: String, message: String, error: Throwable?) {
        for (sink in sinks) {
            try {
                sink.write(level, tag, message, error)
            } catch (_: Exception) {
                // A broken sink must never take the app down with it.
            }
        }
    }
}

/**
 * A tagged logger. Create one per class: `private val log = Logger("NoteStore")`, then
 * `log.d { "Loaded $n notes" }` or `log.e(e) { "Could not save" }`.
 */
class Logger(val tag: String) {
    inline fun v(message: () -> String) = at(LogLevel.VERBOSE, null, message)
    inline fun d(message: () -> String) = at(LogLevel.DEBUG, null, message)
    inline fun i(message: () -> String) = at(LogLevel.INFO, null, message)
    inline fun w(error: Throwable? = null, message: () -> String) = at(LogLevel.WARN, error, message)
    inline fun e(error: Throwable? = null, message: () -> String) = at(LogLevel.ERROR, error, message)

    inline fun at(level: LogLevel, error: Throwable?, message: () -> String) {
        if (Logs.isLoggable(level)) Logs.write(level, tag, message(), error)
    }
}

/** The last [capacity] log lines, in memory only, for Settings → Recent log. */
class RecentLogs(private val capacity: Int = 400) : LogSink {
    private val lines = ArrayDeque<String>(capacity)
    private val time = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS", Locale.ROOT).withZone(ZoneId.systemDefault())

    override fun write(level: LogLevel, tag: String, message: String, error: Throwable?) {
        val line = buildString {
            append(time.format(Instant.now())).append(' ').append(level.letter).append(' ').append(tag).append(": ").append(message)
            if (error != null) append(" (").append(error.javaClass.simpleName).append(": ").append(error.message).append(')')
        }
        synchronized(lines) {
            if (lines.size == capacity) lines.removeFirst()
            lines.addLast(line)
        }
    }

    fun snapshot(): List<String> = synchronized(lines) { lines.toList() }
}
