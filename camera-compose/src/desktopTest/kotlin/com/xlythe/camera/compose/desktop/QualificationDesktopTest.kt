package com.xlythe.camera.compose.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.LongByReference
import com.xlythe.camera.compose.CameraProvider
import com.xlythe.camera.compose.CameraSession
import com.xlythe.camera.compose.FrameCount
import com.xlythe.camera.compose.InterruptionDriver
import com.xlythe.camera.compose.QualificationConfig
import com.xlythe.camera.compose.QualificationHost
import com.xlythe.camera.compose.QualificationSource
import com.xlythe.camera.compose.QualificationSuite
import com.xlythe.camera.compose.ResourceSample
import com.xlythe.camera.compose.format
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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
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
        // Before anything streams, since Windows' rate is measured against a busy loop.
        val cpu = CpuClock(os)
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
                // Capturing as the shipped provider captures, without a microphone, so the
                // patterns record as a camera does.
                DesktopCameraProvider(
                    GrantedSystem(os), devices, GstStreamFactory(runtime, devices),
                    captures = { preview -> DesktopCameraCapture(runtime, preview, { null }) },
                )
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = CameraSession(provider, scope)
        try {
            val host = DesktopHost(session, source, os, runtime.version.toString(), cpu)
            val defaults = QualificationConfig()
            val cycles = System.getProperty(CYCLES)?.toInt() ?: defaults.openCloseCycles
            val sustained = System.getProperty(SUSTAINED)?.toInt()?.seconds ?: defaults.sustained
            val report = QualificationSuite(
                host, QualificationConfig(openCloseCycles = cycles, sustained = sustained)).run()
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
        /** The process's CPU time. */
        private val cpu: CpuClock,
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

        override val processors = Runtime.getRuntime().availableProcessors()

        override val memoryMeasure = "resident set size"

        override val notes = listOfNotNull(
            "Frames are counted as they reach the preview from GStreamer; drawing them needs a " +
                "window, which this run doesn't open.",
            cpu.note,
        )

        override fun countFrames(clock: TimeSource.WithComparableMarks): FrameCount =
            PreviewFrames(session, clock)

        override fun collectGarbage() = System.gc()

        override fun stall(duration: Duration) = Thread.sleep(duration.inWholeMilliseconds)

        // The desktop plays no sound as it records.
        override fun silence() = Unit

        override fun resources() = ResourceSample(
            cpuNanos = cpu.nanos(),
            memoryBytes = residentBytes(os),
            workNanos = (session.preview.value as? DesktopPreview)?.frames?.stats?.copyNanos?.get(),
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

    /**
     * The process's CPU time, across its threads. Windows charges CPU time a clock tick at a time,
     * to whichever thread runs at the tick, so a preview's short bursts read anywhere from none to
     * twice their cost; there it comes from the process's cycle count, which Windows keeps at each
     * switch between threads, at a rate measured against a busy loop, whose every tick it charges.
     */
    private class CpuClock(os: DesktopOs) {
        /** The JVM's view of the process. */
        private val bean = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean

        /** Windows' kernel32, where the cycle count is read, or null on other systems. */
        private val kernel32 = if (os == DesktopOs.WINDOWS) Native.load("kernel32", Kernel32::class.java) else null

        /** Cycles to a nanosecond of CPU time, or null where the cycle count isn't used. */
        private val cyclesPerNano: Double? = kernel32?.let { calibrate() }

        /** What the report says of how CPU time is read, where it isn't the usual way. */
        val note: String? = cyclesPerNano?.let {
            "CPU time comes from the process's cycle count, at ${format(it)} cycles a nanosecond " +
                "as measured against a busy loop: Windows charges CPU time a clock tick at a " +
                "time, which misreads a preview's short bursts."
        }

        /** The process's CPU time so far, in nanoseconds, or null where it can't be read. */
        fun nanos(): Long? {
            val rate = cyclesPerNano ?: return bean?.processCpuTime?.takeIf { it >= 0 }
            return cycles()?.let { (it / rate).toLong() }
        }

        /** The process's cycle count, or null where Windows doesn't give it. */
        private fun cycles(): Long? {
            val kernel = kernel32 ?: return null
            val count = LongByReference()
            return if (kernel.QueryProcessCycleTime(kernel.GetCurrentProcess(), count)) count.value else null
        }

        /** Spins for a second and counts the cycles to each nanosecond the ticks charge it. */
        private fun calibrate(): Double? {
            val bean = bean ?: return null
            val cpu0 = bean.processCpuTime
            val cycles0 = cycles() ?: return null
            val start = System.nanoTime()
            var spun = 0L
            while (System.nanoTime() - start < CALIBRATION_NANOS) spun++
            val cpu = (bean.processCpuTime - cpu0).toDouble()
            val cycles = (cycles() ?: return null) - cycles0
            // Each tick charges up to one tick's time wrongly, so a second's spin is read to 2%.
            return if (spun > 0 && cpu > 0 && cycles > 0) cycles / cpu else null
        }
    }

    /** The kernel32 calls that read a Windows process's cycle count. */
    internal interface Kernel32 : Library {
        /** A handle to this process, which needs no closing. */
        fun GetCurrentProcess(): Pointer

        /** Writes the cycles [process]'s threads have run to [cycles]; false where it can't. */
        fun QueryProcessCycleTime(process: Pointer, cycles: LongByReference): Boolean
    }

    private companion object {
        /** How long the busy loop runs that Windows' cycle rate is measured against. */
        const val CALIBRATION_NANOS = 1_000_000_000L

        /** The system property, from -P, that turns the run on and names the frames' source. */
        const val QUALIFY = "cameraview.desktop.qualify"

        /** The system property, from -P, that sets how many open and close cycles run. */
        const val CYCLES = "cameraview.desktop.qualify.cycles"

        /** How long the sustained recording runs, in seconds. */
        const val SUSTAINED = "cameraview.desktop.qualify.sustained"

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
