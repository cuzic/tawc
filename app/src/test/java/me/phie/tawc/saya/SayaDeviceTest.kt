package me.phie.tawc.saya

import org.junit.Assert.assertEquals
import org.junit.Test

class SayaDeviceTest {
    @Test
    fun commonTypeOfSharedFiles() {
        assertEquals("image/png", SayaDevice.commonType(listOf("image/png", "image/png")))
        assertEquals("image/*", SayaDevice.commonType(listOf("image/png", "image/jpeg")))
        assertEquals("*/*", SayaDevice.commonType(listOf("image/png", "video/mp4")))
    }
}
