package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CameraCallback
import com.xlythe.camera.compose.CameraCapabilities
import com.xlythe.camera.compose.CameraFailure
import com.xlythe.camera.compose.CameraFormat
import com.xlythe.camera.compose.InterruptionReason
import com.xlythe.camera.compose.OpenedCamera
import com.xlythe.camera.compose.PermissionStatus
import com.xlythe.camera.compose.PreviewGeometry
import com.xlythe.camera.compose.Resolution
import com.xlythe.camera.compose.media.DesktopOs
import com.xlythe.camera.compose.media.MediaRuntime
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The real stream on the machine's GStreamer: a test pattern in place of the camera's source
 * element, then the stream's own queue, decoder, conversion and sink into a preview. No camera
 * is opened.
 */
class GstStreamTest {
    /** The runtime. */
    private val runtime = MediaRuntime.get()

    @Test
    fun rawFramesStreamIntoThePreviewAtTheirSizeAndColour() {
        val (stream, preview, events) = start(
            TestPatternDevices.rawCaps(1280 to 720),
            "videotestsrc is-live=true pattern=solid-color foreground-color=$GREENISH")
        try {
            assertEquals(PreviewGeometry(Resolution(1280, 720), 0, false), preview.geometry.value)
            Thread.sleep(1_000)

            val stats = preview.frames.stats
            assertTrue(stats.received.get() in 20..40, "${stats.received} frames in a second at 30")
            val frame = assertNotNull(preview.frames.current())
            assertEquals(1280, frame.image.width)
            assertEquals(720, frame.image.height)
            val centre = frame.image.pixel(640, 360)
            assertTrue(near(centre, GREENISH_ARGB, YUV_TOLERANCE), argb(centre))
            println("720p YUY2: ${stats.received} frames, copy ${stats.copyNanos.get() / stats.received.get() / 1000} µs each")
        } finally {
            stream.close()
        }
        events.assertQuiet()
    }

    @Test
    fun jpegFromTheCameraIsDecoded() {
        val (stream, preview) = start(
            TestPatternDevices.jpegCaps(640 to 480),
            "videotestsrc is-live=true pattern=solid-color foreground-color=$GREENISH ! jpegenc")
        try {
            Thread.sleep(300)
            val frame = assertNotNull(preview.frames.current())
            assertEquals(640, frame.image.width)
            val centre = frame.image.pixel(320, 240)
            assertTrue(near(centre, GREENISH_ARGB, JPEG_TOLERANCE), argb(centre))
        } finally {
            stream.close()
        }
    }

    @Test
    fun aScreenThatDoesntDrawDropsFramesRatherThanQueueingThem() {
        // Not live, so the pattern comes as fast as the stream takes it: far faster than a camera.
        val (stream, preview) = start(
            TestPatternDevices.rawCaps(1280 to 720, format = "BGRA"),
            "videotestsrc is-live=false pattern=ball")
        try {
            Thread.sleep(1_000)
            val stats = preview.frames.stats
            val received = stats.received.get()
            val dropped = stats.dropped.get()

            assertTrue(received > 60, "$received frames")
            assertTrue(dropped >= received - 2, "$dropped of $received dropped: at most one waits")
            assertNotNull(preview.frames.current())
            assertEquals(1, stats.drawn.get())
            println("720p BGRA unthrottled: $received frames/s, copy ${stats.copyNanos.get() / received / 1000} µs " +
                "each, max ${stats.copyMaxNanos.get() / 1000} µs")
        } finally {
            stream.close()
        }
        val after = preview.frames.stats.received.get()
        Thread.sleep(200)
        assertEquals(after, preview.frames.stats.received.get(), "nothing comes after a close")
    }

    @Test
    fun capsTheSourceCantMakeFailWithTheStreamsErrorWhichAnotherSourceMayTry() {
        val record = TestPatternDevices.record(DesktopOs.LINUX, 1, TestPatternDevices.jpegCaps(640 to 480))
        val devices = TestPatternDevices(runtime, mapOf(record to "videotestsrc is-live=true"))
        val events = RecordingEvents()

        val started = GstStreamFactory(runtime, devices, startTimeoutMillis = 5_000)
            .start(record, choice(record), DesktopPreview(false), events) { false }

        val failed = assertIs<StreamStart.Failed>(started)
        assertEquals(StreamError.STREAM, failed.error.domain, "$failed")
        assertTrue(StreamFailures.isTheSources(failed.error, StreamFailures.of(failed.error, PermissionStatus.GRANTED)))
        events.assertQuiet()
    }

    @Test
    fun aFrameThePreviewCantTakeFailsTheStartAtOnce() = withUncaughtRecorded { uncaught ->
        val record = TestPatternDevices.record(DesktopOs.LINUX, 1, TestPatternDevices.rawCaps(320 to 240))
        val devices = TestPatternDevices(runtime, mapOf(record to "videotestsrc is-live=true"))
        val events = RecordingEvents()
        val began = System.nanoTime()

        val started = GstStreamFactory(runtime, devices, copyFrame = { _, _, _, _ -> throw skiaWontLoad() })
            .start(record, choice(record), DesktopPreview(false), events) { false }

        val failed = assertIs<StreamStart.Failed>(started)
        val millis = (System.nanoTime() - began) / 1_000_000
        assertTrue(millis < 2_000, "failed after $millis ms: $failed")
        assertEquals(CameraFailure.SystemError(0), StreamFailures.of(failed.error, PermissionStatus.GRANTED))
        events.assertQuiet()
        assertTrue(uncaught.isEmpty(), "uncaught: $uncaught")
    }

    @Test
    fun aFrameThePreviewCantTakeOnceStreamingFailsTheStreamOnce() = withUncaughtRecorded { uncaught ->
        val record = TestPatternDevices.record(DesktopOs.LINUX, 1, TestPatternDevices.rawCaps(320 to 240))
        val devices = TestPatternDevices(runtime, mapOf(record to "videotestsrc is-live=true"))
        val failures = LinkedBlockingQueue<StreamError>()
        val events = object : StreamEvents {
            override fun onFailed(error: StreamError) {
                failures += error
            }

            override fun onEnded() = fail("The test pattern doesn't end")
        }
        val preview = DesktopPreview(false)
        var copies = 0
        val factory = GstStreamFactory(runtime, devices, copyFrame = { address, stride, width, height ->
            if (++copies > 5) throw skiaWontLoad()
            PreviewFrame.copyOf(address, stride, width, height)
        })

        val streaming = assertIs<StreamStart.Streaming>(
            factory.start(record, choice(record), preview, events) { false })
        try {
            val failed = assertNotNull(failures.poll(2, TimeUnit.SECONDS), "nothing was heard")
            assertEquals(CameraFailure.SystemError(0), StreamFailures.of(failed, PermissionStatus.GRANTED), "$failed")
            assertNull(failures.poll(300, TimeUnit.MILLISECONDS), "told once")
            val received = preview.frames.stats.received.get()
            Thread.sleep(200)
            assertEquals(received, preview.frames.stats.received.get(), "frames stop with the failure")
            assertTrue(uncaught.isEmpty(), "uncaught: $uncaught")
        } finally {
            streaming.stream.close()
        }
    }

    @Test
    fun aCameraWhoseFramesCantBeTakenFailsItsOpenAtOnce() = withUncaughtRecorded { uncaught ->
        val os = runtime.platform.os
        val record = TestPatternDevices.record(os, 1, TestPatternDevices.rawCaps(320 to 240))
        val devices = TestPatternDevices(runtime, mapOf(record to "videotestsrc is-live=true"))
        val provider = DesktopCameraProvider(
            GrantedSystem(os), devices,
            GstStreamFactory(runtime, devices, copyFrame = { _, _, _, _ -> throw skiaWontLoad() }))
        try {
            val heard = LinkedBlockingQueue<Any>()
            val began = System.nanoTime()
            provider.open(provider.cameras.value.single(), null, object : CameraCallback {
                override fun onOpened(camera: OpenedCamera, format: CameraFormat, capabilities: CameraCapabilities) {
                    heard += camera
                }

                override fun onFailed(failure: CameraFailure) {
                    heard += failure
                }

                override fun onCapabilitiesChanged(capabilities: CameraCapabilities) = Unit

                override fun onInterrupted(reason: InterruptionReason) = Unit

                override fun onInterruptionEnded() = Unit
            })

            val result = heard.poll(START_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val millis = (System.nanoTime() - began) / 1_000_000
            assertEquals(CameraFailure.SystemError(0), result, "after $millis ms")
            assertTrue(millis < 2_000, "failed after $millis ms")
            assertTrue(uncaught.isEmpty(), "uncaught: $uncaught")
        } finally {
            provider.close()
        }
    }

    @Test
    fun aSourceThatEndsOnceStreamingSaysSoOnce() {
        val (stream, _, events) = start(
            TestPatternDevices.rawCaps(320 to 240),
            "videotestsrc is-live=true num-buffers=10")
        try {
            assertEquals("ended", events.take())
            events.assertQuiet()
        } finally {
            stream.close()
        }
    }

    @Test
    fun aDeviceThatsGoneFailsAsNotFoundAndAStartGivenUpIsCancelled() {
        val record = TestPatternDevices.record(DesktopOs.LINUX, 1, TestPatternDevices.rawCaps(320 to 240))
        val gone = TestPatternDevices(runtime, emptyMap())
        val factory = GstStreamFactory(runtime, gone)

        val failed = assertIs<StreamStart.Failed>(
            factory.start(record, choice(record), DesktopPreview(false), RecordingEvents()) { false })
        assertEquals(StreamError.RESOURCE_NOT_FOUND, failed.error.code)

        val devices = TestPatternDevices(runtime, mapOf(record to "videotestsrc is-live=true"))
        val preview = DesktopPreview(false)
        assertEquals(
            StreamStart.Cancelled,
            GstStreamFactory(runtime, devices).start(record, choice(record), preview, RecordingEvents()) { true })
        val received = preview.frames.stats.received.get()
        Thread.sleep(200)
        assertEquals(received, preview.frames.stats.received.get(), "a cancelled start stops streaming")
    }

    @Test
    fun framesAreDecodedAndConvertedOnlyWhereTheyNeedIt() {
        fun description(caps: String, converter: FrameConverter) = GstStreamFactory.description(
            choice(TestPatternDevices.record(DesktopOs.LINUX, 1, caps)), converter)

        val jpeg = description(TestPatternDevices.jpegCaps(640 to 480), FrameConverter.D3D11)
        val nv12 = description(TestPatternDevices.rawCaps(640 to 480, format = "NV12"), FrameConverter.D3D11)
        val bgra = description(TestPatternDevices.rawCaps(640 to 480, format = "BGRA"), FrameConverter.D3D11)

        assertTrue("jpegdec ! d3d11upload" in jpeg, jpeg)
        assertTrue("d3d11convert" in nv12 && "jpegdec" !in nv12, nv12)
        assertTrue("d3d11" !in bgra && "videoconvert" in bgra, bgra)
        assertTrue(bgra.endsWith("appsink name=frames max-buffers=1 drop=true sync=false enable-last-sample=false"))
        val best = FrameConverter.best(runtime)
        println("${runtime.platform.os} converts with $best")
        if (runtime.platform.os != DesktopOs.WINDOWS) assertEquals(FrameConverter.CPU, best)
    }

    /** What Skia throws where its native library won't load, as on a machine without libGL. */
    private fun skiaWontLoad() = UnsatisfiedLinkError(
        "libskiko-linux-x64.so: libGL.so.1: cannot open shared object file: No such file or directory")

    /** Runs [test] with what any thread leaves uncaught meanwhile, which it checks, recorded. */
    private fun withUncaughtRecorded(test: (Collection<Throwable>) -> Unit) {
        val uncaught = ConcurrentLinkedQueue<Throwable>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
        try {
            test(uncaught)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }

    /** Starts a stream of [source], whose record lists [caps], at its first format. */
    private fun start(caps: String, source: String): Triple<CameraStream, DesktopPreview, RecordingEvents> {
        val record = TestPatternDevices.record(DesktopOs.LINUX, 1, caps)
        val devices = TestPatternDevices(runtime, mapOf(record to source))
        val preview = DesktopPreview(false)
        val events = RecordingEvents()
        val started = GstStreamFactory(runtime, devices).start(record, choice(record), preview, events) { false }
        val streaming = assertIs<StreamStart.Streaming>(started, "$started")
        return Triple(streaming.stream, preview, events)
    }

    /** The stream [record]'s first format opens with. */
    private fun choice(record: DeviceRecord): StreamChoice {
        val formats = DeviceFormats.of(record.caps)
        return assertNotNull(formats.streamCaps(formats.formats.first()))
    }

    /** Records what a stream reports after its start. */
    internal class RecordingEvents : StreamEvents {
        /** What it heard. */
        private val heard = LinkedBlockingQueue<String>()

        override fun onFailed(error: StreamError) {
            heard += "failed $error"
        }

        override fun onEnded() {
            heard += "ended"
        }

        /** The next report within a few seconds, or null. */
        fun take(): String? = heard.poll(5, TimeUnit.SECONDS)

        /** Checks nothing more is reported for a moment. */
        fun assertQuiet() {
            assertNull(heard.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    private companion object {
        /** A green that survives a trip through YUV: videotestsrc's foreground-color, ARGB. */
        const val GREENISH = "0xff30b050"

        /** [GREENISH] as an Int. */
        const val GREENISH_ARGB = 0xff30b050.toInt()

        /** How far a colour may drift through 8-bit YUV and back. */
        const val YUV_TOLERANCE = 6

        /** How far it may drift through JPEG too. */
        const val JPEG_TOLERANCE = 12

        /** Longer than a stream waits for its first frame, so a start that waits it out is heard. */
        const val START_TIMEOUT_SECONDS = 15L
    }
}
