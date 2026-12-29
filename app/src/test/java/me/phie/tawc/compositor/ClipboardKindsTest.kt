package me.phie.tawc.compositor

import org.junit.Assert.assertEquals
import org.junit.Test

class ClipboardKindsTest {
    private fun kinds(vararg mimes: String) =
        ClipboardBridge.clipKinds { want -> mimes.any { want == it || (want == "image/*" && it.startsWith("image/")) } }

    @Test
    fun kindsFollowTheDescription() {
        assertEquals(ClipboardBridge.KIND_TEXT, kinds("text/plain"))
        assertEquals(ClipboardBridge.KIND_TEXT or ClipboardBridge.KIND_HTML, kinds("text/plain", "text/html"))
        assertEquals(ClipboardBridge.KIND_PNG, kinds("image/jpeg"))
        assertEquals(0, kinds("text/uri-list"))
    }
}
