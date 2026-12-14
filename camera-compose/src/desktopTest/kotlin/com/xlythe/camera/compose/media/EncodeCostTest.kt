package com.xlythe.camera.compose.media

import java.lang.management.ManagementFactory
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What each encoder the machine has costs a frame, printed for the record: the wall and process
 * CPU time a frame adds at full speed over the same pipeline without the encoder. The source is
 * videotestsrc's colour bars scrolling, so every frame differs, as a camera's do.
 */
class EncodeCostTest {
    /** The runtime. */
    private val runtime = MediaRuntime.get()

    /** The process's CPU time, which counts GStreamer's threads as well as the JVM's. */
    private val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean

    @Test
    fun reportsWhatEachEncoderCostsAFrame() {
        val catalog = EncoderCatalog(runtime)
        val report = mutableListOf("Encode cost on ${runtime.platform.os} ${runtime.platform.arch}, GStreamer ${runtime.version}:")
        for ((width, height) in listOf(1280 to 720, 1920 to 1080)) {
            val source = "videotestsrc num-buffers=$FRAMES pattern=smpte horizontal-speed=8 ! " +
                "video/x-raw,format=BGRA,width=$width,height=$height,framerate=30/1 ! videoconvert"
            val base = cost("$source ! fakesink sync=false")
            for (codec in VideoCodec.entries) {
                val support = catalog.video(codec) as? EncoderSupport.Supported ?: continue
                val encoder = support.elements.first()
                val bitRate = Recording.defaultBitRate(width, height, 30.0, codec)
                // As the recorder does: on the GPU where it converts frames there.
                val convert = if (catalog.direct3d && encoder.startsWith("mf")) {
                    " ! d3d11upload ! d3d11convert ! video/x-raw(memory:D3D11Memory),format=NV12"
                } else {
                    ""
                }
                val encoded = cost("$source$convert ! $encoder name=enc ! ${codec.parser} ! fakesink sync=false") {
                    Recording.encoderSettings(encoder, bitRate, 30.0).forEach { (name, value) ->
                        it.set("enc", name, value)
                    }
                }
                report += "  $codec with $encoder at ${width}x$height: ${perFrame(encoded, base, FRAMES)}"
            }
        }

        StillEncoder(runtime).use { encoder ->
            val width = 1920
            val height = 1080
            syntheticFrame(runtime, width, height, "BGRA", quadrants(width, height)).use { frame ->
                for (format in listOf(StillFormat.JPEG, StillFormat.PNG)) {
                    val metadata = StillMetadata(Instant.EPOCH)
                    // The first builds the pipeline; the rest are what a burst costs each.
                    encoder.encode(frame, format, CaptureGeometry(), StillOrientation.UPRIGHT, metadata)
                    val wall = System.nanoTime()
                    val cpu = os.processCpuTime
                    repeat(STILLS) {
                        val still = encoder.encode(
                            frame, format, CaptureGeometry(90, mirrored = true), StillOrientation.UPRIGHT,
                            metadata)
                        assertEquals(height, still.width)
                    }
                    val wallMicros = (System.nanoTime() - wall) / STILLS / 1000
                    val cpuMicros = (os.processCpuTime - cpu) / STILLS / 1000
                    report += "  $format at ${width}x$height, turned and mirrored: $wallMicros µs wall, $cpuMicros µs CPU a picture"
                }
            }
        }

        val aac = (catalog.audio() as? EncoderSupport.Supported)?.elements?.first()
        if (aac != null) {
            val source = "audiotestsrc num-buffers=$AUDIO_BUFFERS samplesperbuffer=480 ! ${AudioCapture.CAPS} ! audioconvert"
            val base = cost("$source ! fakesink sync=false")
            val encoded = cost("$source ! $aac ! aacparse ! fakesink sync=false")
            report += "  AAC with $aac: ${perFrame(encoded, base, AUDIO_BUFFERS)} (10 ms of sound each)"
        }
        println(report.joinToString("\n"))
    }

    /** The wall and CPU time, in nanoseconds, that [description] takes to run to its end. */
    private fun cost(description: String, configure: (MediaPipeline) -> Unit = {}): Pair<Long, Long> =
        runtime.pipeline(description).use { pipeline ->
            configure(pipeline)
            val wall = System.nanoTime()
            val cpu = os.processCpuTime
            assertTrue(pipeline.play())
            assertEquals(PipelineEnd.EndOfStream, pipeline.awaitEnd(120 * NANOS_PER_SECOND))
            (System.nanoTime() - wall) to (os.processCpuTime - cpu)
        }

    private fun perFrame(with: Pair<Long, Long>, without: Pair<Long, Long>, count: Int): String {
        val wall = (with.first - without.first) / count / 1000
        val cpu = (with.second - without.second) / count / 1000
        return "$wall µs wall, $cpu µs CPU a frame"
    }

    private companion object {
        /** Frames each video measurement encodes. */
        const val FRAMES = 150

        /** Pictures each still measurement encodes. */
        const val STILLS = 10

        /** Sound buffers the AAC measurement encodes: ten seconds. */
        const val AUDIO_BUFFERS = 1000
    }
}
