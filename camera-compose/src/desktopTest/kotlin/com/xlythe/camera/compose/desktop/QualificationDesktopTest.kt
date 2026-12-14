package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CameraProvider
import com.xlythe.camera.compose.CameraSession
import com.xlythe.camera.compose.FrameCount
import com.xlythe.camera.compose.InterruptionDriver
import com.xlythe.camera.compose.QualificationConfig
import com.xlythe.camera.compose.QualificationHost
import com.xlythe.camera.compose.QualificationSource
import com.xlythe.camera.compose.QualificationSuite
import com.xlythe.camera.compose.ResourceSample
import com.xlythe.camera.compose.media.DesktopOs
import com.xlythe.camera.compose.media.MediaRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.io.File
import java.lang.management.ManagementFactory
import java.util.IdentityHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.ComparableTimeMark
import kotlin.time.TimeSource

/**
 * Qualifies this machine's desktop pipeline with [QualificationSuite]: the provider, GStreamer's
 * stream and the preview's frames, from the machine's own cameras or from two test patterns
 * standing in for them. Opt-in: `-Pcameraview.desktop.qualify=camera` or `=test-pattern`, and
 * `-Pcameraview.desktop.qualify.cycles=N` for a sustained run of N open and close cycles.
 *
 * The report goes to `build/reports/qualification/desktop-<os>-<source>.json`.
 */
class QualificationDesktopTest {
    @Test
    fun qualifyThisMachine() = runBlocking {
        val mode = System.getProperty(QUALIFY)
        assumeTrue("Set -P$QUALIFY=camera or test-pattern to run", mode != null)
        val source = when (mode) {
            "camera" -> QualificationSource.CAMERA
            "test-pattern" -> QualificationSource.TEST_PATTERN
            else -> error("-P$QUALIFY is camera or test-pattern, not $mode")
        }
        val runtime = MediaRuntime.get()
        val os = runtime.platform.os
        val provider: CameraProvider = when (source) {
            QualificationSource.CAMERA -> DesktopCameras.create()
            QualificationSource.TEST_PATTERN -> {
                val caps = TestPatternDevices.rawCaps(PATTERN_WIDTH to PATTERN_HEIGHT)
                // Live, so each streams at its caps' rate as a camera does; a solid colour, so the
                // source itself costs next to nothing and the figures are the pipeline's.
                val devices = TestPatternDevices(
                    runtime,
                    mapOf(
                        TestPatternDevices.record(os, 1, caps) to pattern(0xff3080c0),
                        TestPatternDevices.record(os, 2, caps) to pattern(0xffc08030),
                    ),
                )
                DesktopCameraProvider(GrantedSystem(os), devices, GstStreamFactory(runtime, devices))
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = CameraSession(provider, scope)
        try {
            val host = DesktopHost(session, source, os, runtime.version.toString())
            val cycles = System.getProperty(CYCLES)?.toInt() ?: QualificationConfig().openCloseCycles
            val report = QualificationSuite(host, QualificationConfig(openCloseCycles = cycles)).run()
            val file = File("build/reports/qualification/desktop-${os.name.lowercase()}-${source.reportName}.json")
            file.parentFile.mkdirs()
            file.writeText(report.toJson())
            println("Qualification ${if (report.passed) "passed" else "failed"}: ${file.absolutePath}")
            assertTrue(report.passed, report.toJson())
        } finally {
            session.close()
            scope.cancel()
            (provider as? AutoCloseable)?.close()
        }
    }

    /** A live test pattern of one [argb] colour. */
    private fun pattern(argb: Long) =
        "videotestsrc is-live=true pattern=solid-color foreground-color=0x${argb.toString(16)}"

    /** The machine as [QualificationSuite] drives it. */
    private class DesktopHost(
        override val session: CameraSession,
        override val source: QualificationSource,
        /** The OS the machine runs. */
        private val os: DesktopOs,
        /** GStreamer's version. */
        gstreamer: String,
    ) : QualificationHost {
        override val platform = "desktop"

        override val machine = mapOf(
            "os" to os.name,
            "osVersion" to System.getProperty("os.version"),
            "arch" to System.getProperty("os.arch"),
            "java" to System.getProperty("java.version"),
            "gstreamer" to gstreamer,
            "processors" to Runtime.getRuntime().availableProcessors().toString(),
        )

        override val noFrameCount = ""

        override val interruption: InterruptionDriver? = null

        override val noInterruption =
            "a desktop camera is interrupted only when another app takes it, which a test " +
                "pattern can't be and this run can't make a camera do"

        override val memoryMeasure = "resident set size"

        override val notes = listOf(
            "Frames are counted as they reach the preview from GStreamer; drawing them needs a " +
                "window, which this run doesn't open.",
        )

        override fun countFrames(clock: TimeSource.WithComparableMarks): FrameCount =
            PreviewFrames(session, clock)

        override fun collectGarbage() = System.gc()

        override fun resources() = ResourceSample(
            cpuNanos = (ManagementFactory.getOperatingSystemMXBean()
                as? com.sun.management.OperatingSystemMXBean)?.processCpuTime?.takeIf { it >= 0 },
            memoryBytes = residentBytes(os),
        )
    }

    /**
     * Counts the frames reaching the session's preview, whichever preview is showing: those that
     * came before counting began aren't counted, and a preview that shows up later counts from
     * its first frame. Polled every millisecond.
     */
    private class PreviewFrames(
        /** The session whose preview is counted. */
        private val session: CameraSession,
        /** The clock frames are stamped on. */
        private val clock: TimeSource.WithComparableMarks,
    ) : FrameCount {
        /** What each preview had received when counting met it: 0 for one that came later. */
        private val baselines = IdentityHashMap<DesktopPreview, Long>()

        /** What each preview has received since counting met it. */
        private val counted = IdentityHashMap<DesktopPreview, Long>()

        /** How many polls have run, all on [poller]. */
        private var polls = 0

        @Volatile
        override var frames = 0L
            private set

        @Volatile
        override var first: ComparableTimeMark? = null
            private set

        /** The polling thread, started last, once everything it reads is in place. */
        private val poller = Executors.newSingleThreadScheduledExecutor { Thread(it, "qualification-frames") }
            .apply { scheduleAtFixedRate(::poll, 0, 1, TimeUnit.MILLISECONDS) }

        /** Adds what the showing preview has received since the last poll. */
        private fun poll() {
            val preview = session.preview.value as? DesktopPreview
            if (preview != null) {
                val received = preview.frames.stats.received.get()
                val baseline = baselines.getOrPut(preview) { if (polls == 0) received else 0L }
                counted[preview] = received - baseline
                val total = counted.values.sum()
                frames = total
                if (total > 0 && first == null) first = clock.markNow()
            }
            polls++
        }

        override fun stop() {
            poller.shutdownNow()
            poller.awaitTermination(1, TimeUnit.SECONDS)
        }
    }

    private companion object {
        /** The system property, from -P, that turns the run on and names the frames' source. */
        const val QUALIFY = "cameraview.desktop.qualify"

        /** The system property, from -P, that sets how many open and close cycles run. */
        const val CYCLES = "cameraview.desktop.qualify.cycles"

        /** The test patterns' width: a webcam's 720p. */
        const val PATTERN_WIDTH = 1280

        /** The test patterns' height. */
        const val PATTERN_HEIGHT = 720

        /** The process's resident memory, as [os] counts it, or null where it can't be read. */
        fun residentBytes(os: DesktopOs): Long? = try {
            val pid = ProcessHandle.current().pid()
            val kb = when (os) {
                DesktopOs.LINUX -> File("/proc/self/status").readLines()
                    .first { it.startsWith("VmRSS:") }.filter(Char::isDigit).toLong()
                DesktopOs.MACOS -> run("ps", "-o", "rss=", "-p", "$pid").trim().toLong()
                DesktopOs.WINDOWS -> run("tasklist", "/FI", "PID eq $pid", "/FO", "CSV", "/NH")
                    .split("\",\"").last().filter(Char::isDigit).toLong()
            }
            kb * 1024
        } catch (e: Exception) {
            null
        }

        private fun run(vararg command: String): String {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            return process.inputStream.bufferedReader().readText().also { process.waitFor() }
        }
    }
}
