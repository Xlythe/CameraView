package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.Capability
import com.xlythe.camera.compose.SupportedRange
import com.xlythe.camera.compose.desktop.DesktopCameraProviderTest.Event
import com.xlythe.camera.compose.desktop.DesktopCameraProviderTest.FakeDevices
import com.xlythe.camera.compose.desktop.DesktopCameraProviderTest.FakeStreams
import com.xlythe.camera.compose.desktop.DesktopCameraProviderTest.FakeSystem
import com.xlythe.camera.compose.desktop.DesktopCameraProviderTest.RecordingCallback
import com.xlythe.camera.compose.media.DesktopOs
import kotlinx.coroutines.runBlocking
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** The shared controls on the desktop provider, over a V4L2 camera in memory. */
class DesktopControlWiringTest {
    /** The fake OS. */
    private val system = FakeSystem()

    /** The fake streams. */
    private val streams = FakeStreams()

    /** The node's controls: a zoom from 1x to 5x, left at 3x by the last app. */
    private val node = NodeControls(mapOf(V4L2_CID_ZOOM_ABSOLUTE to V4l2Control(100, 500, 1)))
        .apply { values[V4L2_CID_ZOOM_ABSOLUTE] = 300 }

    /** The device node each record named, by path, from the provider's thread. */
    private val opened = java.util.concurrent.CopyOnWriteArrayList<String?>()

    @Test
    fun aV4l2CameraOpensAtTheDefaultsWithTheControlsItHas() {
        val provider = provider(DeviceRecord(1, "Webcam", "Video/Source", CAPS, V4L2))
        try {
            val callback = RecordingCallback()
            provider.open(provider.cameras.value.single(), null, callback)
            val open = callback.next<Event.Opened>()

            assertEquals(listOf<String?>("/dev/video0"), opened)
            assertEquals(100, node.values[V4L2_CID_ZOOM_ABSOLUTE], "reset to the widest")
            assertEquals(
                Capability.Supported(SupportedRange(1f..5f, 0.01f)), open.capabilities.zoomRatio)
            assertEquals(Capability.Unsupported, open.capabilities.focusPoint)
            assertEquals(Capability.Unsupported, open.capabilities.torch)
            assertEquals(Capability.Unsupported, open.capabilities.lensSelection)

            val control = open.camera.cameraControl ?: fail("no controls")
            assertEquals(2f, runBlocking { control.setZoomRatio(2f) })
            assertEquals(200, node.values[V4L2_CID_ZOOM_ABSOLUTE])

            open.camera.close()
            awaitTrue { node.closed }
        } finally {
            provider.close()
        }
    }

    @Test
    fun aCameraWithoutANodeKeepsItsControlsUnimplemented() {
        system.os = DesktopOs.WINDOWS
        val provider = provider(
            DeviceRecord(
                1, "Webcam", "Video/Source", CAPS,
                mapOf("device.api" to "mediafoundation", "device.path" to "\\\\?\\usb#vid_1")))
        try {
            val callback = RecordingCallback()
            provider.open(provider.cameras.value.single(), null, callback)
            val open = callback.next<Event.Opened>()

            assertEquals(Capability.NotImplemented, open.capabilities.zoomRatio)
            assertEquals(Capability.NotImplemented, open.capabilities.focusLock)
            assertNull(open.camera.cameraControl)
        } finally {
            provider.close()
        }
    }

    @Test
    fun aMacsOwnCameraHasNoManualControls() {
        system.os = DesktopOs.MACOS
        val provider = provider(
            DeviceRecord(
                1, "FaceTime HD Camera", "Video/Source", CAPS,
                mapOf("device.api" to "avf", "avf.unique_id" to "47B4B64B-7067-4B9C-AD2B-AE273A71F4B5")))
        try {
            val callback = RecordingCallback()
            provider.open(provider.cameras.value.single(), null, callback)
            val open = callback.next<Event.Opened>()

            assertEquals(Capability.Unsupported, open.capabilities.iso)
            assertEquals(Capability.Unsupported, open.capabilities.exposureTime)
            assertEquals(Capability.Unsupported, open.capabilities.focusDistance)
            assertEquals(Capability.Unsupported, open.capabilities.colorTemperature)
            assertEquals(Capability.NotImplemented, open.capabilities.zoomRatio)
        } finally {
            provider.close()
        }
    }

    @Test
    fun aMacsUsbCameraWithoutItsControlsKeepsThemUnimplemented() {
        system.os = DesktopOs.MACOS
        val provider = provider(
            DeviceRecord(
                1, "USB Camera", "Video/Source", CAPS,
                mapOf("device.api" to "avf", "avf.unique_id" to "0x1410000046d085c")))
        try {
            val callback = RecordingCallback()
            provider.open(provider.cameras.value.single(), null, callback)
            val open = callback.next<Event.Opened>()

            assertEquals(Capability.NotImplemented, open.capabilities.iso)
            assertEquals(Capability.NotImplemented, open.capabilities.colorTemperature)
        } finally {
            provider.close()
        }
    }

    /** A provider over [record], whose V4L2 node, where it names one, is [node]. */
    private fun provider(record: DeviceRecord) = DesktopCameraProvider(
        system, FakeDevices(listOf(record)), streams, permissionPollMillis = 50,
        retryMillis = 50,
        v4l2Controls = {
            val path = it.properties["device.path"]?.takeIf { p -> p.startsWith("/dev/video") }
            opened += path
            node.takeIf { path != null }
        },
    )

    /** V4L2 controls in memory that note being closed. */
    private class NodeControls(
        /** The controls the camera has. */
        val controls: Map<Int, V4l2Control>,
    ) : V4l2Controls, AutoCloseable {
        /** What each control holds. */
        val values = java.util.concurrent.ConcurrentHashMap<Int, Int>()

        /** Whether the provider closed the node. */
        @Volatile
        var closed = false

        override fun query(id: Int): V4l2Control? = controls[id]

        override fun get(id: Int): Int = values[id] ?: 0

        override fun set(id: Int, value: Int) {
            values[id] = value
        }

        override fun close() {
            closed = true
        }
    }

    private companion object {
        /** A webcam's caps: JPEG at 720p. */
        const val CAPS = "image/jpeg, width=(int)1280, height=(int)720, framerate=(fraction)30/1"

        /** A webcam as v4l2src lists it. */
        val V4L2 = mapOf(
            "device.api" to "v4l2", "device.path" to "/dev/video0", "device.serial" to "cam1")

        fun awaitTrue(condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!condition()) {
                if (System.nanoTime() > deadline) fail("Timed out")
                Thread.sleep(10)
            }
        }
    }
}
