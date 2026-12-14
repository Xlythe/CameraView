package com.xlythe.camera.compose.desktop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import com.xlythe.camera.compose.CameraSession
import com.xlythe.camera.compose.CameraSessionState
import com.xlythe.camera.compose.Viewfinder
import com.xlythe.camera.compose.media.DesktopOs
import com.xlythe.camera.compose.media.DesktopPlatform
import com.xlythe.camera.compose.media.MediaRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Measures the preview in a real window: a test-pattern camera through the provider, the
 * stream and a [Viewfinder] in a Compose window, at 720p and 1080p, as a webcam streams (live, 30
 * frames a second, YUY2 converted to BGRA) and as fast as the stream goes. Opt-in, since it opens
 * a window and runs for minutes: -Pcameraview.desktop.benchmark=<seconds per live run>.
 */
class PreviewBenchmark {
    @Test
    fun previewInAWindow() = runBlocking {
        val seconds = System.getProperty(BENCHMARK)?.toLongOrNull()
        assumeTrue("Set -P$BENCHMARK=<seconds> to run", seconds != null)
        val runtime = MediaRuntime.get()
        println("GStreamer ${runtime.version} on ${runtime.platform}, Java ${System.getProperty("java.version")}")
        for ((width, height) in listOf(1280 to 720, 1920 to 1080)) {
            measure(runtime, width, height, live = true, seconds = seconds!!)
            measure(runtime, width, height, live = false, seconds = UNTHROTTLED_SECONDS)
        }
    }

    /** Runs one camera of [width] by [height] in a window for [seconds] and prints what it did. */
    private suspend fun measure(runtime: MediaRuntime, width: Int, height: Int, live: Boolean, seconds: Long) {
        val os = runtime.platform.os
        val caps = TestPatternDevices.rawCaps(width to height)
        val record = TestPatternDevices.record(os, 1, caps)
        // A solid colour costs the test source least: on Windows on ARM, GStreamer draws its
        // moving patterns without SIMD, slower than a camera. What follows costs the same for
        // any picture.
        val devices = TestPatternDevices(
            runtime, mapOf(record to "videotestsrc is-live=$live pattern=solid-color foreground-color=0xff3080c0"))
        val provider = DesktopCameraProvider(GrantedSystem(os), devices, GstStreamFactory(runtime, devices))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = CameraSession(provider, scope)
        lateinit var window: ComposeWindow
        SwingUtilities.invokeAndWait {
            window = ComposeWindow().apply {
                setContent { Viewfinder(session, Modifier.fillMaxSize()) }
                setSize(WINDOW_WIDTH, WINDOW_HEIGHT)
                isVisible = true
            }
        }
        try {
            val open = assertIs<CameraSessionState.Open>(session.open(provider.cameras.value.single().id))
            val preview = assertIs<DesktopPreview>(session.preview.value)
            val stats = preview.frames.stats
            Thread.sleep(WARM_UP_MILLIS)
            val start = Sample.take(stats)
            var peak = start
            val samples = mutableListOf(start)
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
            while (System.nanoTime() < end) {
                Thread.sleep(SAMPLE_MILLIS)
                val sample = Sample.take(stats)
                samples += sample
                if (sample.rssKb > peak.rssKb) peak = sample
            }
            val last = samples.last()
            val elapsed = (last.nanos - start.nanos) / 1e9
            val received = last.received - start.received
            val drawnNew = last.drawn - start.drawn
            val draws = last.draws - start.draws
            println(
                ("%s %dx%d %s (%s): %.1f fps in, %.1f fps shown, %.1f%% dropped, copy %.0f µs avg / %.0f µs max, draw %.0f µs avg; " +
                    "RSS %d → %d MB (peak %d), heap %d → %d MB over %.0f s").format(
                        os, width, height, if (live) "live 30 fps YUY2" else "unthrottled YUY2",
                        window.renderApi, received / elapsed, drawnNew / elapsed,
                        100.0 * (last.dropped - start.dropped) / received.coerceAtLeast(1),
                        (last.copyNanos - start.copyNanos) / 1e3 / received.coerceAtLeast(1),
                        stats.copyMaxNanos.get() / 1e3,
                        (last.drawNanos - start.drawNanos) / 1e3 / draws.coerceAtLeast(1),
                        start.rssKb / 1024, last.rssKb / 1024, peak.rssKb / 1024,
                        start.heapKb / 1024, last.heapKb / 1024, elapsed))
            println("  ${open.format.resolution} RSS every ${SAMPLE_MILLIS / 1000} s (MB): " +
                samples.joinToString(" ") { (it.rssKb / 1024).toString() })
            assertTrue(drawnNew > 0, "nothing was shown")
        } finally {
            SwingUtilities.invokeAndWait { window.dispose() }
            session.close()
            scope.cancel()
            provider.close()
        }
    }

    /** The counters and the process's memory at one moment. */
    private data class Sample(
        val nanos: Long,
        val received: Long,
        val dropped: Long,
        val drawn: Long,
        val draws: Long,
        val copyNanos: Long,
        val drawNanos: Long,
        val rssKb: Long,
        val heapKb: Long,
    ) {
        companion object {
            fun take(stats: PreviewStats): Sample {
                val runtime = Runtime.getRuntime()
                return Sample(
                    System.nanoTime(), stats.received.get(), stats.dropped.get(), stats.drawn.get(),
                    stats.draws.get(), stats.copyNanos.get(), stats.drawNanos.get(), residentKb(),
                    (runtime.totalMemory() - runtime.freeMemory()) / 1024)
            }

            /** The process's resident memory, as the OS counts it. */
            fun residentKb(): Long {
                val pid = ProcessHandle.current().pid()
                return when (DesktopPlatform.current()?.os) {
                    DesktopOs.LINUX -> File("/proc/self/status").readLines()
                        .first { it.startsWith("VmRSS:") }.filter(Char::isDigit).toLong()
                    DesktopOs.MACOS -> run("ps", "-o", "rss=", "-p", "$pid").trim().toLong()
                    DesktopOs.WINDOWS -> run("tasklist", "/FI", "PID eq $pid", "/FO", "CSV", "/NH")
                        .split("\",\"").last().filter(Char::isDigit).toLong()
                    null -> 0
                }
            }

            private fun run(vararg command: String): String {
                val process = ProcessBuilder(*command).redirectErrorStream(true).start()
                return process.inputStream.bufferedReader().readText().also { process.waitFor() }
            }
        }
    }

    private companion object {
        /** The property that turns the benchmark on, in seconds per live run. */
        const val BENCHMARK = "cameraview.desktop.benchmark"

        /** How long each unthrottled run lasts. */
        const val UNTHROTTLED_SECONDS = 10L

        /** How long a run settles before it's measured. */
        const val WARM_UP_MILLIS = 3_000L

        /** How often memory is sampled. */
        const val SAMPLE_MILLIS = 5_000L

        /** The window's size, a typical laptop window. */
        const val WINDOW_WIDTH = 1280

        /** The window's height. */
        const val WINDOW_HEIGHT = 800
    }
}
