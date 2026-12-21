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
 * Real v4l2loopback devices that start and stop being fed while the provider runs, as a virtual
 * camera such as OBS's does when the user turns it on and off: each is listed once it's fed and
 * dropped once it isn't, with no new provider. A camera listed that way streams, and goes on
 * streaming, still listed, while another's feed changes.
 *
 * Runs with -Pcameraview.desktop.v4l2loopback=true on Linux with two devices loaded as
 * `modprobe v4l2loopback devices=2 video_nr=40,41 card_label=cv-loop-a,cv-loop-b
 * exclusive_caps=1,1 max_openers=2`, nothing else feeding them, and gst-launch-1.0 on the path,
 * which feeds them.
 */
class V4l2LoopbackFeedTest {
    @Test
    fun aLoopbackCameraIsListedWhenFedAndDroppedWhenNot() {
        if (System.getProperty(ENABLED) != "true") return
        assertTrue(DEVICES.all { it.exists() }, "the loopback devices ${DEVICES.map { it.path }}")
        // A feeder of an earlier test may still be on its way out.
        awaitTrue("nothing feeding ${DEVICES.map { it.path }}") { DEVICES.none { it.isFed() } }
        val provider = assertIs<DesktopCameraProvider>(DesktopCameras.create())
        val feeders = mutableListOf<Process>()
        try {
            assertEquals(emptyList(), provider.cameras.value.filter { it.isLoopback() }, "unfed, none is a camera")

            val fed = System.nanoTime()
            DEVICES.mapTo(feeders) { feed(it) }
            awaitTrue("both devices listed in ${provider.cameras.value}") {
                provider.cameras.value.count { it.isLoopback() } == 2
            }
            println("Loopback cameras listed ${millisSince(fed)} ms after their feeders started")
            val (first, second) = provider.cameras.value.filter { it.isLoopback() }.sortedBy { it.name }

            val stopped = System.nanoTime()
            feeders.removeAt(1).apply {
                destroy()
                waitFor()
            }
            awaitTrue("${second.name} dropped from ${provider.cameras.value}") {
                provider.cameras.value.filter { it.isLoopback() } == listOf(first)
            }
            println("A loopback camera dropped ${millisSince(stopped)} ms after its feeder stopped")

            val callback = Recorder()
            provider.open(first, null, callback)
            val opened = assertIs<OpenedCamera>(callback.next(), "the camera listed once fed opens")
            try {
                val preview = assertIs<DesktopPreview>(opened.preview)
                awaitTrue("frames") { preview.frames.stats.received.get() >= 30 }

                // Its feeder and the stream are all the users it allows, so a probe can't open
                // it: when the other is fed again, it stays as it was, listed and streaming.
                feeders += feed(DEVICES[1])
                awaitTrue("${second.name} listed again in ${provider.cameras.value}") {
                    provider.cameras.value.count { it.isLoopback() } == 2
                }
                assertTrue(first in provider.cameras.value, "${first.name} stays listed")
                val received = preview.frames.stats.received.get()
                awaitTrue("frames after the other was fed") { preview.frames.stats.received.get() >= received + 15 }
                callback.assertQuiet()
            } finally {
                opened.close()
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
    private fun feed(device: File): Process =
        ProcessBuilder(
            "gst-launch-1.0", "-q", "videotestsrc", "is-live=true", "!",
            "video/x-raw,format=YUY2,width=640,height=480,framerate=30/1", "!",
            "v4l2sink", "device=${device.path}")
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start()

    /** The milliseconds since [nanos], a reading of [System.nanoTime]. */
    private fun millisSince(nanos: Long): Long = (System.nanoTime() - nanos) / 1_000_000

    /** Waits up to five seconds for [done]. */
    private fun awaitTrue(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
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

        override fun onInterrupted(reason: InterruptionReason) {
            results += reason
        }

        override fun onInterruptionEnded() = Unit

        /** The next result. */
        fun next(): Any = results.poll(10, TimeUnit.SECONDS) ?: fail("Nothing was heard")

        /** Checks that the camera has neither failed nor been interrupted since it opened. */
        fun assertQuiet() {
            results.poll()?.let { fail("The open camera heard $it") }
        }
    }

    private companion object {
        /** The property that runs this test, as it does the other loopback test. */
        const val ENABLED = "cameraview.desktop.v4l2loopback"

        /** The loopback devices the test feeds. */
        val DEVICES = listOf(File("/dev/video40"), File("/dev/video41"))
    }
}
