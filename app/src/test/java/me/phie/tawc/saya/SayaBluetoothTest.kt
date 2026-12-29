package me.phie.tawc.saya

import org.junit.Assert.assertEquals
import org.junit.Test

class SayaBluetoothTest {
    @Test fun devicePath() = assertEquals("/org/bluez/hci0/dev_AA_BB_0C_DD_EE_FF", SayaBluetooth.devicePath("aa:bb:0c:dd:ee:ff"))

    @Test fun flags() {
        assertEquals(listOf("read", "notify"), SayaBluetooth.flags(0x12))
        assertEquals(listOf("write-without-response", "write", "indicate"), SayaBluetooth.flags(0x2c))
        assertEquals(emptyList<String>(), SayaBluetooth.flags(0))
    }

    @Test fun errors() {
        assertEquals("org.bluez.Error.NotPermitted", SayaBluetooth.errorName(2))
        assertEquals("org.bluez.Error.NotAuthorized", SayaBluetooth.errorName(5))
        assertEquals("org.bluez.Error.Failed", SayaBluetooth.errorName(133))
    }
}
