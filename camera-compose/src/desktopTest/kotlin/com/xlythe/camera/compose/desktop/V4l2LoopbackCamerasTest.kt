package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CameraCallback
import com.xlythe.camera.compose.CameraCapabilities
import com.xlythe.camera.compose.CameraFailure
import com.xlythe.camera.compose.CameraFormat
import com.xlythe.camera.compose.CameraInfo
import com.xlythe.camera.compose.InterruptionReason
import com.xlythe.camera.compose.OpenedCamera
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Real V4L2 devices, as the kernel's v4l2loopback makes them, through the provider as a USB
 * camera goes: listed by GStreamer's V4L2 monitor, streamed by v4l2src, and refused with EBUSY
 * when it has as many openers as it allows.
 *
 * Runs with -Pcameraview.desktop.v4l2loopback=true on Linux with two devices loaded as
 * `modprobe v4l2loopback devices=2 video_nr=40,41 card_label=cv-loop-a,cv-loop-b
 * exclusive_caps=1,1 max_openers=2`, and gst-launch-1.0 on the path, which feeds them. With
 * exclusive_caps a fed device offers capture alone, as a virtual camera such as OBS's does:
 * GStreamer's device provider passes over a node that offers capture and output at once, the
 * shape of a memory-to-memory converter.
 */
class V4l2LoopbackCamerasTest {
    @Test
    fun aV4l2CameraIsListedStreamsAndIsRefusedWhenBusy() {
        if (System.getProperty(ENABLED) != "true") return
        assertTrue(DEVICES.all { it.exists() }, "the loopback devices ${DEVICES.map { it.path }}")
        val feeders = DEVICES.map { feed(it) }
        val provider = try {
            // The provider learns of devices as udev announces them, and a device announces
            // nothing when it starts being fed: listed before its feeder streams, it stays an
            // output and is never a camera.
            awaitTrue("${DEVICES.map { it.path }} fed") { DEVICES.all { it.isFed() } }
            assertIs<DesktopCameraProvider>(DesktopCameras.create())
        } catch (e: Throwable) {
            feeders.forEach { it.destroy() }
            throw e
        }
        try {
            awaitTrue("both devices listed in ${provider.cameras.value}") {
                provider.cameras.value.count { it.isLoopback() } == 2
            }
            val cameras = provider.cameras.value.filter { it.isLoopback() }
            println("V4L2 cameras: ${cameras.map { "${it.id} ${it.formats}" }}")
            assertEquals(2, cameras.map { it.id }.toSet().size, "one entry each, not one per API")

            val callback = Recorder()
            provider.open(cameras.first(), null, callback)
            val opened = assertIs<OpenedCamera>(callback.next(), "the first opens")
            try {
                val preview = assertIs<DesktopPreview>(opened.preview)
                val start = System.nanoTime()
                awaitTrue("frames") { preview.frames.stats.received.get() >= 30 }
                println("30 frames from a V4L2 device in ${(System.nanoTime() - start) / 1_000_000} ms")
            } finally {
                opened.close()
            }

            // The feeder and another app are its two openers: the provider's open is a third.
            val other = holder(DEVICES.last())
            try {
                Thread.sleep(500)
                val busy = Recorder()
                provider.open(cameras.single { it != cameras.first() }, null, busy)
                val result = busy.next()
                println("A V4L2 device with every opener taken: $result")
                assertEquals(CameraFailure.InUse, result)
            } finally {
                other.destroy()
            }
        } finally {
            provider.close()
            feeders.forEach { it.destroy() }
        }
    }

    /** Whether this is one of the test's loopback devices. */
    private fun CameraInfo.isLoopback(): Boolean = name?.startsWith("cv-loop-") == true

    /**
     * Whether a producer streams to this loopback device: until one does, v4l2loopback leaves
     * the format in its sysfs folder empty.
     */
    private fun File.isFed(): Boolean = File("/sys/class/video4linux/$name/format")
        .let { it.exists() && it.readText().isNotBlank() }

    /** Feeds [device] a 640x480 YUY2 test pattern at 30 fps. */
    private fun feed(device: File): Process = gst(
        "videotestsrc", "is-live=true", "!",
        "video/x-raw,format=YUY2,width=640,height=480,framerate=30/1", "!",
        "v4l2sink", "device=${device.path}")

    /** Streams [device] to nowhere, as another app holding the camera would. */
    private fun holder(device: File): Process =
        gst("v4l2src", "device=${device.path}", "!", "fakesink")

    /** Runs gst-launch-1.0 with [arguments], quietly. */
    private fun gst(vararg arguments: String): Process =
        ProcessBuilder(listOf("gst-launch-1.0", "-q") + arguments)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start()

    /** Waits up to ten seconds for [done]. */
    private fun awaitTrue(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done()) {
            if (System.nanoTime() > end) fail("Timed out waiting for $what")
            Thread.sleep(20)
        }
    }

    /** Hears an open's result: the camera, or why it failed. */
    private class Recorder : CameraCallback {
        /** The results, not yet taken. */
        private val results = LinkedBlockingQueue<Any>()

        override fun onOpened(camera: OpenedCamera, format: CameraFormat, capabilities: CameraCapabilities) {
            results += camera
        }

        override fun onFailed(failure: CameraFailure) {
            results += failure
        }

        override fun onCapabilitiesChanged(capabilities: CameraCapabilities) = Unit

        override fun onInterrupted(reason: InterruptionReason) = Unit

        override fun onInterruptionEnded() = Unit

        /** The next result. */
        fun next(): Any = results.poll(10, TimeUnit.SECONDS) ?: fail("Nothing was heard")
    }

    private companion object {
        /** The property that runs this test. */
        const val ENABLED = "cameraview.desktop.v4l2loopback"

        /** The loopback devices the test feeds. */
        val DEVICES = listOf(File("/dev/video40"), File("/dev/video41"))
    }
}
