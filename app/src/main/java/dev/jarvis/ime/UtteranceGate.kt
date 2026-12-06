package dev.jarvis.ime

internal enum class GateResult { WAIT, END, DROP }

internal class UtteranceGate(private val rate: Int) {
    private var voiced = 0
    private var quiet = 0
    var started = false
        private set
    val hasSpeech get() = voiced >= rate * 120 / 1000

    fun accept(samples: ShortArray, count: Int): GateResult {
        if (count <= 0) return GateResult.WAIT
        var energy = 0L
        for (i in 0 until count) energy += samples[i].toLong() * samples[i]
        if (energy >= 350L * 350 * count) {
            started = true
            voiced += count
            quiet = 0
        } else if (started) {
            quiet += count
            if (quiet >= rate * 650 / 1000) return if (hasSpeech) GateResult.END else GateResult.DROP
        }
        return GateResult.WAIT
    }
}

internal class GuidedSession(private val startedAt: Long) {
    var clips = 0
        private set
    private var listeningAt = startedAt
    fun beginListening(now: Long) { listeningAt = now }
    fun expired(now: Long) = now - startedAt >= 120_000
    fun idle(now: Long) = now - listeningAt >= 30_000
    fun canSend(now: Long) = !expired(now) && clips < 8
    fun reserve(now: Long): Boolean {
        if (!canSend(now)) return false
        clips++
        return true
    }
}
