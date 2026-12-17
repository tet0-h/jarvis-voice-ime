package dev.jarvis.ime
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test
class PcmCaptureTest {
    @Test fun wavHasCanonicalMonoPcmHeaderAndSamples() {
        val capture = PcmCapture(16000, 8)
        capture.add(shortArrayOf(123, -32768, 42), 2)
        val wav = capture.wav()
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals(40, b.getInt(4))
        assertEquals("WAVEfmt ", String(wav, 8, 8))
        assertEquals(16000, b.getInt(24))
        assertEquals(1, b.getShort(22).toInt())
        assertEquals("data", String(wav, 36, 4))
        assertEquals(4, b.getInt(40))
        assertEquals(-32768, b.getShort(46).toInt())
        assertEquals(32768, capture.peak)
        capture.clear()
        assertFalse(capture.hasSignal)
    }
    @Test fun playbackUsesOnlyTheSameSamplesAsTheWav() {
        val capture = PcmCapture(16000, 8)
        capture.add(shortArrayOf(-1234, 0, 4321, 999), 3)
        val playback = capture.playbackSamples()
        val encoded = ByteBuffer.wrap(capture.wav()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(3, playback.size)
        assertArrayEquals(shortArrayOf(-1234, 0, 4321), playback)
        assertArrayEquals(ShortArray(3) { encoded.getShort(44 + it * 2) }, playback)
        capture.clear()
        assertEquals(0, capture.playbackSamples().size)
        assertArrayEquals(shortArrayOf(-1234, 0, 4321), playback)
    }
    @Test fun captureStopsGrowingAtTheConfiguredLimit() {
        val capture = PcmCapture(16000, 1)
        capture.add(ShortArray(17000) { 5 }, 17000)
        capture.add(shortArrayOf(9), 1)
        assertEquals(16000, capture.size)
        assertEquals(5, capture.peak)
        assertFalse(PcmCapture(16000, 1).hasSignal)
    }
}
