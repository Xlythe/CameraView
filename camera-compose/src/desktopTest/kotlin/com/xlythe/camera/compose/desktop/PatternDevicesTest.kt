package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.media.DesktopOs
import com.xlythe.camera.compose.media.MediaRuntime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Test patterns listed as cameras, made on this machine's GStreamer. */
class PatternDevicesTest {
    /** The runtime. */
    private val runtime = MediaRuntime.get()

    @Test
    fun thePropertyNamesPatternsAndNothingElse() {
        assertEquals(emptyList(), PatternDevices.patternsIn(null))
        assertEquals(emptyList(), PatternDevices.patternsIn(""))
        assertEquals(listOf("smpte", "ball"), PatternDevices.patternsIn(" smpte , ball,"))
        // Launch syntax isn't a pattern name, so it never reaches GStreamer.
        assertEquals(listOf("snow"), PatternDevices.patternsIn("snow,ball ! fakesink,Smpte"))
    }

    @Test
    fun eachOsListsThePatternsAsItsOwnWebcams() {
        for (os in DesktopOs.entries) {
            val devices = PatternDevices(runtime, os, listOf("smpte", "ball"))
            val records = devices.records.value
            assertEquals(
                listOf("Test pattern (smpte)", "Test pattern (ball)"),
                records.map { it.displayName })
            assertEquals(
                listOf(CameraFacing.FRONT, CameraFacing.EXTERNAL), records.map { it.facing })

            // Selected as that OS's cameras, each with its own stable ID and a webcam's sizes.
            val cameras = CameraSelection.select(os, sandboxed = false, records).map { it.info }
            assertEquals(2, cameras.map { it.id }.toSet().size, "$os")
            assertEquals(
                listOf(CameraFacing.FRONT, CameraFacing.EXTERNAL), cameras.map { it.facing })
            for (camera in cameras) {
                assertEquals(listOf(1920, 1280, 640), camera.formats.map { it.resolution.width })
            }
        }
    }

    @Test
    fun aPatternsSourceIsAVideotestsrcUntilClosed() {
        val devices = PatternDevices(runtime, runtime.platform.os, listOf("ball"))
        val pattern = devices.records.value.single()
        devices.refresh()
        assertEquals(listOf(pattern), devices.records.value)

        val source = assertNotNull(devices.createSource(pattern))
        val gst = TestPatternDevices.TestGst.of(runtime)
        val owned = assertNotNull(gst.gst_object_ref_sink(source))
        try {
            val factory = assertNotNull(gst.gst_element_get_factory(owned))
            assertEquals("videotestsrc", gst.gst_object_get_name(factory))
        } finally {
            runtime.gst.gst_object_unref(owned)
        }

        devices.close()
        assertEquals(emptyList(), devices.records.value)
        assertNull(devices.createSource(pattern))
    }
}
