package com.xlythe.camera.compose.desktop

import com.sun.management.OperatingSystemMXBean
import com.xlythe.camera.compose.FrameFormat
import com.xlythe.camera.compose.FrameOptions
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * What analysis costs a 720p stream at 30 fps on the machine's GStreamer, in each layout: how
 * many of the stream's frames an analyzer that does nothing keeps up with, and the process's CPU
 * time a second beside the stream's own. Then how the preview fares beside an analyzer that takes
 * 300 ms a frame. Printed, for the numbers; keeping up is checked.
 */
class DesktopFrameCostTest {
    /** The process's CPU time. */
    private val os = ManagementFactory.getOperatingSystemMXBean() as OperatingSystemMXBean

    @Test
    fun a720pStreamKeepsUpInEveryLayoutAndThePreviewRunsOn() {
        PatternCamera(1280, 720, mirrored = false).use { camera ->
            Thread.sleep(SETTLE_MILLIS)
            val idle = window(camera) { 0 }
            println("desktop frames 1280x720 no analysis: ${idle.streamed} frames in $SECONDS s, CPU ${idle.cpuMillisPerSecond} ms/s")
            val modes = listOf(
                FrameOptions(FrameFormat.BGRA_8888),
                FrameOptions(FrameFormat.YUV_420),
                FrameOptions(FrameFormat.BGRA_8888, maxDimension = 640),
                FrameOptions(FrameFormat.YUV_420, maxDimension = 640),
            )
            for (options in modes) {
                val analyzed = AtomicInteger()
                val started = camera.source.start(options) { frame ->
                    frame.planes.first().size
                    analyzed.incrementAndGet()
                }
                Thread.sleep(SETTLE_MILLIS)
                val seen = window(camera) { analyzed.get() }
                started.close()
                println("desktop frames 1280x720 $options: ${seen.analyzed} of ${seen.streamed} frames in $SECONDS s, CPU ${seen.cpuMillisPerSecond} ms/s")
                assertTrue(seen.analyzed >= seen.streamed * 9 / 10, "$options: $seen")
            }
            val analyzed = AtomicInteger()
            val started = camera.source.start(FrameOptions()) {
                Thread.sleep(300)
                analyzed.incrementAndGet()
            }
            Thread.sleep(SETTLE_MILLIS)
            val slow = window(camera) { analyzed.get() }
            started.close()
            println("desktop frames 1280x720 300 ms analyzer: ${slow.analyzed} analyzed, preview ${slow.streamed} frames in $SECONDS s")
            assertTrue(slow.streamed >= idle.streamed * 9 / 10, "the preview starved: $slow, $idle")
        }
    }

    /** Counts frames streamed and [analyzed] over [SECONDS], and the CPU time spent. */
    private fun window(camera: PatternCamera, analyzed: () -> Int): Window {
        val streamed = camera.streamed
        val before = analyzed()
        val cpu = os.processCpuTime
        Thread.sleep(SECONDS * 1000L)
        return Window(
            camera.streamed - streamed,
            analyzed() - before,
            (os.processCpuTime - cpu) / 1_000_000 / SECONDS)
    }

    /** What one window saw. */
    private data class Window(val streamed: Int, val analyzed: Int, val cpuMillisPerSecond: Long)

    private companion object {
        /** How long each window counts for. */
        const val SECONDS = 3

        /** How long a change has to settle before a window. */
        const val SETTLE_MILLIS = 500L
    }
}
