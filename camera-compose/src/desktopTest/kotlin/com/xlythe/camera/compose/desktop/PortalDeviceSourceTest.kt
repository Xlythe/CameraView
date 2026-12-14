package com.xlythe.camera.compose.desktop

import com.sun.jna.Pointer
import com.xlythe.camera.compose.desktop.DesktopCameraProviderTest.Companion.webcam
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A sandbox's cameras: the monitor's, and PipeWire's through the portal once it allows them. */
class PortalDeviceSourceTest {
    /** Devices the test lists, which hand out a source element of their own for each. */
    private class Devices(initial: List<DeviceRecord>) : DeviceSource {
        override val records = MutableStateFlow(initial)

        /** The element each record's source is, which only says where it came from. */
        val element: Pointer = Pointer(System.identityHashCode(this).toLong())

        /** The keys asked for. */
        val asked = mutableListOf<Long>()

        /** How often it was listed again. */
        var refreshes = 0

        /** Whether it was closed. */
        var closed = false

        override fun createSource(record: DeviceRecord): Pointer? {
            asked += record.key
            return element.takeIf { records.value.any { it.key == record.key } }
        }

        override fun refresh() {
            refreshes++
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun theMonitorsDevicesAreListedUntilThePortalConnects() {
        val monitor = Devices(listOf(webcam(key = 1)))
        val pipeWire = Devices(listOf(webcam(key = 1, serial = "cam2")))
        var allowed = false
        var connects = 0
        val source = PortalDeviceSource(monitor) {
            connects++
            pipeWire.takeIf { allowed }
        }

        assertEquals(listOf(1L), source.records.value.map { it.key })
        source.refresh()
        assertEquals(listOf(1L), source.records.value.map { it.key })
        assertEquals(1, connects)

        allowed = true
        source.refresh()
        val keys = source.records.value.map { it.key }
        assertEquals(listOf(1L, 1L + PortalDeviceSource.PORTAL_KEYS), keys)
        assertEquals(2, connects)
        assertEquals(1, pipeWire.refreshes)

        // Each record opens through the source that listed it, by that source's own key.
        assertSame(monitor.element, source.createSource(source.records.value[0]))
        assertSame(pipeWire.element, source.createSource(source.records.value[1]))
        assertEquals(listOf(1L), pipeWire.asked)

        // Connected once; later refreshes list both again.
        source.refresh()
        assertEquals(2, connects)
        assertEquals(2, pipeWire.refreshes)

        source.close()
        assertTrue(monitor.closed)
        assertTrue(pipeWire.closed)
    }

    @Test
    fun aPortalSourceListedBeforeConnectingOpensNothing() {
        val monitor = Devices(emptyList())
        val source = PortalDeviceSource(monitor) { null }
        assertNull(source.createSource(webcam(key = PortalDeviceSource.PORTAL_KEYS + 1)))
        source.close()
        assertTrue(monitor.closed)
    }
}
