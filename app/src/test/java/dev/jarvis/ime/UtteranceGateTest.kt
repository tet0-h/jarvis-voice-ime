package dev.jarvis.ime

import org.junit.Assert.*
import org.junit.Test

class UtteranceGateTest {
    private val capture = PcmCapture(16000, 8)
    private val quiet = ShortArray(320)
    private val speech = ShortArray(320) { if (it % 2 == 0) 1800 else -1800 }

    @Test fun silenceDoesNotStartOrTrigger() {
        val gate = UtteranceGate(16000)
        repeat(100) { assertEquals(GateResult.WAIT, gate.record(quiet, quiet.size, capture)) }
        assertFalse(gate.started)
        assertEquals(0, capture.size)
    }

    @Test fun shortSpikeDropsRatherThanUploading() {
        val gate = UtteranceGate(16000)
        gate.record(speech, speech.size, capture)
        repeat(49) { assertEquals(GateResult.WAIT, gate.record(quiet, quiet.size, capture)) }
        assertEquals(GateResult.DROP, gate.record(quiet, quiet.size, capture))
        assertFalse(gate.hasSpeech)
    }

    @Test fun resumesInsideBriefSilenceAndEndsOnlyAfterThreshold() {
        val gate = UtteranceGate(16000)
        repeat(6) { gate.record(speech, speech.size, capture) }
        repeat(40) { assertEquals(GateResult.WAIT, gate.record(quiet, quiet.size, capture)) }
        assertEquals(GateResult.WAIT, gate.record(speech, speech.size, capture))
        repeat(49) { assertEquals(GateResult.WAIT, gate.record(quiet, quiet.size, capture)) }
        assertEquals(GateResult.END, gate.record(quiet, quiet.size, capture))
    }

    @Test fun retainsExactlyTheNewest300MsBeforeTheTriggerAtEverySupportedRate() {
        for (rate in listOf(16000, 44100, 48000)) {
            val gate = UtteranceGate(rate)
            val pcm = PcmCapture(rate, 8)
            val old = ShortArray(rate / 4) { 80 }
            val recent = ShortArray(rate / 5) { 120 }
            gate.record(old, old.size, pcm)
            gate.record(recent, recent.size, pcm)
            assertEquals(0, pcm.size)
            gate.record(speech, speech.size, pcm)
            val expected = ShortArray(rate * 300 / 1000 - recent.size) { 80 } + recent + speech
            assertArrayEquals(expected, pcm.playbackSamples())
            val wav = java.nio.ByteBuffer.wrap(pcm.wav()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            assertArrayEquals(expected, ShortArray(expected.size) { wav.getShort(44 + it * 2) })
        }
    }

    @Test fun canFlushPartialPreRollAndEraseItOnStop() {
        val gate = UtteranceGate(16000)
        val softOnset = ShortArray(1600) { 200 }
        gate.record(softOnset, softOnset.size, capture)
        gate.record(speech, speech.size, capture)
        assertArrayEquals(softOnset + speech, capture.playbackSamples())
        val stopped = UtteranceGate(16000)
        capture.clear()
        stopped.record(softOnset, softOnset.size, capture)
        stopped.clearPreRoll()
        stopped.record(speech, speech.size, capture)
        assertArrayEquals(speech, capture.playbackSamples())
    }

    @Test fun preRollCountsTowardTheEightSecondAudioLimit() {
        val gate = UtteranceGate(16000)
        gate.record(ShortArray(6400) { 200 }, 6400, capture)
        repeat(400) { gate.record(speech, speech.size, capture) }
        assertTrue(capture.isFull)
        assertEquals(128000, capture.size)
        assertEquals(44 + 128000 * 2, capture.wav().size)
    }

    @Test fun neverExceedsSessionDeadlineOrClipLimit() {
        val s = GuidedSession(100)
        assertEquals(8, s.maxClips)
        assertEquals(8, s.remainingClips)
        assertFalse(s.idle(30_099))
        assertTrue(s.idle(30_100))
        s.beginListening(30_100)
        assertFalse(s.idle(30_101))
        repeat(8) { assertTrue(s.reserve(30_101)) }
        assertEquals(0, s.remainingClips)
        assertFalse(s.reserve(30_101))
        val t = GuidedSession(100)
        assertTrue(t.reserve(120_099))
        assertFalse(t.reserve(120_100))
    }

    @Test fun steadyKitchenNoiseDoesNotTriggerAfterCalibrationAndSpeechStillEndsCleanly() {
        val gate = UtteranceGate(16000, UtteranceGate.DEFAULT_CALIBRATION_MS)
        val water = ShortArray(320) { if (it % 2 == 0) 700 else -700 }
        val loudVoice = ShortArray(320) { if (it % 2 == 0) 2600 else -2600 }
        repeat(60) { assertEquals(GateResult.WAIT, gate.record(water, water.size, capture)) }
        assertFalse(gate.started)
        assertEquals(0, capture.size)
        assertTrue(gate.noiseFloorRms in 650..750)
        assertTrue(gate.startThresholdRms >= 1300)

        repeat(8) { assertEquals(GateResult.WAIT, gate.record(loudVoice, loudVoice.size, capture)) }
        assertTrue(gate.started)
        assertTrue(gate.hasSpeech)

        repeat(49) { assertEquals(GateResult.WAIT, gate.record(water, water.size, capture)) }
        assertEquals(GateResult.END, gate.record(water, water.size, capture))
    }

    @Test fun shortClankOverSteadyNoiseDropsRatherThanUploading() {
        val gate = UtteranceGate(16000, UtteranceGate.DEFAULT_CALIBRATION_MS)
        val water = ShortArray(320) { if (it % 2 == 0) 700 else -700 }
        val clank = ShortArray(320) { if (it % 2 == 0) 2600 else -2600 }
        repeat(15) { gate.record(water, water.size, capture) }
        assertFalse(gate.started)
        assertEquals(GateResult.WAIT, gate.record(clank, clank.size, capture))
        assertTrue(gate.started)
        repeat(49) { assertEquals(GateResult.WAIT, gate.record(water, water.size, capture)) }
        assertEquals(GateResult.DROP, gate.record(water, water.size, capture))
        assertFalse(gate.hasSpeech)
    }

    @Test fun noiseFloorRecoversWhenRoomBecomesQuietAgain() {
        val gate = UtteranceGate(16000, UtteranceGate.DEFAULT_CALIBRATION_MS)
        val water = ShortArray(320) { if (it % 2 == 0) 700 else -700 }
        val softVoice = ShortArray(320) { if (it % 2 == 0) 600 else -600 }
        repeat(15) { gate.record(water, water.size, capture) }
        assertTrue(gate.startThresholdRms >= 1300)
        repeat(20) { assertEquals(GateResult.WAIT, gate.record(quiet, quiet.size, capture)) }
        assertTrue(gate.noiseFloorRms < 100)
        assertEquals(350, gate.startThresholdRms)
        gate.record(softVoice, softVoice.size, capture)
        assertTrue(gate.started)
    }
}

