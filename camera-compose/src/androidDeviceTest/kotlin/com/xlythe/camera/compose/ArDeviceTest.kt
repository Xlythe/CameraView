package com.xlythe.camera.compose

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.xlythe.view.camera.CameraView
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * AR through the shared API on a phone with ARCore, through the backend the run names with
 * `-e backend CAMERA2`, `CAMERA_X` or `LEGACY`: the camera says it runs AR, AR starts and
 * tracks, a hit test finds a surface, an anchor placed there stays put and shows where the hit
 * was, depth comes, and the camera does everything again once AR ends. The default run checks a
 * stationary phone. With `-e moving true`, move sideways as the yellow ring appears. The flash is off and the
 * shutter silent; nothing is written. Runs once the camera permission is granted (`-g`), and
 * only where ARCore is installed.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 24)
class ArDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The test package, whose permissions the run grants or not. */
    private val context = instrumentation.targetContext

    /** The backend this run drives. */
    private val backend: CameraView.Backend = CameraView.Backend.valueOf(
        InstrumentationRegistry.getArguments().getString("backend") ?: "CAMERA2")

    private val moving = InstrumentationRegistry.getArguments().getString("moving") == "true"

    @Before
    fun setUp() {
        instrumentation.runOnMainSync {
            CameraView.setDefaultBackend(backend)
            Scene.reset()
            Scene.background = Color.Black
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
    fun arFindsSurfacesKeepsAnchorsAndMeasuresDepth() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val session = await("the session") { Scene.session }
            await("cameras are listed") { session.cameras.value.takeIf { it.isNotEmpty() } }
            try {
                val front = session.cameras.value.firstOrNull { it.facing == CameraFacing.FRONT }
                if (front != null) {
                    set { Scene.open(front.id.value) }
                    val opened = assertIs<CameraSessionState.Open>(await("the front opens") { Scene.opened })
                    assertEquals(Capability.Unsupported, opened.capabilities.ar)
                }
                val camera = session.cameras.value.first { it.facing == CameraFacing.BACK }
                set { Scene.open(camera.id.value) }
                val back = assertIs<CameraSessionState.Open>(await("the back opens") { Scene.opened })
                val view = await("the viewfinder shows the camera") { bridged(scenario) }
                set {
                    view.setShutterSoundEnabled(false)
                    view.flash = CameraView.Flash.OFF
                }
                assertEquals(backend, onMain { view.backend })
                // ARCore may take a moment to say whether it runs here.
                val ar = await("ARCore says whether it runs here") {
                    (session.state.value as? CameraSessionState.Open)?.capabilities?.ar
                        ?.takeUnless { it == Capability.Unavailable(UnavailableReason.Pending) }
                }
                assumeTrue("ARCore runs here: $ar", ar is Capability.Supported)
                // An inset asked for before AR stays off while AR runs, so its camera can't cost
                // ARCore the back camera, and comes back after.
                val inset = (back.capabilities.recordingInset as? Capability.Supported)?.value?.firstOrNull()
                report("inset", "camera" to inset)
                inset?.let { session.setRecordingInset(RecordingInset(it, INSET_BOUNDS)) }
                // Measured first, and judged once AR has ended, so a phone that can't track
                // still shows AR starting and the camera coming back.
                val notTracked = runBlocking { measure(session) }
                // The camera does everything again, on the backend it was on.
                val after = await("the camera is back") {
                    (session.state.value as? CameraSessionState.Open)
                        ?.takeIf { it.capabilities.photo is Capability.Supported }
                }
                assertEquals(Capability.Supported(Unit), after.capabilities.video)
                assertEquals(backend, onMain { view.backend })
                assertTrue(!onMain { view.isInAr })
                assertNull(notTracked, "AR tracks")
            } finally {
                session.setRecordingInset(null)
                set { Scene.camera = null }
            }
        }
    }

    /**
     * Stopping and restarting the activity while AR is running destroys the render thread's EGL
     * context and starts a fresh one; ARCore's shared SurfaceTexture must detach cleanly from the
     * old context so new frames keep arriving after resume instead of stalling on EGL errors.
     */
    @Test
    fun arResumesFramesAfterActivityStopAndStart() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val session = await("the session") { Scene.session }
            await("cameras are listed") { session.cameras.value.takeIf { it.isNotEmpty() } }
            try {
                val camera = session.cameras.value.first { it.facing == CameraFacing.BACK }
                set { Scene.open(camera.id.value) }
                assertIs<CameraSessionState.Open>(await("the back opens") { Scene.opened })
                val view = await("the viewfinder shows the camera") { bridged(scenario) }
                set {
                    view.setShutterSoundEnabled(false)
                    view.flash = CameraView.Flash.OFF
                }
                val ar = await("ARCore says whether it runs here") {
                    (session.state.value as? CameraSessionState.Open)?.capabilities?.ar
                        ?.takeUnless { it == Capability.Unavailable(UnavailableReason.Pending) }
                }
                assumeTrue("ARCore runs here: $ar", ar is Capability.Supported)
                runBlocking {
                    session.runAr { arSession ->
                        val before = withTimeoutOrNull(TIMEOUT_MILLIS) {
                            arSession.frame.filterNotNull().first { it.timestampNanos > 0L }
                        }
                        assertNotNull(before, "an AR frame arrives before stop")

                        scenario.moveToState(Lifecycle.State.CREATED)
                        delay(500)
                        scenario.moveToState(Lifecycle.State.RESUMED)

                        val after = withTimeoutOrNull(TIMEOUT_MILLIS) {
                            arSession.frame.filterNotNull().first {
                                it.timestampNanos > before.timestampNanos
                            }
                        }
                        report(
                            "resume",
                            "beforeNanos" to before.timestampNanos,
                            "afterNanos" to after?.timestampNanos,
                        )
                        assertNotNull(
                            after,
                            "new AR frames must keep arriving after ON_STOP -> ON_START",
                        )
                    }
                }
                await("the camera is back") {
                    (session.state.value as? CameraSessionState.Open)
                        ?.takeIf { it.capabilities.photo is Capability.Supported }
                }
            } finally {
                set { Scene.camera = null }
            }
        }
    }

    /** Runs AR and measures what it gives: null, or why it never tracked. */
    private suspend fun measure(session: CameraSession): String? {
        var notTracked: String? = null
        var finished = false
        val entered = SystemClock.elapsedRealtime()
        var seen: List<ArTracking> = emptyList()
        session.runAr { ar ->
            val started = SystemClock.elapsedRealtime()
            val inAr = assertIs<CameraSessionState.Open>(session.state.value).capabilities
            assertEquals(Capability.Unavailable(UnavailableReason.Combination), inAr.photo)
            assertEquals(Capability.Unavailable(UnavailableReason.Combination), inAr.video)
            val states = mutableListOf<ArTracking>().also { seen = it }
            val tracked = withTimeoutOrNull(TRACKING_MILLIS) {
                ar.frame.filterNotNull().first {
                    if (states.lastOrNull() != it.tracking) states += it.tracking
                    it.tracking == ArTracking.TRACKING
                }
            }
            val trackingMillis = SystemClock.elapsedRealtime() - started
            report("tracking", "millis" to trackingMillis, "seen" to seen,
                "lastFrameNanos" to ar.frame.value?.timestampNanos)
            if (tracked == null) {
                notTracked = "it went through $seen and never tracked"
                finished = true
                return@runAr
            }

            // Prefer a surface near the centre so a small movement keeps it in view.
            val points = (1..9).flatMap { row -> (1..9).map { Offset(it / 10f, row / 10f) } }
                .sortedBy { abs(it.x - 0.5f) + abs(it.y - 0.5f) }
            var hit: ArHit? = null
            var at = Offset.Zero
            val searching = SystemClock.elapsedRealtime()
            while (hit == null && SystemClock.elapsedRealtime() - searching < HIT_MILLIS) {
                for (point in points) {
                    hit = ar.hitTest(point)
                    if (hit != null) {
                        at = point
                        break
                    }
                }
                if (hit == null) delay(250)
            }
            val found = assertNotNull(hit, "a hit test finds a surface")
            val anchor = assertNotNull(ar.addAnchor(found.pose), "an anchor is placed")

            // Watch the anchor and the depth for a while.
            var origin: ArPose? = null
            var travel = 0f
            var projections = 0
            var samples = 0
            val expectsDepth = inAr.arDepth is Capability.Supported
            val watchMillis = if (moving) 20_000L else WATCH_MILLIS
            var first: ArPose? = null
            var drift = 0f
            var pointError = 0f
            var frames = 0
            var depthFrames = 0
            var depthAtHit: Float? = null
            var depthSize = ""
            var hitDepth = Float.NaN
            val watching = SystemClock.elapsedRealtime()
            var lastTimestamp = 0L
            while (SystemClock.elapsedRealtime() - watching < watchMillis) {
                val frame = ar.frame.value
                if (frame == null || frame.timestampNanos == lastTimestamp) {
                    delay(10)
                    continue
                }
                lastTimestamp = frame.timestampNanos
                frames++
                val tracked = frame.anchors.firstOrNull { it.anchor == anchor }
                val pose = tracked?.pose
                val point = tracked?.framePoint?.takeIf {
                    pose != null && frame.camera != null && it.x in 0f..1f && it.y in 0f..1f
                }
                Scene.arPoint = point
                if (point != null) {
                    val camera = checkNotNull(frame.camera)
                    val start = origin ?: camera.also { origin = it }
                    travel = max(travel, distance(start, camera))
                    projections++
                    if (projections == 1) report("ring", "moving" to moving)
                }
                if (pose != null) {
                    val start = first ?: pose.also { first = it }
                    drift = max(drift, distance(start, pose))
                    tracked.framePoint?.let {
                        pointError = max(pointError, max(abs(it.x - at.x), abs(it.y - at.y)))
                    }
                }
                val depth = frame.depth
                val camera = frame.camera
                if (depth != null) {
                    depthFrames++
                    depthSize = "${depth.width}x${depth.height}@${depth.frameBounds}"
                    if (point != null && camera != null && pose != null) {
                        depth.at(point)?.let {
                            samples++
                            depthAtHit = it
                            hitDepth = viewDepth(camera, pose)
                        }
                    }
                }
            }
            Scene.arPoint = null
            ar.removeAnchor(anchor)
            report(
                "ar", "moving" to moving, "travelMetres" to travel, "projections" to projections,
                "expectsDepth" to expectsDepth, "validDepthSamples" to samples, "trackingMillis" to trackingMillis, "hitAt" to at, "surface" to found.surface,
                "hitMetres" to found.distanceMetres, "frames" to frames,
                "anchorDriftMetres" to drift, "anchorFrameError" to pointError,
                "depthFrames" to depthFrames, "depthSize" to depthSize,
                "depthAtHitMetres" to depthAtHit, "hitViewDepthMetres" to hitDepth)
            finished = true
            // Return measurement failures so the caller still checks normal camera restoration.
            val maxDrift = if (moving) MAX_MOVING_DRIFT_METRES else MAX_DRIFT_METRES
            notTracked = when {
                frames <= 30 -> "Only $frames AR frames"
                first == null -> "The anchor was never tracked"
                drift >= maxDrift -> "Anchor drifted $drift m"
                projections < 30 -> "Only $projections in-frame anchor projections"
                moving && travel < 0.05f -> "Move the phone at least 5 cm after the ring appears"
                !moving && pointError >= MAX_FRAME_ERROR -> "Stationary projection moved by $pointError"
                expectsDepth && samples == 0 -> "No valid depth at the projected anchor"
                else -> null
            }
        }
        if (!finished) {
            val millis = SystemClock.elapsedRealtime() - entered
            report("stopped", "millis" to millis, "seen" to seen)
            return "AR ended on its own after $millis ms, through $seen"
        }
        return notTracked
    }

    /** How far apart two poses are, in metres. */
    private fun distance(a: ArPose, b: ArPose): Float {
        val dx = a.x - b.x
        val dy = a.y - b.y
        val dz = a.z - b.z
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    /** How far [point] is along the view direction of a camera at [camera], as depth measures. */
    private fun viewDepth(camera: ArPose, point: ArPose): Float {
        val m = camera.toMatrix()
        val dx = point.x - m[12]
        val dy = point.y - m[13]
        val dz = point.z - m[14]
        return -(m[8] * dx + m[9] * dy + m[10] * dz)
    }

    private fun bridged(scenario: ActivityScenario<ViewfinderActivity>): BridgedCameraView? {
        var view: BridgedCameraView? = null
        scenario.onActivity { view = (it as Activity).window.decorView.find() }
        return view?.takeIf { onMain { it.isOpen } }
    }

    private fun View.find(): BridgedCameraView? = when (this) {
        is BridgedCameraView -> this
        is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).find() }
        else -> null
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /** Runs [action] on the main thread and waits for it. */
    private fun set(action: () -> Unit) = instrumentation.runOnMainSync(action)

    /** Reads [read] on the main thread. */
    private fun <T> onMain(read: () -> T): T {
        var value: Result<T>? = null
        instrumentation.runOnMainSync { value = runCatching(read) }
        return assertNotNull(value).getOrThrow()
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

    /** Logs [what] with [fields], as one line of numbers. */
    private fun report(what: String, vararg fields: Pair<String, Any?>) {
        val line = fields.joinToString(" ") { (key, value) -> "$key=$value" }
        Log.i(TAG, "$what backend=$backend sdk=${Build.VERSION.SDK_INT} model=${Build.MODEL} $line")
    }

    private companion object {
        /** The tag every result is logged under. */
        const val TAG = "ArDeviceTest"

        /** How long anything gets to happen. */
        const val TIMEOUT_MILLIS = 15_000L

        /** How long AR gets to start tracking. */
        const val TRACKING_MILLIS = 30_000L

        /** Where an inset is asked for, in frame fractions. */
        val INSET_BOUNDS = Rect(0.55f, 0.6f, 0.95f, 0.9f)

        /** How long hit tests get to find a surface. */
        const val HIT_MILLIS = 20_000L

        /** How long the anchor and the depth are watched. */
        const val WATCH_MILLIS = 5_000L

        /** How far a still phone's anchor may wander, in metres. */
        const val MAX_DRIFT_METRES = 0.02f

        /** How far a moving phone's point-hit anchor may refine as ARCore updates its map. */
        const val MAX_MOVING_DRIFT_METRES = 0.05f

        /** How far, in frame coordinates, the anchor may show from where it was hit. */
        const val MAX_FRAME_ERROR = 0.02f
    }
}
