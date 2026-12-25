package dev.jarvis.ime

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class SoundCueTest {
    @Test fun synthesizedCuesHaveExpectedLengthsBoundedAmplitudeAndSmoothEdges() {
        val sampleRate = ToneSynthesizer.DEFAULT_SAMPLE_RATE
        for (cue in SoundCue.values()) {
            val pcm = ToneSynthesizer.pcm(cue, sampleRate)
            val expectedSamples = (sampleRate * cue.durationMs / 1000L).toInt()
            assertEquals(expectedSamples, pcm.size)
            val peak = pcm.maxOf { abs(it.toInt()) }
            assertTrue("Cue $cue should be audible", peak in 1000..10000)
            assertEquals("Cue $cue should start silently to avoid clicks", 0, pcm.first().toInt())
            assertEquals("Cue $cue should end silently to avoid clicks", 0, pcm.last().toInt())
        }
    }

    @Test fun preMicCuesWaitPastPlaybackBeforeOpeningMicrophone() {
        assertTrue(SoundCue.READY.micGuardMs > 0)
        assertTrue(SoundCue.READY.micDelayMs > SoundCue.READY.durationMs)
        assertTrue(SoundCue.ERROR.micGuardMs > 0)
        assertTrue(SoundCue.ERROR.micDelayMs > SoundCue.ERROR.durationMs)
        assertEquals(SoundCue.COMMITTED.durationMs, SoundCue.COMMITTED.micDelayMs)
        assertFalse(ToneSynthesizer.pcm(SoundCue.READY).contentEquals(ToneSynthesizer.pcm(SoundCue.ERROR)))
        assertFalse(ToneSynthesizer.pcm(SoundCue.READY).contentEquals(ToneSynthesizer.pcm(SoundCue.COMMITTED)))
    }
}
