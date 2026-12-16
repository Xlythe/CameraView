package com.xlythe.camera.compose.desktop

import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * IOKit's USB plug-ins on the Mac running the tests, at the offsets [IokitUvcDevice] calls them:
 * reading every USB device's IDs and configuration descriptor, camera or not, and finding no
 * camera at a location no device has. Elsewhere it's skipped.
 */
class IokitUvcDeviceTest {
    @Test
    fun everyUsbDeviceReadsThroughThePlugIns() {
        assumeTrue("Needs macOS", System.getProperty("os.name").startsWith("Mac"))

        // A wrong offset crashes or reads nothing here, whatever devices the Mac has.
        val devices = IokitUvcDevice.describeDevices()
        devices.forEach { println("USB device $it") }
        assertTrue(devices.none { it.contains(" 0000:0000") }, "every device has its IDs")

        assertNull(IokitUvcDevice.open("0x00000000ffffffff"), "no device at location 0")
        assertNull(IokitUvcDevice.open("47B4B64B-7067-4B9C-AD2B-AE273A71F4B5"), "not a USB ID")
    }
}
