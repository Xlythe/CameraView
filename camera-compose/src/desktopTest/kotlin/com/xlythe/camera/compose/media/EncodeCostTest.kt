package com.xlythe.camera.compose.media

import java.lang.management.ManagementFactory
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What each picture encoder costs a picture, printed for the record: the wall and process CPU
 * time each takes, once its pipeline is built, as a burst's pictures after the first do.
 */
class EncodeCostTest {
    /** The runtime. */
    private val runtime = MediaRuntime.get()

    /** The process's CPU time, which counts GStreamer's threads as well as the JVM's. */
    private val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean

    @Test
    fun reportsWhatEachPictureEncoderCosts() {
        val report = mutableListOf("Encode cost on ${runtime.platform.os} ${runtime.platform.arch}, GStreamer ${runtime.version}:")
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

        println(report.joinToString("\n"))
    }

    private companion object {
        /** Pictures each still measurement encodes. */
        const val STILLS = 10
    }
}
