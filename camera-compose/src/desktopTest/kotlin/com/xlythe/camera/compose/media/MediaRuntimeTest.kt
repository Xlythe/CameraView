package com.xlythe.camera.compose.media

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Runs on the GStreamer runtime the machine has, which these tests require: CI installs Ubuntu's,
 * and a Mac or Windows machine uses GStreamer's own build, found where apps find it or named with
 * -Pcameraview.gstreamer.root. Every input is synthetic; no camera or microphone is opened.
 */
class MediaRuntimeTest {
    /** Files the test made, deleted after it. */
    private val made = mutableListOf<File>()

    @AfterTest
    fun deleteWhatWasMade() {
        made.forEach { it.deleteRecursively() }
    }

    @Test
    fun aMissingRuntimeSaysWhereItLookedAndWhatToInstall() {
        val empty = tempDir()
        for (platform in listOf(
            DesktopPlatform(DesktopOs.WINDOWS, DesktopArch.ARM64),
            DesktopPlatform(DesktopOs.MACOS, DesktopArch.X86_64),
        )) {
            val failure = assertFailsWith<MediaRuntimeException> {
                MediaRuntime.load(platform, listOf(RuntimeLocation.Folder(empty, "a test")))
            }

            assertEquals(MediaRuntimeFailure.NOT_FOUND, failure.failure)
            assertContains(failure.message.orEmpty(), empty.path)
            assertContains(failure.message.orEmpty(), "https://gstreamer.freedesktop.org/download/")
            assertContains(failure.message.orEmpty(), RuntimeLocator.ROOT_PROPERTY)
        }
    }

    @Test
    fun aRuntimeFolderOnLinuxIsRefusedWithTheReason() {
        val platform = DesktopPlatform(DesktopOs.LINUX, DesktopArch.X86_64)

        val failure = assertFailsWith<MediaRuntimeException> {
            MediaRuntime.load(platform, listOf(RuntimeLocation.Folder(tempDir(), "a test")))
        }

        assertEquals(MediaRuntimeFailure.NOT_FOUND, failure.failure)
        assertContains(failure.message.orEmpty(), "Linux uses the system's")
        assertContains(failure.message.orEmpty(), "gstreamer1.0-plugins-base")
    }

    @Test
    fun aLibraryThatWontLoadIsReportedWithTheLoadersReason() {
        val reason = "dlopen(/a/libgstreamer-1.0.0.dylib, 0x0009): incompatible architecture"
        val message = "Unable to load library '/a/libgstreamer-1.0.0.dylib':\n$reason\n\n" +
            "Native library (darwin-aarch64/libgstreamer-1.0.0.dylib) not found in resource path"

        assertEquals(reason, MediaRuntime.linkFailureReason(message))
        assertEquals("Unable to load 'a'", MediaRuntime.linkFailureReason("Unable to load 'a'"))
        assertEquals("no reason given", MediaRuntime.linkFailureReason(null))
    }

    @Test
    fun theRuntimeStartsAtTheMinimumVersionOrNewerWithWhatTheBridgeNeeds() {
        val runtime = MediaRuntime.get()

        assertTrue(runtime.version >= MediaRuntime.MINIMUM_VERSION, "${runtime.version}")
        MediaRuntime.CORE_ELEMENTS.forEach { assertTrue(runtime.hasElement(it), it) }
        assertFalse(runtime.hasElement("no-such-element"))
        println("GStreamer ${runtime.version} from ${runtime.location.description}")
    }

    @Test
    fun recordingPicksTheOsEncoderForEachStream() {
        val runtime = MediaRuntime.get()
        val elements = runtime.recordingElements()

        val os = runtime.platform.os
        assertEquals(MediaRuntime.h264Encoders(os).first(runtime::hasElement), elements.h264Encoder)
        assertEquals(MediaRuntime.aacEncoders(os).first(runtime::hasElement), elements.aacEncoder)
        if (os != DesktopOs.LINUX) {
            // GStreamer's own macOS and Windows builds have the OS's encoders.
            assertEquals(MediaRuntime.h264Encoders(os).first(), elements.h264Encoder)
            assertEquals(MediaRuntime.aacEncoders(os).first(), elements.aacEncoder)
        }
        println("Recording with ${elements.h264Encoder} and ${elements.aacEncoder}")
    }

    @Test
    fun framesMadeInTheJvmBecomeAnMp4WithEveryFrame() {
        val runtime = MediaRuntime.get()
        val elements = runtime.recordingElements()
        val file = File(tempDir(), "synthetic.mp4")
        val audioBuffers = SAMPLE_RATE * SECONDS / SAMPLES_PER_BUFFER

        runtime.pipeline(
            "appsrc name=frames format=time caps=video/x-raw,format=BGRA,width=$WIDTH," +
                "height=$HEIGHT,framerate=$FPS/1 ! videoconvert ! ${elements.h264Encoder} ! " +
                "h264parse ! queue ! mp4mux name=mux ! filesink name=file " +
                "audiotestsrc num-buffers=$audioBuffers samplesperbuffer=$SAMPLES_PER_BUFFER ! " +
                "audio/x-raw,rate=$SAMPLE_RATE,channels=2 ! audioconvert ! audioresample ! " +
                "${elements.aacEncoder} ! aacparse ! queue ! mux.",
        ).use { pipeline ->
            pipeline.set("file", "location", file.path)
            val frames = pipeline.appSource("frames")
            assertTrue(pipeline.play())

            val frameNanos = NANOS_PER_SECOND / FPS
            val frameBytes = WIDTH * HEIGHT * 4
            repeat(FRAMES) { index ->
                val pts = index * frameNanos
                val flow = frames.push(frameBytes.toLong(), pts, frameNanos) { data ->
                    data.write(0, syntheticFrame(index), 0, frameBytes)
                }
                assertEquals(GstConstants.FLOW_OK, flow, "frame $index")
            }
            frames.endOfStream()

            assertEquals(PipelineEnd.EndOfStream, pipeline.awaitEnd(60 * NANOS_PER_SECOND))
        }

        val counts = demux(runtime, file)
        assertEquals(FRAMES, counts.videoSamples)
        assertContains(counts.videoCaps, "video/x-h264")
        assertContains(counts.videoCaps, "width=(int)$WIDTH")
        assertContains(counts.videoCaps, "height=(int)$HEIGHT")
        assertContains(counts.audioCaps, "audio/mpeg")
        assertContains(counts.audioCaps, "mpegversion=(int)4")
        // An AAC frame is 1024 samples; encoders differ by a frame or two of priming.
        val aacFrames = SAMPLE_RATE * SECONDS / 1024
        assertTrue(counts.audioSamples in aacFrames - 3..aacFrames + 3, "${counts.audioSamples}")
    }

    @Test
    fun framesPulledIntoTheJvmAreReadWhereGStreamerKeepsThem() {
        val runtime = MediaRuntime.get()

        runtime.pipeline(
            "videotestsrc num-buffers=10 pattern=red ! " +
                "video/x-raw,format=BGRA,width=64,height=48,framerate=30/1 ! " +
                "appsink name=out sync=false",
        ).use { pipeline ->
            val sink = pipeline.appSink("out")
            assertTrue(pipeline.play())

            var pulled = 0
            while (true) {
                val sample = sink.pull(5 * NANOS_PER_SECOND) ?: break
                sample.use {
                    assertContains(it.caps, "format=(string)BGRA")
                    val pixel = it.read { data, size ->
                        assertEquals(64L * 48 * 4, size)
                        data.getByteArray(size - 4, 4)
                    }
                    // Red in BGRA, read from the frame's last pixel.
                    assertEquals(listOf(0, 0, 255, 255), pixel.map { b -> b.toInt() and 0xff })
                }
                pulled++
            }

            assertEquals(10, pulled)
        }
    }

    @Test
    fun aRecordingThatCantBeWrittenFailsWithGStreamersReason() {
        val runtime = MediaRuntime.get()
        val unwritable = File(tempDir(), "missing/folder/out.mp4")

        runtime.pipeline("videotestsrc num-buffers=5 ! filesink name=file").use { pipeline ->
            pipeline.set("file", "location", unwritable.path)

            assertFalse(pipeline.play())

            val end = pipeline.awaitEnd(10 * NANOS_PER_SECOND)

            assertIs<PipelineEnd.Failed>(end)
            assertTrue(end.message.isNotEmpty())
        }
    }

    @Test
    fun aClosedPipelineAndSampleRefuseUseAndCloseAgainHarmlessly() {
        val runtime = MediaRuntime.get()
        val pipeline = runtime.pipeline(
            "videotestsrc num-buffers=1 ! video/x-raw,format=BGRA,width=8,height=8 ! " +
                "appsink name=out",
        )
        val sink = pipeline.appSink("out")
        pipeline.play()
        val sample = sink.pull(5 * NANOS_PER_SECOND)!!

        sample.close()
        sample.close()
        pipeline.close()
        pipeline.close()

        assertTrue(pipeline.isClosed)
        assertFailsWith<IllegalStateException> { sample.read { _, size -> size } }
        assertFailsWith<IllegalStateException> { sink.pull(0) }
        assertFailsWith<IllegalStateException> { pipeline.play() }
        assertFailsWith<IllegalStateException> { pipeline.appSink("out") }
    }

    @Test
    fun aDescriptionGStreamerCantBuildSaysWhy() {
        val failure = assertFailsWith<IllegalArgumentException> {
            MediaRuntime.get().pipeline("videotestsrc ! no-such-element")
        }

        assertContains(failure.message.orEmpty(), "no-such-element")
    }

    @Test
    fun anElementThePipelineLacksIsNamed() {
        MediaRuntime.get().pipeline("videotestsrc num-buffers=1 ! fakesink").use { pipeline ->
            val failure = assertFailsWith<IllegalArgumentException> { pipeline.appSource("frames") }

            assertContains(failure.message.orEmpty(), "frames")
        }
    }

    @Test
    fun aSinkPastTheEndOfItsStreamReturnsNothing() {
        MediaRuntime.get().pipeline(
            "videotestsrc num-buffers=1 ! video/x-raw,format=BGRA,width=8,height=8 ! " +
                "appsink name=out sync=false",
        ).use { pipeline ->
            val sink = pipeline.appSink("out")
            pipeline.play()

            sink.pull(5 * NANOS_PER_SECOND)!!.close()

            assertNull(sink.pull(NANOS_PER_SECOND))
        }
    }

    /** BGRA with a white bar that moves 7 px a frame over a gradient, so frames differ. */
    private fun syntheticFrame(index: Int): ByteArray {
        val pixels = ByteArray(WIDTH * HEIGHT * 4)
        val bar = (index * 7) % WIDTH
        for (y in 0 until HEIGHT) {
            for (x in 0 until WIDTH) {
                val onBar = kotlin.math.abs(x - bar) < 20
                val offset = (y * WIDTH + x) * 4
                pixels[offset] = (if (onBar) 255 else y / 2).toByte()
                pixels[offset + 1] = (if (onBar) 255 else x / 3).toByte()
                pixels[offset + 2] = (if (onBar) 255 else index * 2).toByte()
                pixels[offset + 3] = 255.toByte()
            }
        }
        return pixels
    }

    /** Counts a file's video and audio samples by demuxing it, without decoding. */
    private fun demux(runtime: MediaRuntime, file: File): Counts {
        runtime.pipeline(
            "filesrc name=file ! qtdemux name=demux " +
                "demux.video_0 ! queue ! appsink name=video sync=false " +
                "demux.audio_0 ! queue ! appsink name=audio sync=false",
        ).use { pipeline ->
            pipeline.set("file", "location", file.path)
            val video = pipeline.appSink("video")
            val audio = pipeline.appSink("audio")
            assertTrue(pipeline.play())
            val counts = Counts()
            var videoDone = false
            var audioDone = false
            while (!videoDone || !audioDone) {
                if (!videoDone) {
                    val sample = video.pull(NANOS_PER_SECOND / 10)
                    videoDone = sample == null
                    sample?.use {
                        if (counts.videoSamples++ == 0) counts.videoCaps = it.caps
                    }
                }
                if (!audioDone) {
                    val sample = audio.pull(NANOS_PER_SECOND / 10)
                    audioDone = sample == null
                    sample?.use {
                        if (counts.audioSamples++ == 0) counts.audioCaps = it.caps
                    }
                }
            }
            return counts
        }
    }

    private fun tempDir(): File =
        Files.createTempDirectory("media-runtime-test").toFile().also { made += it }

    /** What [demux] found. */
    private class Counts {
        /** Video samples, one per frame. */
        var videoSamples = 0

        /** Audio samples, one per AAC frame. */
        var audioSamples = 0

        /** The video stream's caps. */
        var videoCaps = ""

        /** The audio stream's caps. */
        var audioCaps = ""
    }

    private companion object {
        /** The synthetic video's width. */
        const val WIDTH = 640

        /** The synthetic video's height. */
        const val HEIGHT = 480

        /** Its frame rate. */
        const val FPS = 30

        /** Its length. */
        const val SECONDS = 3

        /** Its frame count. */
        const val FRAMES = FPS * SECONDS

        /** The test tone's sample rate. */
        const val SAMPLE_RATE = 48_000

        /** The test tone's samples per buffer. */
        const val SAMPLES_PER_BUFFER = 1024

        /** Nanoseconds in a second, GStreamer's clock unit. */
        const val NANOS_PER_SECOND = 1_000_000_000L
    }
}
