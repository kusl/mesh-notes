package com.github.kusl.meshnotes.feedback

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SynthTest {

    @Test
    fun `every sound renders, is audible, never clips and ends quietly`() {
        for (sfx in Sfx.entries) {
            val samples = Synth.render(sfx)
            assertTrue("$sfx is empty", samples.size > Synth.RATE / 100)
            val peak = samples.maxOf { abs(it.toInt()) }
            assertTrue("$sfx is silent", peak > 2_000)
            assertTrue("$sfx clips", peak < Short.MAX_VALUE)
            assertTrue("$sfx ends with a click", abs(samples.last().toInt()) < 500)
            assertTrue("$sfx is too long for SoundPool", samples.size < Synth.RATE * 3)
        }
    }

    @Test
    fun `wav header is standard 16-bit mono PCM`() {
        val samples = Synth.render(Sfx.POSTED)
        val wav = ByteBuffer.wrap(Synth.wav(samples)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(ByteArray(4).also { wav.get(0, it) }))
        assertEquals("WAVE", String(ByteArray(4).also { wav.get(8, it) }))
        assertEquals(1, wav.getShort(20).toInt())
        assertEquals(1, wav.getShort(22).toInt())
        assertEquals(Synth.RATE, wav.getInt(24))
        assertEquals(16, wav.getShort(34).toInt())
        assertEquals(samples.size * 2, wav.getInt(40))
    }

    @Test
    fun `rendering is deterministic`() {
        for (sfx in Sfx.entries) assertTrue(Synth.render(sfx).contentEquals(Synth.render(sfx)))
    }
}
