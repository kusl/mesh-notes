package com.github.kusl.meshnotes.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LoggingTest {

    @After
    fun tearDown() {
        Logs.uninstallAll()
        Logs.minLevel = LogLevel.DEBUG
    }

    @Test
    fun `messages below the level are never built`() {
        val lines = mutableListOf<String>()
        Logs.install { level, tag, message, _ -> lines += "${level.letter}/$tag $message" }
        Logs.minLevel = LogLevel.INFO
        val log = Logger("Test")
        var built = 0
        log.d { built++; "debug" }
        log.i { built++; "info" }
        log.e(IllegalStateException("boom")) { "error" }
        assertEquals(1, built)
        assertEquals(listOf("I/Test info", "E/Test error"), lines)
    }

    @Test
    fun `with no sink nothing is built`() {
        var built = false
        Logger("Quiet").e { built = true; "x" }
        assertTrue(!built)
    }

    @Test
    fun `recent logs keep the newest lines`() {
        val recent = RecentLogs(capacity = 3)
        Logs.install(recent)
        val log = Logger("Ring")
        for (i in 1..5) log.i { "line $i" }
        log.w(RuntimeException("why")) { "warned" }
        val lines = recent.snapshot()
        assertEquals(3, lines.size)
        assertTrue(lines[0].endsWith("I Ring: line 4"))
        assertTrue(lines[2].endsWith("W Ring: warned (RuntimeException: why)"))
    }

    @Test
    fun `a broken sink doesn't break logging`() {
        val lines = mutableListOf<String>()
        Logs.install { _, _, _, _ -> error("broken") }
        Logs.install { _, _, message, _ -> lines += message }
        Logger("T").i { "still here" }
        assertEquals(listOf("still here"), lines)
    }
}
