package dev.jarvis.ime

import kotlin.math.sqrt

internal enum class GateResult { WAIT, END, DROP }

internal class UtteranceGate(
    private val rate: Int,
    calibrationMs: Int = 0,
) {
    companion object {
        const val DEFAULT_CALIBRATION_MS = 200
        private const val MIN_START_RMS = 350.0
        private const val MAX_NOISE_FLOOR_RMS = 1600.0
        private const val START_MULTIPLIER = 2.0
        private const val CONTINUE_MULTIPLIER = 1.45
        private const val FLOOR_UP_ALPHA = 0.12
        private const val FLOOR_DOWN_ALPHA = 0.35
    }

    private val preRoll = ShortArray(rate * 300 / 1000)
    private val calibrationTarget = rate * calibrationMs.coerceAtLeast(0) / 1000
    private var calibratedSamples = 0
    private var calibrationMinRms = Double.POSITIVE_INFINITY
    private var floorRms = 0.0
    private var nextSample = 0
    private var retained = 0
    private var voiced = 0
    private var quiet = 0
    var started = false
        private set
    val hasSpeech get() = voiced >= rate * 120 / 1000
    val noiseFloorRms get() = floorRms.toInt()
    val startThresholdRms get() = startThreshold().toInt()
    val continueThresholdRms get() = continueThreshold().toInt()

    // The same path fills the local playback clip and the WAV used for recognition.
    fun record(samples: ShortArray, count: Int, capture: PcmCapture): GateResult {
        val read = count.coerceIn(0, samples.size)
        if (read == 0) return GateResult.WAIT
        val wasStarted = started
        val result = accept(samples, read)
        if (started) {
            if (!wasStarted) {
                val first = (nextSample - retained + preRoll.size) % preRoll.size
                val head = minOf(retained, preRoll.size - first)
                capture.add(preRoll, head, first)
                capture.add(preRoll, retained - head)
                clearPreRoll()
            }
            capture.add(samples, read)
        } else {
            // Retain only the newest 300 ms, including when a read crosses the ring boundary.
            val length = minOf(read, preRoll.size)
            val skip = read - length
            val head = minOf(length, preRoll.size - nextSample)
            samples.copyInto(preRoll, nextSample, skip, skip + head)
            samples.copyInto(preRoll, 0, skip + head, read)
            nextSample = (nextSample + length) % preRoll.size
            retained = minOf(retained + length, preRoll.size)
        }
        return result
    }

    fun clearPreRoll() {
        preRoll.fill(0)
        nextSample = 0
        retained = 0
    }

    private fun startThreshold(): Double =
        maxOf(MIN_START_RMS, floorRms * START_MULTIPLIER)

    private fun continueThreshold(): Double =
        maxOf(MIN_START_RMS, floorRms * CONTINUE_MULTIPLIER)

    private fun accept(samples: ShortArray, count: Int): GateResult {
        var energy = 0L
        for (i in 0 until count) energy += samples[i].toLong() * samples[i]
        val rms = sqrt(energy.toDouble() / count)
        if (calibratedSamples < calibrationTarget) {
            calibrationMinRms = minOf(calibrationMinRms, rms)
            calibratedSamples += count
            if (calibratedSamples >= calibrationTarget) {
                floorRms = calibrationMinRms.coerceIn(0.0, MAX_NOISE_FLOOR_RMS)
            }
            return GateResult.WAIT
        }
        val threshold = if (started) continueThreshold() else startThreshold()
        if (rms >= threshold) {
            started = true
            voiced += count
            quiet = 0
        } else if (started) {
            quiet += count
            if (quiet >= rate) return if (hasSpeech) GateResult.END else GateResult.DROP
        } else {
            val alpha = if (rms < floorRms) FLOOR_DOWN_ALPHA else FLOOR_UP_ALPHA
            floorRms = (floorRms * (1.0 - alpha) + rms * alpha).coerceIn(0.0, MAX_NOISE_FLOOR_RMS)
        }
        return GateResult.WAIT
    }
}

internal class GuidedSession(private val startedAt: Long, val maxClips: Int = 8) {
    var clips = 0
        private set
    val remainingClips get() = (maxClips - clips).coerceAtLeast(0)
    private var listeningAt = startedAt
    fun beginListening(now: Long) { listeningAt = now }
    fun expired(now: Long) = now - startedAt >= 120_000
    fun idle(now: Long) = now - listeningAt >= 30_000
    fun canSend(now: Long) = !expired(now) && clips < maxClips
    fun reserve(now: Long): Boolean {
        if (!canSend(now)) return false
        clips++
        return true
    }
}

