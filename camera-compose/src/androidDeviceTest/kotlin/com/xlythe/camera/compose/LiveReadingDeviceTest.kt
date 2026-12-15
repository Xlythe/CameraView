package com.xlythe.camera.compose

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xlythe.view.camera.CameraView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Barcodes, text and documents read from a real camera's frames, inside the analyzer, through
 * the backend the run names with `-e backend CAMERA2`, `CAMERA_X` or `LEGACY`: how long each
 * detector takes a frame, that the frames read are the preview's shape, so what's found lands
 * where the preview shows it, and that closing a detector while it reads ends the analysis
 * cleanly.
 *
 * Every result is a number logged under [TAG]; what the camera sees never leaves the device.
 */
@RunWith(AndroidJUnit4::class)
class LiveReadingDeviceTest {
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

    @Test
    fun eachCamerasFramesAreRead() {
        ActivityScenario.launch(ViewfinderActivity::class.java).use {
            for (facing in listOf("BACK", "FRONT")) {
                val session = openCamera(facing)
                val geometry = await("the preview's geometry") {
                    session.preview.value?.geometry?.value
                }
                for (detector in DETECTORS) {
                    val run = read(session, detector)
                    val previewAspect = aspect(geometry.crop.width, geometry.crop.height)
                    report(
                        "reading", "camera" to facing, "detector" to detector,
                        "frames" to run.frames, "msPerFrame" to "%.1f".format(run.millis),
                        "found" to run.found, "frame" to run.size,
                        "preview" to "${geometry.buffer.width}x${geometry.buffer.height}",
                        "previewCrop" to "%.0fx%.0f".format(
                            geometry.crop.width, geometry.crop.height),
                        "frameAspect" to "%.3f".format(run.aspect),
                        "previewAspect" to "%.3f".format(previewAspect))
                    assertTrue(run.frames >= 3, "$facing $detector: ${run.frames} frames")
                    // A frame of another shape than the preview's would place what's found away
                    // from where the preview shows it.
                    assertTrue(
                        abs(run.aspect - previewAspect) < 0.02f,
                        "$facing $detector: frames ${run.size}, preview ${geometry.crop}")
                }
            }
        }
    }

    @Test
    fun closingADetectorWhileItReadsEndsCleanly() {
        ActivityScenario.launch(ViewfinderActivity::class.java).use {
            val session = openCamera("BACK")
            val scanner = BarcodeScanner()
            val recognizer = TextRecognizer()
            val reads = AtomicInteger()
            val job = CoroutineScope(Dispatchers.Default).launch {
                session.analyzeFrames(FrameOptions(maxDimension = 640)) { frame ->
                    scanner.scan(frame)
                    if (TextRecognizer.availability(TextScript.LATIN) is Capability.Supported) {
                        recognizer.recognize(frame)
                    }
                    reads.incrementAndGet()
                }
            }
            await("frames read") { reads.get().takeIf { it >= 2 } }
            scanner.close()
            recognizer.close()
            val after = reads.get()
            await("frames read after closing") { reads.get().takeIf { it >= after + 3 } }
            runBlocking { job.cancelAndJoin() }
            report("closing", "readBefore" to after, "readAfter" to reads.get() - after)
            assertIs<CameraSessionState.Open>(session.state.value)
        }
    }

    /** What one window of reading saw. */
    private class Run(
        val frames: Int,
        val millis: Double,
        val found: Int,
        val size: String,
        val aspect: Float,
    )

    /** Reads [session]'s frames with [detector] for a window. */
    private fun read(session: CameraSession, detector: String): Run {
        val frames = AtomicInteger()
        val found = AtomicInteger()
        val busy = AtomicLong()
        val sizes = Collections.synchronizedSet(mutableSetOf<Pair<Int, Int>>())
        val scanner = BarcodeScanner()
        val recognizer = TextRecognizer()
        val finder = DocumentFinder()
        val latin = TextRecognizer.availability(TextScript.LATIN)
        val job = CoroutineScope(Dispatchers.Default).launch {
            session.analyzeFrames(FrameOptions(maxDimension = 640)) { frame ->
                val began = SystemClock.elapsedRealtimeNanos()
                val count = when (detector) {
                    "barcodes" -> scanner.scan(frame).size
                    "text" -> if (latin is Capability.Supported) {
                        recognizer.recognize(frame).lines.size
                    } else {
                        0
                    }
                    else -> if (finder.find(frame) != null) 1 else 0
                }
                busy.addAndGet(SystemClock.elapsedRealtimeNanos() - began)
                frames.incrementAndGet()
                found.addAndGet(count)
                // The frame's shape as the sensor reads it, which the preview's buffer is too.
                sizes += frame.width to frame.height
            }
        }
        // The first frame waits for the model to load.
        await("the first frame read") { frames.get().takeIf { it > 0 } }
        val before = frames.get()
        val busyBefore = busy.get()
        Thread.sleep(WINDOW_MILLIS)
        val read = frames.get() - before
        val millis = (busy.get() - busyBefore) / 1e6 / read.coerceAtLeast(1)
        runBlocking { job.cancelAndJoin() }
        scanner.close()
        recognizer.close()
        finder.close()
        val size = sizes.first()
        return Run(
            read, millis, found.get(), "${size.first}x${size.second}",
            aspect(size.first.toFloat(), size.second.toFloat()))
    }

    /** A shape's long side over its short one. */
    private fun aspect(width: Float, height: Float): Float =
        maxOf(width, height) / minOf(width, height)

    /** Opens [id] in the viewfinder, and returns the session once it's open. */
    private fun openCamera(id: String): CameraSession {
        val session = await("the session") { Scene.session }
        instrumentation.runOnMainSync { Scene.open(id) }
        assertIs<CameraSessionState.Open>(await("$id opens") { Scene.opened })
        Thread.sleep(SETTLE_MILLIS)
        return session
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
        const val TAG = "LiveReadingDevice"

        /** Each detector, by name. */
        val DETECTORS = listOf("barcodes", "text", "documents")

        /** How long anything gets to happen. */
        const val TIMEOUT_MILLIS = 20_000L

        /** How long a camera gets to settle after it opens. */
        const val SETTLE_MILLIS = 1_500L

        /** How long each measurement runs. */
        const val WINDOW_MILLIS = 4_000L
    }
}
