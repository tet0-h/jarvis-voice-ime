package dev.jarvis.ime

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

internal class PcmCapture(private val rate: Int, seconds: Int) {
    private val data = ShortArray(rate * seconds)
    var size = 0
        private set
    var peak = 0
        private set
    val hasSignal get() = peak > 0
    fun add(chunk: ShortArray, count: Int) {
        val taken = minOf(count.coerceIn(0, chunk.size), data.size - size)
        chunk.copyInto(data, size, 0, taken)
        for (i in 0 until taken) peak = maxOf(peak, abs(chunk[i].toInt()))
        size += taken
    }
    fun wav(): ByteArray = ByteBuffer.allocate(44 + size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray(Charsets.US_ASCII)); putInt(36 + size * 2)
        put("WAVEfmt ".toByteArray(Charsets.US_ASCII)); putInt(16)
        putShort(1); putShort(1); putInt(rate); putInt(rate * 2); putShort(2); putShort(16)
        put("data".toByteArray(Charsets.US_ASCII)); putInt(size * 2)
        for (i in 0 until size) putShort(data[i])
    }.array()
    fun clear() { data.fill(0); size = 0; peak = 0 }
}

