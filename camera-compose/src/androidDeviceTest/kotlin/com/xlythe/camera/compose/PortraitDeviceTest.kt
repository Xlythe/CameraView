package com.xlythe.camera.compose

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xlythe.view.camera.CameraView
import java.util.Collections
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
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

/**
 * The portrait contract on a device, with camera-view's detectors: ML Kit's face detection and
 * selfie segmenter, and MediaPipe's gesture recognizer where the run's APK carries its model,
 * `gesture_recognizer.task`, in its assets.
 */
@RunWith(AndroidJUnit4::class)
class PortraitContractDeviceTest : PortraitContract() {
    override fun blocking(block: suspend CoroutineScope.() -> Unit) = runBlocking(block = block)

    /** The test app, which the detectors read their models from. */
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    override fun decode(jpeg: ByteArray): Picture {
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size))
        val argb = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(argb, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return Picture(bitmap.width, bitmap.height, argb)
    }

    override val faceAvailability: Capability<Unit> = Capability.Supported(Unit)

    override val handAvailability: Capability<Unit> = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.N -> Capability.Unsupported
        context.assets.list("").orEmpty().contains("gesture_recognizer.task") ->
            Capability.Supported(Unit)
        else -> Capability.Unavailable(UnavailableReason.ModelMissing)
    }

    override val matteAvailability: Capability<Unit> = Capability.Supported(Unit)

    override fun log(line: String) {
        Log.i(TAG, "contract model=${Build.MODEL} sdk=${Build.VERSION.SDK_INT} $line")
    }

    private companion object {
        /** The tag every line is logged under. */
        const val TAG = "PortraitDevice"
    }
}

/**
 * The portrait detectors on a real camera's frames, through the backend the run names with
 * `-e backend CAMERA2`, `CAMERA_X` or `LEGACY`, back and front: how long each detector takes a
 * frame, how old its result is when it's ready, and that each result carries its frame's time.
 *
 * Every result is a number logged under [TAG]; no picture of what the camera sees leaves the
 * device.
 */
@RunWith(AndroidJUnit4::class)
class PortraitLiveDeviceTest {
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

    /** Each detector keeps up with each camera's frames, its results fresh and timed. */
    @Test
    fun eachDetectorReadsEachCamerasFrames() {
        ActivityScenario.launch(ViewfinderActivity::class.java).use {
            for (facing in listOf("BACK", "FRONT")) {
                val session = openCamera(facing)
                measure(session, facing, "faces", FaceDetector.availability) {
                    val detector = FaceDetector()
                    detector to { frame: CameraFrame ->
                        val found = detector.detect(frame)
                        found.timestampNanos to found.faces.size
                    }
                }
                measure(session, facing, "hands", HandDetector.availability) {
                    val detector = HandDetector()
                    detector to { frame: CameraFrame ->
                        val found = detector.detect(frame)
                        found.timestampNanos to found.hands.size
                    }
                }
                measure(session, facing, "matte", PersonSegmenter.availability) {
                    val segmenter = PersonSegmenter()
                    segmenter to { frame: CameraFrame ->
                        val matte = segmenter.segment(frame)
                        matte.timestampNanos to matte.width * matte.height
                    }
                }
            }
        }
    }

    /**
     * Runs the detector [make] gives over [session]'s frames for a window, where [availability]
     * says it can run, and reports and checks its times.
     */
    private fun measure(
        session: CameraSession,
        facing: String,
        what: String,
        availability: Capability<Unit>,
        make: () -> Pair<AutoCloseable, (CameraFrame) -> Pair<Long, Int>>,
    ) {
        if (availability !is Capability.Supported) {
            report(what, "camera" to facing, "availability" to availability)
            return
        }
        val (detector, read) = make()
        val millis = Collections.synchronizedList(mutableListOf<Double>())
        val ages = Collections.synchronizedList(mutableListOf<Long>())
        val found = Collections.synchronizedList(mutableListOf<Int>())
        val mismatched = Collections.synchronizedList(mutableListOf<Long>())
        detector.use {
            val job = CoroutineScope(Dispatchers.Default).launch {
                session.analyzeFrames(FrameOptions(maxDimension = 640)) { frame ->
                    val began = SystemClock.elapsedRealtimeNanos()
                    val (timestamp, count) = read(frame)
                    val done = SystemClock.elapsedRealtimeNanos()
                    millis += (done - began) / 1e6
                    // How old the result is as it's ready: the frame's age then. The frame's
                    // clock is the camera's, which on phones is the boot clock.
                    ages += (done - frame.timestampNanos) / 1_000_000
                    found += count
                    if (timestamp != frame.timestampNanos) mismatched += timestamp
                }
            }
            Thread.sleep(WINDOW_MILLIS)
            runBlocking { job.cancelAndJoin() }
        }
        val times = synchronized(millis) { millis.toList() }
        // The first read loads the model, which the rest don't.
        val steady = times.drop(1).sorted()
        val seenAges = synchronized(ages) { ages.drop(1).sorted() }
        report(
            what, "camera" to facing, "reads" to times.size,
            "firstMs" to times.firstOrNull()?.let { "%.1f".format(it) },
            "medianMs" to steady.median()?.let { "%.1f".format(it) },
            "p90Ms" to steady.percentile(0.9)?.let { "%.1f".format(it) },
            "medianAgeMs" to seenAges.median(), "p90AgeMs" to seenAges.percentile(0.9),
            "found" to synchronized(found) { found.groupingBy { it }.eachCount() })
        assertTrue(times.size >= MIN_READS, "$what $facing: ${times.size} reads")
        assertEquals(emptyList(), synchronized(mismatched) { mismatched.toList() })
        val oldest = seenAges.lastOrNull() ?: 0
        assertTrue(oldest < MAX_AGE_MILLIS, "$what $facing: a result $oldest ms old")
    }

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
            check(SystemClock.elapsedRealtime() < deadline) {
                "Timed out waiting until $description"
            }
            Thread.sleep(20)
        }
    }

    /** Logs one result as a line of fields. */
    private fun report(what: String, vararg fields: Pair<String, Any?>) {
        val line = fields.joinToString(" ") { (key, value) -> "$key=$value" }
        Log.i(TAG, "$what backend=$backend sdk=${Build.VERSION.SDK_INT} model=${Build.MODEL} $line")
    }

    /** The middle of a sorted list. */
    private fun <T> List<T>.median(): T? = getOrNull(size / 2)

    /** The value [share] of the way up a sorted list. */
    private fun <T> List<T>.percentile(share: Double): T? =
        if (isEmpty()) null else this[((size - 1) * share).toInt()]

    private companion object {
        /** The tag every result is logged under. */
        const val TAG = "PortraitDevice"

        /** How long anything gets to happen. */
        const val TIMEOUT_MILLIS = 15_000L

        /** How long a camera gets to settle after it opens. */
        const val SETTLE_MILLIS = 1_500L

        /** How long each detector runs. */
        const val WINDOW_MILLIS = 5_000L

        /** The fewest reads a detector makes in the window: about two a second. */
        const val MIN_READS = 10

        /** The oldest a result may be as it's ready: a detector that falls behind fails this. */
        const val MAX_AGE_MILLIS = 1_000L
    }
}
