package me.phie.tawc.saya

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Test

class SayaCameraTest {
    private val w = SayaCamera.WIDTH
    private val h = SayaCamera.HEIGHT

    /** Both layouts Android gives: interleaved (pixel stride 2, V one byte before U) and planar. */
    @Test fun chroma() {
        for (pixelStride in listOf(1, 2)) {
            val rowStride = w / 2 * pixelStride + 16
            val u = ByteArray(rowStride * h / 2)
            val v = ByteArray(rowStride * h / 2)
            for (row in 0 until h / 2) for (col in 0 until w / 2) {
                u[row * rowStride + col * pixelStride] = (row + col).toByte()
                v[row * rowStride + col * pixelStride] = (row - col).toByte()
            }
            val out = ByteArray(w * h * 3 / 2)
            SayaCamera.toNv12Chroma(ByteBuffer.wrap(u), ByteBuffer.wrap(v), rowStride, pixelStride, out)
            for ((row, col) in listOf(0 to 0, 3 to 7, h / 2 - 1 to w / 2 - 1)) {
                val at = w * h + row * w + col * 2
                assertEquals((row + col).toByte(), out[at])
                assertEquals((row - col).toByte(), out[at + 1])
            }
        }
    }
}
