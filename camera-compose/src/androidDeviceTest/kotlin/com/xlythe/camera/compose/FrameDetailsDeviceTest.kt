package com.xlythe.camera.compose

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.ExifInterface
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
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
import java.io.File
import java.util.Collections
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What each analysis frame says of its capture, on a real camera through the backend the run
 * names with `-e backend CAMERA2`, `CAMERA_X` or `LEGACY`: its exposure time and ISO against the
 * Exif of a picture taken while the frames come, and how many frames a slow analyzer missed.
 *
 * Every result is a number logged under [TAG]; the picture is deleted once its Exif is read, and
 * nothing the camera sees leaves the device. The flash stays off and the shutter silent.
 */
@RunWith(AndroidJUnit4::class)
class FrameDetailsDeviceTest {
    /** What runs the test. */
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The backend this run drives. */
    private val backend: CameraView.Backend = CameraView.Backend.valueOf(
        InstrumentationRegistry.getArguments().getString("backend") ?: "CAMERA2")

    /** Whether the backend's camera reports each frame's exposure: all but the old API's. */
    private val reportsExposure: Boolean
        get() = backend != CameraView.Backend.LEGACY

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
     * The frames just before a picture say how they were exposed, and a picture taken then is
     * exposed about the same: the same light over the same sensor. A still may trade exposure
     * time for ISO, so their product, the light the sensor gathered for each frame, is held to
     * the picture's, and each alone is logged.
     */
    @Test
    fun framesSayHowTheyWereExposedAsThePictureDoes() {
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val session = openBack(scenario)
            val seen = Collections.synchronizedList(mutableListOf<Seen>())
            val job = launchAnalysis(session) { seen += Seen(it) }
            Thread.sleep(SETTLE_MILLIS)
            val file = File(instrumentation.targetContext.cacheDir, "frame-details.jpg")
            val taken = SystemClock.elapsedRealtimeNanos()
            try {
                runBlocking {
                    session.takePicture(
                        MediaDestination.File(file.path), PictureOptions(FlashMode.OFF))
                }
                val exif = ExifInterface(file.path)
                val pictureExposure =
                    exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
                val pictureIso = exif.getAttributeInt(ExifInterface.TAG_ISO_SPEED_RATINGS, 0)
                runBlocking { job.cancelAndJoin() }
                val frames = synchronized(seen) { seen.toList() }
                val before = frames.lastOrNull { it.timestampNanos <= taken }
                    ?: frames.first()
                report(
                    "exposure", "frames" to frames.size,
                    "frameExposureMs" to before.exposureNanos?.let { "%.3f".format(it / 1e6) },
                    "frameIso" to before.iso,
                    "frameFocusD" to before.focusDiopters,
                    "pictureExposureMs" to "%.3f".format(pictureExposure * 1e3),
                    "pictureIso" to pictureIso,
                    "exposureRatio" to before.exposureNanos?.let {
                        "%.3f".format(it / 1e9 / pictureExposure)
                    },
                    "isoRatio" to before.iso?.let { "%.3f".format(it.toDouble() / pictureIso) },
                    "lightRatio" to light(before)?.let {
                        "%.3f".format(it / (pictureExposure * pictureIso))
                    },
                    "framesWithExposure" to frames.count { it.exposureNanos != null },
                    "framesWithFocus" to frames.count { it.focusDiopters != null })
                if (reportsExposure) {
                    assertTrue(frames.all { it.exposureNanos != null && it.iso != null },
                        "every frame says how it was exposed")
                    assertTrue(pictureExposure > 0 && pictureIso > 0, "the picture's Exif says")
                    val ratio = light(before)!! / (pictureExposure * pictureIso)
                    assertTrue(ratio in 0.5..2.0, "frame against picture: $ratio")
                } else {
                    assertTrue(frames.all { it.exposureNanos == null && it.iso == null },
                        "the old camera API says nothing of a frame's exposure")
                    assertTrue(frames.all { it.focusDiopters == null })
                }
            } finally {
                runBlocking { job.cancelAndJoin() }
                file.delete()
            }
        }
    }

    /**
     * An analyzer that takes 300 ms a frame is told, with each frame after its first, how many
     * the camera captured meanwhile: about as many as fit in the gap between the two frames'
     * timestamps.
     */
    @Test
    fun aSlowAnalyzerIsToldHowManyFramesItMissed() {
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val session = openBack(scenario)
            val seen = Collections.synchronizedList(mutableListOf<Seen>())
            val job = launchAnalysis(session) {
                seen += Seen(it)
                Thread.sleep(SLOW_MILLIS)
            }
            Thread.sleep(WINDOW_MILLIS)
            runBlocking { job.cancelAndJoin() }
            val frames = synchronized(seen) { seen.toList() }
            val gapsMs = frames.zipWithNext { a, b ->
                (b.timestampNanos - a.timestampNanos) / 1_000_000
            }
            val dropped = frames.map { it.dropped }
            // Each gap holds the frames missed and the one that ended it.
            val intervalsMs = frames.zipWithNext { a, b ->
                (b.timestampNanos - a.timestampNanos) / 1e6 / (b.dropped + 1)
            }
            report(
                "drops", "analyzed" to frames.size, "dropped" to dropped, "gapsMs" to gapsMs,
                "frameIntervalMs" to intervalsMs.map { "%.1f".format(it) })
            assertTrue(frames.size >= 5, "${frames.size} frames")
            assertEquals(0, frames.first().dropped, "the first frame counts from itself")
            // A dim room slows a camera to 15 frames a second, which still misses two or more.
            assertTrue(dropped.drop(1).all { it >= 1 }, "$dropped while 300 ms each")
            // Each gap over the frames it held is the camera's frame interval, which stays put
            // once it's streaming: the first gap may span the stream settling as analysis starts.
            val settled = intervalsMs.drop(1)
            val median = settled.sorted()[settled.size / 2]
            assertTrue(median in 10.0..120.0, "a frame every $median ms")
            assertTrue(settled.all { it / median in 0.85..1.15 }, "intervals $intervalsMs")
        }
    }

    /**
     * Asked for the motion, each frame carries the gyroscope's and accelerometer's readings that
     * came since the last frame, each once, on the frames' clock and no later than the frame, with
     * gravity's full weight in the camera's axes.
     */
    @Test
    fun framesCarryTheMotionSinceTheLast() {
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val session = openBack(scenario)
            val seen = Collections.synchronizedList(
                mutableListOf<Pair<Long, List<MotionSample>>>())
            val job = CoroutineScope(Dispatchers.Default).launch {
                session.analyzeFrames(FrameOptions(maxDimension = 640, motion = true)) {
                    seen += it.timestampNanos to it.motion
                }
            }
            Thread.sleep(WINDOW_MILLIS)
            runBlocking { job.cancelAndJoin() }
            val frames = synchronized(seen) { seen.toList() }.drop(1)
            val readings = frames.flatMap { it.second }
            val gravity = readings.filter { it.type == MotionType.ACCELERATION }
            val turns = readings.filter { it.type == MotionType.ROTATION_RATE }
            val future = frames.count { (time, motion) -> motion.any { it.timestampNanos > time } }
            // A reading the sensors hand over after the frame it preceded comes with the next.
            val lateMs = frames.zipWithNext { last, frame ->
                frame.second.maxOfOrNull { (last.first - it.timestampNanos) / 1e6 } ?: 0.0
            }.filter { it >= 0 }
            val inOrder = MotionType.entries.all { type ->
                readings.filter { it.type == type }.zipWithNext()
                    .all { (a, b) -> a.timestampNanos < b.timestampNanos }
            }
            val weight = gravity.map { sqrt(it.x * it.x + it.y * it.y + it.z * it.z) }
            val mean = gravity.takeIf { it.isNotEmpty() }?.let { all ->
                listOf(all.map { it.x }.average(), all.map { it.y }.average(),
                    all.map { it.z }.average()).map { "%.2f".format(it) }
            }
            val seconds = (frames.last().first - frames.first().first) / 1e9
            val range = weight.takeIf { it.isNotEmpty() }?.let {
                "%.2f..%.2f".format(it.min(), it.max())
            }
            report(
                "motion", "frames" to frames.size,
                "gyroPerSecond" to "%.0f".format(turns.size / seconds),
                "accelPerSecond" to "%.0f".format(gravity.size / seconds),
                "afterTheirFrame" to future, "framesWithLateReadings" to lateMs.size,
                "latestMs" to lateMs.maxOrNull()?.let { "%.1f".format(it) },
                "gravityInCameraAxes" to mean, "weight" to range)
            assertTrue(frames.size >= 5, "${frames.size} frames")
            assertTrue(frames.all { it.second.isNotEmpty() }, "a frame without motion")
            assertEquals(0, future, "frames with readings after them")
            assertTrue(inOrder, "a reading handed over twice or out of order")
            assertTrue((lateMs.maxOrNull() ?: 0.0) < 100.0, "readings $lateMs ms late")
            assertTrue(turns.size / seconds >= 50 && gravity.size / seconds >= 25,
                "${turns.size} and ${gravity.size} readings in $seconds s")
            assertTrue(weight.average() in 8.8..10.8, "gravity weighs ${weight.average()}")
        }
    }

    /** What the analyzer read of one frame, inside its call. */
    private class Seen(frame: CameraFrame) {
        val timestampNanos = frame.timestampNanos
        val exposureNanos = frame.exposureTimeNanos
        val iso = frame.iso
        val focusDiopters = frame.focusDistanceDiopters
        val dropped = frame.droppedFrames
    }

    /** The light [seen] gathered, as exposure in seconds times ISO, or null where unknown. */
    private fun light(seen: Seen): Double? {
        val exposure = seen.exposureNanos ?: return null
        val iso = seen.iso ?: return null
        return exposure / 1e9 * iso
    }

    /** Opens the back camera, silent and without the flash, and returns the session once open. */
    private fun openBack(scenario: ActivityScenario<ViewfinderActivity>): CameraSession {
        val session = await("the session") { Scene.session }
        instrumentation.runOnMainSync { Scene.open("BACK") }
        assertIs<CameraSessionState.Open>(await("the camera opens") { Scene.opened })
        val view = await("the viewfinder shows the camera") { bridged(scenario) }
        instrumentation.runOnMainSync {
            view.setShutterSoundEnabled(false)
            view.flash = CameraView.Flash.OFF
        }
        Thread.sleep(SETTLE_MILLIS)
        return session
    }

    /** The viewfinder's camera-view, once its camera is open. */
    private fun bridged(scenario: ActivityScenario<out Activity>): BridgedCameraView? {
        var view: BridgedCameraView? = null
        scenario.onActivity { view = it.window.decorView.find() }
        val found = view ?: return null
        var open = false
        instrumentation.runOnMainSync { open = found.isOpen }
        return found.takeIf { open }
    }

    private fun View.find(): BridgedCameraView? = when (this) {
        is BridgedCameraView -> this
        is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).find() }
        else -> null
    }

    /** Starts analyzing [session]'s frames, at most 640 pixels a side, off the test thread. */
    private fun launchAnalysis(session: CameraSession, analyzer: (CameraFrame) -> Unit): Job =
        CoroutineScope(Dispatchers.Default).launch {
            session.analyzeFrames(FrameOptions(maxDimension = 640), analyzer)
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
        const val TAG = "FrameDetailsDevice"

        /** How long anything gets to happen. */
        const val TIMEOUT_MILLIS = 15_000L

        /** How long a camera gets to settle after it opens, and analysis after it starts. */
        const val SETTLE_MILLIS = 1_500L

        /** How long the slow analyzer runs. */
        const val WINDOW_MILLIS = 4_000L

        /** How long the slow analyzer takes over each frame. */
        const val SLOW_MILLIS = 300L
    }
}
