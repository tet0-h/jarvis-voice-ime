package dev.jarvis.ime

internal enum class GateResult { WAIT, END, DROP }

internal class UtteranceGate(private val rate: Int) {
    private val preRoll = ShortArray(rate * 300 / 1000)
    private var nextSample = 0
    private var retained = 0
    private var voiced = 0
    private var quiet = 0
    var started = false
        private set
    val hasSpeech get() = voiced >= rate * 120 / 1000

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

    private fun accept(samples: ShortArray, count: Int): GateResult {
        var energy = 0L
        for (i in 0 until count) energy += samples[i].toLong() * samples[i]
        if (energy >= 350L * 350 * count) {
            started = true
            voiced += count
            quiet = 0
        } else if (started) {
            quiet += count
            if (quiet >= rate) return if (hasSpeech) GateResult.END else GateResult.DROP
        }
        return GateResult.WAIT
    }
}

internal class GuidedSession(private val startedAt: Long, private val maxClips: Int = 8) {
    var clips = 0
        private set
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
