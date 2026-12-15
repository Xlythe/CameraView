package com.xlythe.camera.compose

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xlythe.view.camera.CameraView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Frame analysis through the bridge on a real camera, through the backend the run names with
 * `-e backend CAMERA2`, `CAMERA_X` or `LEGACY`: the frames' rate, size, turn and mirroring
 * against the preview's, their timestamps, what analysis costs the process in CPU, and how old
 * the frame a slow analyzer gets is.
 *
 * Every result is a number logged under [TAG]; no picture of what the camera sees leaves the
 * device.
 */
@RunWith(AndroidJUnit4::class)
class FrameAnalysisDeviceTest {
    /** What runs the test. */
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The backend this run drives. */
    private val backend: CameraView.Backend = CameraView.Backend.valueOf(
        InstrumentationRegistry.getArguments().getString("backend") ?: "CAMERA2")

    @Before
    fun setUp() {
        assumeTrue(
            "the permission is granted",
            ContextCompat.checkSelfPermission(
                instrumentation.targetContext, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED)
        instrumentation.runOnMainSync {
            CameraView.setDefaultBackend(backend)
            Scene.reset()
        }
    }

    @After
    fun tearDown() {
        instrumentation.runOnMainSync {
            Scene.reset()
            CameraView.setDefaultBackend(CameraView.Backend.AUTO)
        }
    }

    /**
     * Each camera's frames reach the analyzer as asked, turned and mirrored as its preview is,
     * with growing timestamps, at about the camera's rate; and what that costs in CPU.
     */
    @Test
    fun eachCameraFeedsTheAnalyzer() {
        ActivityScenario.launch(ViewfinderActivity::class.java).use {
            for (facing in listOf("BACK", "FRONT")) {
                val session = openCamera(facing)
                val idleCpu = cpuMillisPerSecond(WINDOW_MILLIS)
                for (format in FrameFormat.entries) {
                    val run = analyze(session, FrameOptions(format, maxDimension = 640))
                    val geometry = await("the preview's geometry") {
                        session.preview.value?.geometry?.value
                    }
                    report(
                        "frames", "camera" to facing, "format" to format,
                        "fps" to "%.1f".format(run.fps), "size" to run.size,
                        "preview" to "${geometry.buffer.width}x${geometry.buffer.height}",
                        "turn" to run.turns, "previewTurn" to geometry.rotationDegrees,
                        "mirrored" to run.mirrored, "previewMirrored" to geometry.mirrored,
                        "cpuMsPerS" to run.cpu, "idleCpuMsPerS" to idleCpu,
                        "analyzerMsAvg" to "%.2f".format(run.analyzerMillis))
                    assertTrue(run.fps >= MIN_FPS, "$facing $format: ${run.fps} fps")
                    assertTrue(run.longest <= 640, "$facing $format: ${run.size}")
                    // The frames show what the preview does, so they're its shape.
                    val previewShape = shape(geometry.buffer.width, geometry.buffer.height)
                    assertTrue(
                        abs(run.shape / previewShape - 1f) <= 0.02f,
                        "$facing $format: ${run.size} under ${geometry.buffer}")
                    assertEquals(setOf(geometry.rotationDegrees), run.turns, "$facing $format")
                    assertEquals(setOf(geometry.mirrored), run.mirrored, "$facing $format")
                    assertTrue(run.growing, "$facing $format: timestamps grow")
                }
            }
        }
    }

    /**
     * An analyzer that takes 300 ms a frame gets the camera's newest frame each time, not one
     * queued behind it, and the camera stays open and streaming.
     */
    @Test
    fun aSlowAnalyzerGetsTheNewestFrame() {
        ActivityScenario.launch(ViewfinderActivity::class.java).use {
            val session = openCamera("BACK")
            val ages = Collections.synchronizedList(mutableListOf<Long>())
            val gaps = Collections.synchronizedList(mutableListOf<Long>())
            var last = 0L
            val job = launchAnalysis(session, FrameOptions(maxDimension = 640)) { frame ->
                // The image timestamp's clock is the camera's; on phones it's the boot clock.
                ages += (SystemClock.elapsedRealtimeNanos() - frame.timestampNanos) / 1_000_000
                if (last != 0L) gaps += (frame.timestampNanos - last) / 1_000_000
                last = frame.timestampNanos
                Thread.sleep(SLOW_MILLIS)
            }
            Thread.sleep(WINDOW_MILLIS)
            runBlocking { job.cancelAndJoin() }
            val state = session.state.value
            val seenAges = synchronized(ages) { ages.toList() }
            val seenGaps = synchronized(gaps) { gaps.toList() }
            report(
                "slow", "analyzed" to seenAges.size, "agesMs" to seenAges,
                "gapsMs" to seenGaps, "state" to state::class.simpleName)
            assertIs<CameraSessionState.Open>(state)
            assertTrue(seenAges.size in 5..20, "${seenAges.size} frames in $WINDOW_MILLIS ms")
            // A frame queued behind the last would follow it by a frame interval. The newest
            // follows by about the call's length, less up to an interval, and the old camera API
            // stamps a frame when its callback gets it, which jitters.
            assertTrue(seenGaps.drop(1).all { it >= SLOW_MILLIS / 2 }, "gaps $seenGaps")
            if (seenAges.all { it in 0..1_000 }) {
                // A frame that waited behind the last call would be older than that call took:
                // the newest is only as old as the camera's own latency and one frame.
                assertTrue(seenAges.drop(1).all { it < SLOW_MILLIS }, "ages $seenAges")
            }
        }
    }

    /** Opens [id] in the viewfinder, and returns the session once it's open. */
    private fun openCamera(id: String): CameraSession {
        val session = await("the session") { Scene.session }
        instrumentation.runOnMainSync { Scene.open(id) }
        assertIs<CameraSessionState.Open>(await("$id opens") { Scene.opened })
        Thread.sleep(SETTLE_MILLIS)
        return session
    }

    /** What one window of analysis saw. */
    private class Run(
        val fps: Double,
        val size: String,
        val longest: Int,
        val shape: Float,
        val turns: Set<Int>,
        val mirrored: Set<Boolean>,
        val growing: Boolean,
        val cpu: Long,
        val analyzerMillis: Double,
    )

    /**
     * Analyzes [session]'s frames in [options] for a window, reading every byte of each frame as
     * a detector would, and returns what came.
     */
    private fun analyze(session: CameraSession, options: FrameOptions): Run {
        val stamps = Collections.synchronizedList(mutableListOf<Long>())
        val sizes = Collections.synchronizedSet(mutableSetOf<Pair<Int, Int>>())
        val turns = Collections.synchronizedSet(mutableSetOf<Int>())
        val mirrored = Collections.synchronizedSet(mutableSetOf<Boolean>())
        val busyNanos = AtomicLong()
        var scratch = ByteArray(0)
        val job = launchAnalysis(session, options) { frame ->
            val began = System.nanoTime()
            stamps += frame.timestampNanos
            sizes += frame.width to frame.height
            turns += frame.rotationDegrees
            mirrored += frame.mirrored
            for (plane in frame.planes) {
                if (scratch.size < plane.size) scratch = ByteArray(plane.size)
                plane.copyTo(scratch)
            }
            busyNanos.addAndGet(System.nanoTime() - began)
        }
        // The first frames come as camera-view sets its stream up.
        Thread.sleep(SETTLE_MILLIS)
        val counted = stamps.size
        val cpu = cpuMillisPerSecond(WINDOW_MILLIS)
        val frames = stamps.size - counted
        runBlocking { job.cancelAndJoin() }
        val all = synchronized(stamps) { stamps.toList() }
        val size = sizes.maxByOrNull { it.first * it.second } ?: (0 to 0)
        return Run(
            fps = frames * 1000.0 / WINDOW_MILLIS,
            size = "${size.first}x${size.second}",
            longest = maxOf(size.first, size.second),
            shape = shape(size.first, size.second),
            turns = turns.toSet(),
            mirrored = mirrored.toSet(),
            growing = all.zipWithNext().all { (a, b) -> b > a },
            cpu = cpu,
            analyzerMillis = busyNanos.get() / 1e6 / all.size.coerceAtLeast(1),
        )
    }

    /** A size's long side over its short one. */
    private fun shape(width: Int, height: Int): Float =
        maxOf(width, height).toFloat() / minOf(width, height).coerceAtLeast(1)

    /** Starts analyzing [session]'s frames with [analyzer], off the test thread. */
    private fun launchAnalysis(
        session: CameraSession,
        options: FrameOptions,
        analyzer: (CameraFrame) -> Unit,
    ): Job = CoroutineScope(Dispatchers.Default).launch { session.analyzeFrames(options, analyzer) }

    /** The process's CPU time over [millis], per second. */
    private fun cpuMillisPerSecond(millis: Long): Long {
        val before = Process.getElapsedCpuTime()
        Thread.sleep(millis)
        return (Process.getElapsedCpuTime() - before) * 1000 / millis
    }

    /** Waits until [read] gives something, and returns it. */
    private fun <T : Any> await(description: String, read: () -> T?): T {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MILLIS
        while (true) {
            read()?.let { return it }
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting until $description" }
            Thread.sleep(20)
        }
    }

    /** Logs one result as a line of fields. */
    private fun report(what: String, vararg fields: Pair<String, Any?>) {
        val line = fields.joinToString(" ") { (key, value) -> "$key=$value" }
        Log.i(TAG, "$what backend=$backend sdk=${Build.VERSION.SDK_INT} model=${Build.MODEL} $line")
    }

    private companion object {
        /** The tag every result is logged under. */
        const val TAG = "FrameAnalysisDevice"

        /** How long anything gets to happen. */
        const val TIMEOUT_MILLIS = 15_000L

        /** How long a camera gets to settle after it opens, and analysis after it starts. */
        const val SETTLE_MILLIS = 1_500L

        /** How long each measurement runs. */
        const val WINDOW_MILLIS = 4_000L

        /** How long the slow analyzer takes over each frame. */
        const val SLOW_MILLIS = 300L

        /** The fewest frames a second that count as streaming, as a dim room slows a camera. */
        const val MIN_FPS = 10.0
    }
}
