package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CameraCallback
import com.xlythe.camera.compose.CameraCapabilities
import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.CameraFailure
import com.xlythe.camera.compose.CameraFormat
import com.xlythe.camera.compose.CameraId
import com.xlythe.camera.compose.CameraInfo
import com.xlythe.camera.compose.InterruptionReason
import com.xlythe.camera.compose.OpenedCamera
import com.xlythe.camera.compose.PreviewGeometry
import com.xlythe.camera.compose.Resolution
import org.junit.AfterClass
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Linux cameras through a real PipeWire graph, as a desktop that runs PipeWire reaches them: the
 * library's own provider, device monitor and streams, against a graph of the test's own
 * ([PipeWireGraph]) that test-pattern cameras are published into and taken out of. Cameras are
 * plugged in and unplugged, listed with the formats their caps give, streamed raw and as JPEG
 * at their own size and rate, and unplugged while they stream.
 *
 * Runs on Linux with -Pcameraview.desktop.pipewire=true where PipeWire, WirePlumber and
 * gst-launch-1.0 are installed, and is skipped elsewhere. The graph reaches none of the
 * machine's own devices, so no camera is opened.
 */
class PipeWireCamerasTest {
    @Test
    fun camerasPluggedInAreListedWithTheirFormatsAndUnpluggedOnesAreDropped() = withProvider { provider ->
        awaitCameras(provider) { it.isEmpty() }

        var plugged = System.nanoTime()
        val yuyv = graph.publish("Test YUY2 Camera", "cameraview-test-yuyv", YUYV_480P)
        val first = awaitCameras(provider) { it.size == 1 }.single()
        println("A camera is listed ${millisSince(plugged)} ms after its process starts: $first")
        assertEquals(CameraId("pipewire:cameraview-test-yuyv"), first.id)
        assertEquals("Test YUY2 Camera", first.name)
        assertEquals(CameraFacing.EXTERNAL, first.facing)
        assertEquals(listOf(CameraFormat(Resolution(640, 480), listOf(30f..30f))), first.formats)

        plugged = System.nanoTime()
        val mjpeg = graph.publish("Test MJPEG Camera", "cameraview-test-mjpeg", RAW_1080P, jpeg = true)
        val both = awaitCameras(provider) { it.size == 2 }
        println("A second is listed ${millisSince(plugged)} ms after its process starts")
        val second = both.single { it.id == CameraId("pipewire:cameraview-test-mjpeg") }
        assertEquals(listOf(CameraFormat(Resolution(1920, 1080), listOf(30f..30f))), second.formats)

        val unplugged = System.nanoTime()
        yuyv.unplug()
        assertEquals(listOf(second), awaitCameras(provider) { it.size == 1 })
        println("A camera unplugged is dropped ${millisSince(unplugged)} ms after it's unplugged")
        mjpeg.unplug()
        awaitCameras(provider) { it.isEmpty() }
    }

    @Test
    fun aYuyvCameraStreamsRawFramesAtItsOwnSizeAndRate() = withProvider { provider ->
        // A USB 2 webcam's raw sizes: VGA at 30, and 720p at the 10 its bus has room for.
        for ((caps, size, rate) in listOf(
            Triple(YUYV_480P, 640 to 480, 30), Triple(YUYV_720P_10, 1280 to 720, 10),
        )) {
            val camera = graph.publish("Test YUY2 Camera", "cameraview-test-yuyv-${size.second}", caps)
            try {
                streams(provider, awaitCameras(provider) { it.size == 1 }.single(), size, rate, "YUY2")
            } finally {
                camera.unplug()
                awaitCameras(provider) { it.isEmpty() }
            }
        }
    }

    @Test
    fun anMjpegCameraStreamsDecodedFramesAtItsOwnSizeAndRate() = withProvider { provider ->
        // A webcam's 1080p, which it streams only as JPEG.
        val camera = graph.publish("Test MJPEG Camera", "cameraview-test-mjpeg", RAW_1080P, jpeg = true)
        try {
            streams(provider, awaitCameras(provider) { it.size == 1 }.single(), 1920 to 1080, 30, "MJPEG")
        } finally {
            camera.unplug()
            awaitCameras(provider) { it.isEmpty() }
        }
    }

    @Test
    fun aCameraUnpluggedWhileItStreamsIsDisconnected() = withProvider { provider ->
        val camera = graph.publish("Test YUY2 Camera", "cameraview-test-unplugged", YUYV_480P)
        val info = awaitCameras(provider) { it.size == 1 }.single()
        val callback = Recorder()
        provider.open(info, null, callback)
        val opened = callback.next<Event.Opened>()
        val preview = assertIs<DesktopPreview>(opened.camera.preview)
        awaitTrue("a frame") { preview.frames.stats.received.get() > 0 }

        val unplugged = System.nanoTime()
        camera.unplug()
        val failed = callback.next<Event.Failed>()
        println("A camera unplugged while it streams fails in ${millisSince(unplugged)} ms: ${failed.failure}")
        assertEquals(CameraFailure.Disconnected, failed.failure)
        awaitCameras(provider) { it.isEmpty() }
        opened.camera.close()
        callback.assertQuiet()
    }

    /**
     * Opens [info] in its default format and checks it streams frames [size] at [rate] into its
     * preview, then closes it.
     */
    private fun streams(
        provider: DesktopCameraProvider,
        info: CameraInfo,
        size: Pair<Int, Int>,
        rate: Int,
        label: String,
    ) {
        val callback = Recorder()
        provider.open(info, null, callback)
        val opened = callback.next<Event.Opened>()
        try {
            val resolution = Resolution(size.first, size.second)
            assertEquals(CameraFormat(resolution, listOf(rate.toFloat()..rate.toFloat())), opened.format)
            val preview = assertIs<DesktopPreview>(opened.camera.preview)
            awaitTrue("a frame") { preview.frames.stats.received.get() > 0 }
            assertEquals(PreviewGeometry(resolution, 0, false), preview.geometry.value)

            val stats = preview.frames.stats
            val before = stats.received.get()
            val started = System.nanoTime()
            Thread.sleep(MEASURE_MILLIS)
            val frames = stats.received.get() - before
            val fps = frames * 1e9 / (System.nanoTime() - started)
            val frame = assertNotNull(preview.frames.current())
            assertEquals(size, frame.image.width to frame.image.height)
            println("$label ${size.first}x${size.second} at $rate: %.1f fps, copy %d µs each".format(
                fps, stats.copyNanos.get() / stats.received.get() / 1_000))
            assertTrue(fps in rate * 0.8..rate * 1.2, "$fps fps from a camera at $rate")
            callback.assertQuiet()
        } finally {
            opened.camera.close()
        }
    }

    /** Runs [test] with the machine's own provider, which the graph's cameras are listed by. */
    private fun withProvider(test: (DesktopCameraProvider) -> Unit) {
        val provider = assertIs<DesktopCameraProvider>(DesktopCameras.create())
        try {
            assertIs<GstDeviceSource>(provider.devices)
            test(provider)
        } finally {
            provider.close()
        }
    }

    /** Waits for [provider]'s cameras to be as [done] wants, and returns them. */
    private fun awaitCameras(
        provider: DesktopCameraProvider,
        done: (List<CameraInfo>) -> Boolean,
    ): List<CameraInfo> {
        awaitTrue("the cameras ${provider.cameras.value} to change") { done(provider.cameras.value) }
        return provider.cameras.value
    }

    /** What a provider says of an open. */
    private sealed interface Event {
        /** The camera opened in [format]. */
        data class Opened(
            /** The open camera. */
            val camera: OpenedCamera,
            /** The format it streams. */
            val format: CameraFormat,
        ) : Event

        /** The camera failed for good. */
        data class Failed(
            /** Why. */
            val failure: CameraFailure,
        ) : Event

        /** Anything else it said. */
        data class Other(
            /** What it was. */
            val what: String,
        ) : Event
    }

    /** Records what the provider says of an open, from whichever thread says it. */
    private class Recorder : CameraCallback {
        /** What it heard, not yet taken. */
        private val events = LinkedBlockingQueue<Event>()

        override fun onOpened(camera: OpenedCamera, format: CameraFormat, capabilities: CameraCapabilities) {
            events += Event.Opened(camera, format)
        }

        override fun onCapabilitiesChanged(capabilities: CameraCapabilities) {
            events += Event.Other("capabilities $capabilities")
        }

        override fun onInterrupted(reason: InterruptionReason) {
            events += Event.Other("interrupted $reason")
        }

        override fun onInterruptionEnded() {
            events += Event.Other("interruption ended")
        }

        override fun onFailed(failure: CameraFailure) {
            events += Event.Failed(failure)
        }

        /** The next event, which must be a [T]. */
        inline fun <reified T : Event> next(): T {
            val event = events.poll(WAIT_SECONDS, TimeUnit.SECONDS) ?: fail("Nothing was heard")
            return event as? T ?: fail("Heard $event")
        }

        /** Checks nothing more is heard for a moment. */
        fun assertQuiet() {
            events.poll(QUIET_MILLIS, TimeUnit.MILLISECONDS)?.let { fail("Heard $it") }
        }
    }

    companion object {
        /** The property that runs these tests. */
        private const val ENABLED = "cameraview.desktop.pipewire"

        /** A webcam's VGA in YUY2 at 30 fps. */
        private const val YUYV_480P = "video/x-raw,format=YUY2,width=640,height=480,framerate=30/1"

        /** A webcam's 720p in YUY2 at 10 fps. */
        private const val YUYV_720P_10 = "video/x-raw,format=YUY2,width=1280,height=720,framerate=10/1"

        /** The 1080p at 30 fps a test camera encodes to JPEG. */
        private const val RAW_1080P = "video/x-raw,width=1920,height=1080,framerate=30/1"

        /** How long a stream's rate is measured over. */
        private const val MEASURE_MILLIS = 3_000L

        /** How long an event or a change has to come. */
        private const val WAIT_SECONDS = 10L

        /** How long nothing more is heard for. */
        private const val QUIET_MILLIS = 500L

        /** The graph the cameras are published into, while the tests run. */
        private var running: PipeWireGraph? = null

        /** The running graph. */
        private val graph: PipeWireGraph
            get() = running ?: fail("No graph")

        @BeforeClass
        @JvmStatic
        fun startGraph() {
            assumeTrue("Runs with -P$ENABLED=true", System.getProperty(ENABLED) == "true")
            assumeTrue("Needs Linux with PipeWire, WirePlumber and GStreamer's tools", PipeWireGraph.available())
            running = PipeWireGraph.start().also { it.connectThisProcess() }
        }

        @AfterClass
        @JvmStatic
        fun stopGraph() {
            running?.close()
            running = null
        }

        /** Milliseconds since [nanos], a reading of [System.nanoTime]. */
        private fun millisSince(nanos: Long): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - nanos)

        /** Waits until [done], or fails saying what didn't happen. */
        private fun awaitTrue(what: String, done: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
            while (System.nanoTime() < deadline) {
                if (done()) return
                Thread.sleep(20)
            }
            if (!done()) fail("Waited for $what")
        }
    }
}
