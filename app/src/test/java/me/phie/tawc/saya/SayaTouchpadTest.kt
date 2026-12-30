package me.phie.tawc.saya

import org.junit.Assert.assertEquals
import org.junit.Test

class SayaTouchpadTest {
    private val got = mutableListOf<String>()
    private val pad = SayaTouchpad(1f, object : SayaTouchpad.Out {
        override fun move(dx: Float, dy: Float) { got += "move $dx $dy" }
        override fun click(button: Int) { got += "click $button" }
        override fun scroll(v: Float, h: Float) { got += "scroll $v $h" }
        override fun scrollEnd() { got += "end" }
    })

    @Test fun tapClicks() {
        pad.down(0, 100f, 100f, 0); pad.move(mapOf(0 to (102f to 101f))); pad.up(0, 100)
        assertEquals(listOf("click 1"), got)
    }

    @Test fun twoFingerTapRightClicks() {
        pad.down(0, 100f, 100f, 0); pad.down(1, 200f, 100f, 10); pad.up(1, 90); pad.up(0, 100)
        assertEquals(listOf("click 2"), got)
    }

    @Test fun dragMovesAndDoesNotClick() {
        pad.down(0, 100f, 100f, 0)
        pad.move(mapOf(0 to (120f to 100f)))
        pad.move(mapOf(0 to (125f to 90f)))
        pad.up(0, 100)
        assertEquals(listOf("move 20.0 0.0", "move 5.0 -10.0"), got)
    }

    @Test fun slowTapIsNoClick() {
        pad.down(0, 100f, 100f, 0); pad.up(0, 600)
        assertEquals(emptyList<String>(), got)
    }

    @Test fun twoFingersScrollThenEnd() {
        pad.down(0, 100f, 100f, 0); pad.down(1, 200f, 100f, 0)
        pad.move(mapOf(0 to (100f to 130f), 1 to (200f to 130f)))
        pad.up(0, 300)
        // One finger left after a scroll does not move the pointer.
        pad.move(mapOf(1 to (250f to 130f)))
        pad.up(1, 400)
        assertEquals(listOf("scroll 2.0 -0.0", "end"), got)
    }
}
