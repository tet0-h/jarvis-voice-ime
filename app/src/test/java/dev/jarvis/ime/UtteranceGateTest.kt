package dev.jarvis.ime

import org.junit.Assert.*
import org.junit.Test

class UtteranceGateTest {
    private val quiet = ShortArray(320)
    private val speech = ShortArray(320) { if (it % 2 == 0) 1800 else -1800 }

    @Test fun silenceDoesNotStartOrTrigger() {
        val gate = UtteranceGate(16000)
        repeat(100) { assertEquals(GateResult.WAIT, gate.accept(quiet, quiet.size)) }
        assertFalse(gate.started)
    }

    @Test fun shortSpikeDropsRatherThanUploading() {
        val gate = UtteranceGate(16000)
        gate.accept(speech, speech.size)
        repeat(32) { assertEquals(GateResult.WAIT, gate.accept(quiet, quiet.size)) }
        assertEquals(GateResult.DROP, gate.accept(quiet, quiet.size))
        assertFalse(gate.hasSpeech)
    }

    @Test fun resumesInsideBriefSilenceAndEndsOnlyAfterThreshold() {
        val gate = UtteranceGate(16000)
        repeat(6) { gate.accept(speech, speech.size) }
        repeat(25) { assertEquals(GateResult.WAIT, gate.accept(quiet, quiet.size)) }
        assertEquals(GateResult.WAIT, gate.accept(speech, speech.size))
        repeat(32) { assertEquals(GateResult.WAIT, gate.accept(quiet, quiet.size)) }
        assertEquals(GateResult.END, gate.accept(quiet, quiet.size))
    }

    @Test fun neverExceedsSessionDeadlineOrClipLimit() {
        val s = GuidedSession(100)
        assertFalse(s.idle(30_099))
        assertTrue(s.idle(30_100))
        s.beginListening(30_100)
        assertFalse(s.idle(30_101))
        repeat(8) { assertTrue(s.reserve(30_101)) }
        assertFalse(s.reserve(30_101))
        val t = GuidedSession(100)
        assertTrue(t.reserve(120_099))
        assertFalse(t.reserve(120_100))
    }
}
