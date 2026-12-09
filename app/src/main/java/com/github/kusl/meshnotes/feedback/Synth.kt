package com.github.kusl.meshnotes.feedback

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** The app's sound effects. [volume] is relative; the phone's media volume sets the level. */
enum class Sfx(val volume: Float) {
    POSTED(0.9f),
    PEER(0.7f),
    SYNCED(0.6f),
    ERROR(0.6f),
    TAP(0.4f),
}

/**
 * A small additive synthesiser that makes every sound the app plays, so the APK carries no
 * audio files. Pure Kotlin, 16-bit mono PCM at [RATE] Hz, deterministic.
 */
object Synth {
    const val RATE = 22_050

    fun render(sfx: Sfx): ShortArray = when (sfx) {
        // A bright arpeggio up a major chord: the note is out.
        Sfx.POSTED -> arpeggio(doubleArrayOf(587.33, 739.99, 880.0, 1174.66), step = 0.07, ring = 0.5)
        // Two quick rising pings: someone is nearby.
        Sfx.PEER -> arpeggio(doubleArrayOf(987.77, 1318.51), step = 0.09, ring = 0.35)
        // A soft falling-then-resolving chime: records exchanged.
        Sfx.SYNCED -> arpeggio(doubleArrayOf(1046.5, 783.99, 1046.5), step = 0.06, ring = 0.3)
        Sfx.ERROR -> buzz()
        Sfx.TAP -> click()
    }

    private fun buzz(): ShortArray = samples(0.24) { t ->
        val on = if (t < 0.09 || t in 0.13..0.22) 1.0 else 0.0
        val tone = sin(2 * PI * 155 * t) + 0.4 * sin(2 * PI * 310 * t)
        tone * on * 0.4
    }

    private fun click(): ShortArray = samples(0.04) { t ->
        (sin(2 * PI * 1_800 * t) * 0.6 + sin(2 * PI * 600 * t) * 0.4) * exp(-t * 120)
    }

    private fun arpeggio(notes: DoubleArray, step: Double, ring: Double): ShortArray =
        samples(step * notes.size + ring) { t ->
            var v = 0.0
            notes.forEachIndexed { k, f ->
                val start = k * step
                if (t >= start) v += bell(f, t - start) * exp(-(t - start) * 6)
            }
            v / 2.0
        }

    /** A bell-like tone: the fundamental plus the slightly sharp partials real bells have. */
    private fun bell(freq: Double, t: Double): Double =
        sin(2 * PI * freq * t) + 0.45 * sin(2 * PI * freq * 2.01 * t) * exp(-t * 4) + 0.2 * sin(2 * PI * freq * 3.02 * t) * exp(-t * 8)

    private inline fun samples(seconds: Double, crossinline wave: (Double) -> Double): ShortArray {
        val n = (RATE * seconds).toInt()
        val fadeOut = (RATE * 0.004).toInt() // Avoids a click where the sound ends.
        return ShortArray(n) { i ->
            val t = i.toDouble() / RATE
            var v = wave(t)
            if (i > n - fadeOut) v *= (n - i).toDouble() / fadeOut
            (v.coerceIn(-1.0, 1.0) * 0.92 * Short.MAX_VALUE).toInt().toShort()
        }
    }

    /** 16-bit mono PCM WAV. */
    fun wav(samples: ShortArray): ByteArray {
        val data = samples.size * 2
        val buf = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray())
        buf.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
        buf.put("data".toByteArray()).putInt(data)
        for (s in samples) buf.putShort(s)
        return buf.array()
    }
}
