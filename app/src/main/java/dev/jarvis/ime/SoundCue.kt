package dev.jarvis.ime

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

internal enum class SoundCue(val durationMs: Long, val micGuardMs: Long) {
    READY(durationMs = 75L, micGuardMs = 120L),
    COMMITTED(durationMs = 165L, micGuardMs = 0L),
    ERROR(durationMs = 130L, micGuardMs = 160L),
    ;

    val micDelayMs: Long get() = durationMs + micGuardMs
}

/** Synthesizes short, original chimes in memory without external assets or recording feedback. */
internal object ToneSynthesizer {
    const val DEFAULT_SAMPLE_RATE = 24_000
    private const val AMPLITUDE = 5600.0
    private const val FADE_MS = 8

    fun pcm(cue: SoundCue, sampleRate: Int = DEFAULT_SAMPLE_RATE): ShortArray = when (cue) {
        SoundCue.READY -> tone(784.0, 75, sampleRate)
        SoundCue.COMMITTED -> concat(
            tone(659.25, 65, sampleRate),
            ShortArray(sampleRate * 15 / 1000),
            tone(987.77, 85, sampleRate),
        )
        SoundCue.ERROR -> tone(329.63, 130, sampleRate)
    }

    private fun tone(frequencyHz: Double, durationMs: Int, sampleRate: Int): ShortArray {
        val count = sampleRate * durationMs / 1000
        val fade = minOf(sampleRate * FADE_MS / 1000, count / 2).coerceAtLeast(1)
        val out = ShortArray(count)
        for (i in 0 until count) {
            val env = when {
                i < fade -> i.toDouble() / fade
                i >= count - fade -> (count - 1 - i).toDouble() / fade
                else -> 1.0
            }
            val wave = sin(2.0 * PI * frequencyHz * i / sampleRate)
            out[i] = (wave * env * AMPLITUDE).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    private fun concat(vararg parts: ShortArray): ShortArray {
        val out = ShortArray(parts.sumOf { it.size })
        var offset = 0
        for (part in parts) {
            part.copyInto(out, offset)
            offset += part.size
        }
        return out
    }
}

internal class SoundCuePlayer {
    private var track: AudioTrack? = null

    fun play(cue: SoundCue): Boolean {
        release()
        val samples = ToneSynthesizer.pcm(cue)
        return try {
            val output = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(ToneSynthesizer.DEFAULT_SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(samples.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            if (output.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING) != samples.size) {
                output.release()
                return false
            }
            track = output
            output.play()
            true
        } catch (_: RuntimeException) {
            release()
            false
        }
    }

    fun release() {
        val active = track
        track = null
        if (active != null) {
            try { active.stop() } catch (_: RuntimeException) { }
            try { active.release() } catch (_: RuntimeException) { }
        }
    }
}
