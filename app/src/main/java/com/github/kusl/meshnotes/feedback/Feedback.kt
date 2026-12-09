package com.github.kusl.meshnotes.feedback

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.annotation.RequiresApi
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.data.Settings
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Plays the synthesised effects through a [SoundPool] with game/sonification attributes. The
 * stream follows the phone's media volume, mute and headphones; the app never touches ringer or
 * Do Not Disturb modes. WAV files are written to the cache on first launch, versioned by name.
 */
class SoundEngine(private val context: Context, scope: CoroutineScope) {
    private val log = Logger("Sound")
    private val ids = ConcurrentHashMap<Sfx, Int>()
    private val loaded = ConcurrentHashMap.newKeySet<Int>()

    @Volatile
    private var pool: SoundPool? = null

    init {
        scope.launch(Dispatchers.IO) {
            try {
                val p = SoundPool.Builder()
                    .setMaxStreams(4)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build(),
                    )
                    .build()
                p.setOnLoadCompleteListener { _, id, status -> if (status == 0) loaded += id }
                for (sfx in Sfx.entries) ids[sfx] = p.load(file(sfx).path, 1)
                pool = p
                log.d { "Sounds ready" }
            } catch (e: Exception) {
                log.e(e) { "Sounds are unavailable" }
            }
        }
    }

    fun play(sfx: Sfx) {
        val p = pool ?: return
        val id = ids[sfx] ?: return
        if (id !in loaded) return
        p.play(id, sfx.volume, sfx.volume, 1, 0, 1f)
    }

    private fun file(sfx: Sfx): File {
        val file = File(context.cacheDir, "sfx-$VERSION-${sfx.name.lowercase()}.wav")
        if (!file.isFile || file.length() <= 44) file.writeBytes(Synth.wav(Synth.render(sfx)))
        return file
    }

    private companion object {
        /** Bump when any sound in [Synth] changes. */
        const val VERSION = 1
    }
}

/**
 * Haptics with the richest effects the phone supports: composed primitives (Android 12+, when
 * the motor supports them), then predefined effects (Android 10+), then plain timed pulses.
 */
class Haptics(context: Context) {
    private val log = Logger("Haptics")

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        context.getSystemService(Vibrator::class.java)
    }

    private val usable: Boolean = vibrator?.hasVibrator() == true
    private val primitives: Boolean = Build.VERSION.SDK_INT >= 31 && usable && supportsPrimitives()

    @RequiresApi(31)
    private fun supportsPrimitives(): Boolean = vibrator!!.areAllPrimitivesSupported(
        VibrationEffect.Composition.PRIMITIVE_CLICK,
        VibrationEffect.Composition.PRIMITIVE_TICK,
        VibrationEffect.Composition.PRIMITIVE_QUICK_RISE,
        VibrationEffect.Composition.PRIMITIVE_THUD,
    )

    fun posted() = vibrate {
        if (Build.VERSION.SDK_INT >= 31 && primitives) {
            compose {
                it.addPrimitive(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, 0.7f)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 1f, 60)
            }
        } else {
            waveform(longArrayOf(0, 30, 60, 50), intArrayOf(0, 160, 0, 255))
        }
    }

    fun peer() = vibrate {
        when {
            Build.VERSION.SDK_INT >= 31 && primitives -> compose {
                it.addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.8f).addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 1f, 80)
            }
            Build.VERSION.SDK_INT >= 29 -> VibrationEffect.createPredefined(VibrationEffect.EFFECT_DOUBLE_CLICK)
            else -> VibrationEffect.createWaveform(longArrayOf(0, 15, 80, 15), -1)
        }
    }

    fun synced() = vibrate {
        when {
            Build.VERSION.SDK_INT >= 31 && primitives -> compose { it.addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.6f) }
            Build.VERSION.SDK_INT >= 29 -> VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
            else -> VibrationEffect.createOneShot(12, 120)
        }
    }

    fun error() = vibrate {
        when {
            Build.VERSION.SDK_INT >= 31 && primitives -> compose {
                it.addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 1f).addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 0.8f, 90)
            }
            else -> waveform(longArrayOf(0, 60, 70, 60), intArrayOf(0, 255, 0, 200))
        }
    }

    fun tap() = vibrate {
        if (Build.VERSION.SDK_INT >= 29) VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK) else VibrationEffect.createOneShot(10, 100)
    }

    @RequiresApi(31)
    private inline fun compose(build: (VibrationEffect.Composition) -> Unit): VibrationEffect =
        VibrationEffect.startComposition().also(build).compose()

    private fun waveform(timings: LongArray, amplitudes: IntArray): VibrationEffect =
        if (vibrator?.hasAmplitudeControl() == true) VibrationEffect.createWaveform(timings, amplitudes, -1) else VibrationEffect.createWaveform(timings, -1)

    private inline fun vibrate(effect: () -> VibrationEffect) {
        if (!usable) return
        try {
            vibrator?.vibrate(effect())
        } catch (e: RuntimeException) {
            log.w(e) { "Vibration failed" }
        }
    }
}

/** Sound and touch for the app's moments, each following its own switch in Settings. */
class Feedback(private val sound: SoundEngine, private val haptics: Haptics, private val settings: () -> Settings) {
    fun posted() = play(Sfx.POSTED) { haptics.posted() }
    fun peerDiscovered() = play(Sfx.PEER) { haptics.peer() }
    fun synced() = play(Sfx.SYNCED) { haptics.synced() }
    fun error() = play(Sfx.ERROR) { haptics.error() }
    fun tap() = play(Sfx.TAP) { haptics.tap() }

    private inline fun play(sfx: Sfx, haptic: () -> Unit) {
        val s = settings()
        if (s.sound) sound.play(sfx)
        if (s.haptics) haptic()
    }
}
