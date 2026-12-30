package me.phie.tawc.saya

import android.media.MediaCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

class AccessUnitsTest {
    private fun AccessUnits.unit(bytes: ByteArray, flags: Int) = take(ByteBuffer.wrap(bytes), flags).let { out.copyOf(it) }

    @Test
    fun keyFramesCarryTheConfig() {
        val u = AccessUnits()
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 1, 0, 0, 0, 1, 0x68, 2)
        assertEquals(0, u.take(ByteBuffer.wrap(sps), MediaCodec.BUFFER_FLAG_CODEC_CONFIG))
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 9, 9)
        assertArrayEquals(sps + idr, u.unit(idr, MediaCodec.BUFFER_FLAG_KEY_FRAME))
        val p = byteArrayOf(0, 0, 0, 1, 0x41, 7)
        assertArrayEquals(p, u.unit(p, 0))
        // The buffer only grows; a later, smaller key frame is still whole.
        val idr2 = byteArrayOf(0, 0, 0, 1, 0x65)
        assertArrayEquals(sps + idr2, u.unit(idr2, MediaCodec.BUFFER_FLAG_KEY_FRAME))
    }

    @Test
    fun readsFromTheBuffersPosition() {
        val u = AccessUnits()
        val b = ByteBuffer.wrap(byteArrayOf(5, 5, 1, 2, 3, 5)).apply { position(2).limit(5) }
        assertEquals(3, u.take(b, 0))
        assertArrayEquals(byteArrayOf(1, 2, 3), u.out.copyOf(3))
    }
}

class SampleClockTest {
    @Test
    fun packetsFollowEachOtherAndStartOverAfterAPause() {
        val c = SampleClock(48_000)
        assertEquals(1_000_000L, c.next(1_000_000, 480))
        // Came early or a bit late: right after the last, 10 ms on.
        assertEquals(1_010_000L, c.next(1_005_000, 480))
        assertEquals(1_020_000L, c.next(1_050_000, 480))
        // A pause longer than 100 ms: the present.
        assertEquals(2_000_000L, c.next(2_000_000, 480))
    }
}
