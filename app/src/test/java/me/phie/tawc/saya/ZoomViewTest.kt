package me.phie.tawc.saya

import org.junit.Assert.assertEquals
import org.junit.Test

class ZoomViewTest {
    @Test fun pinchKeepsTheFocusInPlace() {
        val v = ZoomView().scaled(2f, 100f, 50f, 400, 200)
        assertEquals(ZoomView(2f, -100f, -50f), v)
        // the point under the fingers, window (100, 50) at 1x, is still at (100, 50)
        assertEquals(100f, v.x + 100f * v.zoom)
    }

    @Test fun staysBetweenOneAndFiveAndCoversTheView() {
        assertEquals(ZoomView(), ZoomView().scaled(0.5f, 10f, 10f, 400, 200))
        assertEquals(5f, ZoomView().scaled(9f, 0f, 0f, 400, 200).zoom)
        assertEquals(ZoomView(2f, -400f, 0f), ZoomView(2f).moved(-1000f, 30f, 400, 200))
    }
}
