package com.xlythe.camera.compose

import android.Manifest
import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.FrameMetrics
import android.view.PixelCopy
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.xlythe.view.camera.CameraView
import org.junit.After
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The bridge on a real camera, through the backend the run names with `-e backend CAMERA2`,
 * `CAMERA_X` or `LEGACY`: frames arriving, the transform against camera-view's own, the front
 * and back cameras, switching, turning, the background, every camera released once the
 * activity has gone, and what the shared viewfinder costs.
 *
 * Everything is measured on the device and reported as numbers, under the log tag [TAG]. No
 * picture of what the camera sees leaves the device.
 */
@RunWith(AndroidJUnit4::class)
// PixelCopy of a window, which the fitted frames are measured from.
@SdkSuppress(minSdkVersion = 26)
class BridgeDeviceTest {
    /** What runs the test, and the activity's main thread. */
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The test package, whose camera permission the run grants or not. */
    private val context = instrumentation.targetContext

    /** The backend this run drives. */
    private val backend: CameraView.Backend = CameraView.Backend.valueOf(
        InstrumentationRegistry.getArguments().getString("backend") ?: "CAMERA2")

    /** A thread for PixelCopy's answers, since the test thread waits for them. */
    private val copies = HandlerThread("copies").apply { start() }

    @Before
    fun setUp() {
        instrumentation.runOnMainSync {
            CameraView.setDefaultBackend(backend)
            Scene.reset()
        }
    }

    @After
    fun tearDown() {
        try {
            // The activity has gone, and every camera with it.
            awaitCamerasReleased()
        } finally {
            instrumentation.runOnMainSync {
                Scene.reset()
                CameraView.setDefaultBackend(CameraView.Backend.AUTO)
            }
            copies.quitSafely()
        }
    }

    /**
     * Run without the permission, as after it was revoked, which ends the app's process: the open
     * says asking can still help, and the session never opens, until the permission is granted
     * again, when the same session opens the camera into the one surface.
     */
    @Test
    fun withoutPermissionTheOpenFailsUntilItIsGranted() {
        assumeFalse("the permission is granted", hasCameraPermission())
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val session = await("the session") { Scene.session }
            val states = watch(session)
            try {
                set { Scene.open("BACK") }
                val state = await("the open answers") { Scene.opened }
                assertEquals(
                    CameraSessionState.Failed(
                        CameraId("BACK"),
                        CameraFailure.PermissionDenied(PermissionStatus.REQUESTABLE)),
                    state)
                Thread.sleep(WARM_MILLIS)
                val withoutPermission = states.seen()

                // pm grant, through the instrumentation's own shell.
                instrumentation.uiAutomation.grantRuntimePermission(
                    context.packageName, Manifest.permission.CAMERA)
                val start = SystemClock.elapsedRealtime()
                set { Scene.open("BACK") }
                assertIs<CameraSessionState.Open>(await("open once granted") { Scene.opened })
                val openMillis = SystemClock.elapsedRealtime() - start
                val view = await("shown") { bridged(scenario) }
                val fps = framesPerSecond(scenario) { view.asTextureView() }.camera
                val textures = textureViews(scenario)
                report(
                    "permission", "state" to state,
                    "statesWithout" to withoutPermission.map { it::class.simpleName },
                    "openMillisOnceGranted" to openMillis, "fps" to fps,
                    "textureViews" to textures)
                assertTrue(
                    withoutPermission.none { it is CameraSessionState.Open },
                    "never open without the permission: $withoutPermission")
                assertTrue(fps >= MIN_FPS, "frames arrive once granted: $fps fps")
                assertEquals(1, textures, "one surface")
            } finally {
                states.stop()
            }
        }
    }

    /**
     * Holds the camera open until the run's host revokes the permission, which ends this
     * process. Only with `-e permissionLoss hold`: the host then checks that the camera service
     * holds nothing of the app's, and relaunches without the permission.
     */
    @Test
    fun holdsTheCameraUntilThePermissionIsRevoked() {
        assumeTrue(
            "asked for", InstrumentationRegistry.getArguments().getString("permissionLoss") == "hold")
        assumeTrue("the permission is granted", hasCameraPermission())
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            set { Scene.open("BACK") }
            assertIs<CameraSessionState.Open>(await("open") { Scene.opened })
            val view = await("shown") { bridged(scenario) }
            val fps = framesPerSecond(scenario) { view.asTextureView() }.camera
            // The host revokes the permission once it reads this.
            report("holding", "fps" to fps, "pid" to Process.myPid())
            Thread.sleep(HOLD_MILLIS)
            error("The permission was never revoked")
        }
    }

    /**
     * Each camera streams into the viewfinder through the backend asked for, cropped exactly as
     * camera-view crops it and fitted where the shared transform says. How alike its frames are
     * to camera-view's, as they are and mirrored, is reported: a camera facing something plain
     * can't tell them apart, so it isn't asserted.
     */
    @Test
    fun eachCameraStreamsWhereTheViewfinderPlacesIt() {
        assumeTrue("the permission is granted", hasCameraPermission())
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val cameras = await("cameras are listed") {
                Scene.session?.cameras?.value?.takeIf { it.isNotEmpty() }
            }
            for (camera in cameras.filter { it.facing != CameraFacing.EXTERNAL }) {
                val facing = CameraView.LensFacing.valueOf(camera.id.value)

                // camera-view's own CameraView first, for what it shows.
                set {
                    Scene.facing = facing
                    Scene.mode = Scene.Mode.CAMERA_VIEW
                }
                val alone = await("camera-view opens") { Scene.cameraView?.takeIf { it.isOpen } }
                assertEquals(backend, onMain { alone.backend })
                val aloneFps = framesPerSecond(scenario) { alone.asTextureView() }.camera
                val ownTransform = settledTransform { alone }
                val ownThumbnail = thumbnail(scenario, alone)

                // Then the session's viewfinder, cropping as camera-view does.
                set { Scene.open(camera.id.value) }
                val open = assertIs<CameraSessionState.Open>(
                    await("the session opens") { Scene.opened })
                val view = await("the viewfinder shows the camera") { bridged(scenario) }
                assertEquals(backend, onMain { view.backend })
                val fps = framesPerSecond(scenario) { view.asTextureView() }.camera
                assertTrue(fps >= MIN_FPS, "frames arrive: $fps fps")
                val transform = settledTransform { view }
                val transformError = cornerError(ownTransform, transform, view)
                val cropped = RectF(0f, 0f, view.width.toFloat(), view.height.toFloat())
                    .also { transform.mapRect(it) }
                val thumbnail = thumbnail(scenario, view)
                val geometry = assertNotNull(Scene.session?.preview?.value?.geometry?.value)

                // Then fitted: the frames end where the shared transform says, whatever the
                // backend did to stand them upright.
                set { Scene.contentScale = ContentScale.Fit }
                val (fitted, fitError) = awaitFitted(scenario, view)
                set { Scene.contentScale = ContentScale.Crop }
                awaitTrue("cropped again") {
                    onMain { view.asTextureView().getTransform(null) } == transform
                }

                report(
                    "camera",
                    "facing" to camera.facing,
                    "format" to "${open.format.resolution.width}x${open.format.resolution.height}",
                    "turn" to geometry.rotationDegrees,
                    "mirrored" to geometry.mirrored,
                    "zoom" to open.capabilities.zoomRatio,
                    "exposure" to open.capabilities.exposureCompensation,
                    "lenses" to open.camera.lenses.map { it.zoomRatio },
                    "cameraViewFps" to aloneFps,
                    "viewfinderFps" to fps,
                    "cropVsCameraViewPx" to transformError,
                    "croppedTo" to cropped.toShortString(),
                    "croppedExpected" to previewTransform(
                        geometry, Size(view.width.toFloat(), view.height.toFloat()),
                        ContentScale.Crop, Alignment.Center, LayoutDirection.Ltr)?.shown,
                    "fitEdgeErrorPx" to fitError,
                    "fitEdges" to edges,
                    "buffer" to geometry.buffer,
                    "bufferFitted" to fitted?.buffer,
                    "thumbnailR" to correlation(ownThumbnail, thumbnail),
                    "mirroredR" to correlation(ownThumbnail, mirror(thumbnail)),
                    "turnedR" to correlation(ownThumbnail, turnHalf(thumbnail)),
                )
                assertTrue(transformError < 1f, "cropped as camera-view crops: $transformError px")
                assertTrue(fitError < 3f, "fitted where the transform says: $fitError px")
                set { Scene.camera = null }
                await("closed") { Scene.session?.state?.value?.takeIf { it == CameraSessionState.Closed } }
            }
        }
    }

    /** Turning the display with the activity kept turns the frames and keeps the camera open. */
    @Test
    fun turningWithTheActivityKeptKeepsTheCameraOpen() {
        assumeTrue("the permission is granted", hasCameraPermission())
        ActivityScenario.launch(KeptViewfinderActivity::class.java).use { scenario ->
            set { Scene.open("BACK") }
            assertIs<CameraSessionState.Open>(await("open") { Scene.opened })
            val session = assertNotNull(Scene.session)
            val before = assertNotNull(session.preview.value?.geometry?.value)
            val states = watch(session)
            val start = SystemClock.elapsedRealtime()
            scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            val after = await("turned") {
                session.preview.value?.geometry?.value?.takeIf { it.rotationDegrees != before.rotationDegrees }
            }
            val turnMillis = SystemClock.elapsedRealtime() - start
            val view = assertNotNull(bridged(scenario))
            val fps = framesPerSecond(scenario) { view.asTextureView() }.camera
            set { Scene.contentScale = ContentScale.Fit }
            val (fitted, fitError) = awaitFitted(scenario, view)
            states.stop()
            scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
            val seen = states.seen()
            report(
                "turnKept", "turnBefore" to before.rotationDegrees, "turnAfter" to after.rotationDegrees,
                "turnMillis" to turnMillis, "fpsAfter" to fps, "fitEdgeErrorPx" to fitError,
                "fitEdges" to edges,
                "bufferBefore" to after.buffer, "bufferFitted" to fitted?.buffer,
                "states" to seen.map { it::class.simpleName })
            assertTrue(seen.all { it is CameraSessionState.Open }, "never interrupted: $seen")
            assertTrue(fps >= MIN_FPS, "frames arrive after the turn: $fps fps")
            assertTrue(fitError < 3f, "fitted where the transform says: $fitError px")
        }
    }

    /** Turning the display recreates a default activity, and the new session opens the camera. */
    @Test
    fun turningWithTheActivityRecreatedOpensTheCameraAgain() {
        assumeTrue("the permission is granted", hasCameraPermission())
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            set { Scene.open("BACK") }
            assertIs<CameraSessionState.Open>(await("open") { Scene.opened })
            val first = assertNotNull(Scene.session)
            val before = assertNotNull(first.preview.value?.geometry?.value)
            val start = SystemClock.elapsedRealtime()
            scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            val second = await("a new session") { Scene.session?.takeIf { it !== first } }
            await("open again") { second.state.value as? CameraSessionState.Open }
            val reopenMillis = SystemClock.elapsedRealtime() - start
            val after = assertNotNull(second.preview.value?.geometry?.value)
            val view = await("shown") { bridged(scenario) }
            val fps = framesPerSecond(scenario) { view.asTextureView() }.camera
            scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
            report(
                "turnRecreated", "turnBefore" to before.rotationDegrees,
                "turnAfter" to after.rotationDegrees, "reopenMillis" to reopenMillis,
                "fpsAfter" to fps, "oldSession" to first.state.value::class.simpleName)
            assertEquals(CameraSessionState.Closed, first.state.value, "the old session let go")
            assertTrue(fps >= MIN_FPS, "frames arrive after the turn: $fps fps")
        }
    }

    /**
     * The background interrupts the camera and lets other apps have it, and the camera streams
     * again once the app is back, as often as that happens, into the one surface.
     */
    @Test
    fun theBackgroundInterruptsTheCameraUntilTheAppReturns() {
        assumeTrue("the permission is granted", hasCameraPermission())
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            set { Scene.open("BACK") }
            assertIs<CameraSessionState.Open>(await("open") { Scene.opened })
            val session = assertNotNull(Scene.session)
            val view = await("shown") { bridged(scenario) }

            repeat(BACKGROUND_ROUNDS) { round ->
                scenario.moveToState(Lifecycle.State.CREATED)
                val interrupted = assertIs<CameraSessionState.Interrupted>(
                    await("interrupted") { session.state.value as? CameraSessionState.Interrupted })
                val releaseMillis = awaitCamerasReleased()

                val start = SystemClock.elapsedRealtime()
                scenario.moveToState(Lifecycle.State.RESUMED)
                await("open again") { session.state.value as? CameraSessionState.Open }
                val resumeMillis = SystemClock.elapsedRealtime() - start
                val fps = framesPerSecond(scenario) { view.asTextureView() }.camera
                val textures = textureViews(scenario)
                report(
                    "background", "round" to round, "reason" to interrupted.reason,
                    "releaseMillis" to releaseMillis, "resumeMillis" to resumeMillis,
                    "fpsAfter" to fps, "textureViews" to textures)
                assertEquals(InterruptionReason.BACKGROUND, interrupted.reason)
                assertTrue(fps >= MIN_FPS, "frames arrive after resuming: $fps fps")
                assertEquals(1, textures, "one surface, however often the app leaves")
            }
        }
    }

    /** One session switches between the cameras, each streaming the right way round. */
    @Test
    fun aSessionSwitchesBetweenTheCameras() {
        assumeTrue("the permission is granted", hasCameraPermission())
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val cameras = await("cameras are listed") {
                Scene.session?.cameras?.value?.takeIf { it.isNotEmpty() }
            }
            assumeTrue("a front and a back camera", cameras.size >= 2)
            val session = await("the session") { Scene.session }
            for (id in listOf("BACK", "FRONT", "BACK", "FRONT")) {
                val start = SystemClock.elapsedRealtime()
                set { Scene.open(id) }
                val open = assertIs<CameraSessionState.Open>(await("$id opens") { Scene.opened })
                val switchMillis = SystemClock.elapsedRealtime() - start
                val view = await("shown") { bridged(scenario) }
                val geometry = assertNotNull(session.preview.value?.geometry?.value)
                val fps = framesPerSecond(scenario) { view.asTextureView() }.camera
                val textures = textureViews(scenario)
                report(
                    "switch", "to" to id, "switchMillis" to switchMillis,
                    "turn" to geometry.rotationDegrees, "mirrored" to geometry.mirrored,
                    "fps" to fps, "textureViews" to textures)
                assertEquals(CameraId(id), open.camera.id)
                assertEquals(id == "FRONT", geometry.mirrored, "only the front camera is mirrored")
                assertEquals(CameraView.LensFacing.valueOf(id), onMain { view.lensFacing })
                assertTrue(fps >= MIN_FPS, "frames arrive: $fps fps")
                assertEquals(1, textures, "one surface, however often the camera switches")
            }
        }
    }

    /**
     * What the shared viewfinder costs: the same camera through camera-view's own CameraView, and
     * then through a session's viewfinder, with the camera's frame rate and the app's frames.
     * The two take turns, [COST_ROUNDS] times, so that a device warming up weighs on both.
     */
    @Test
    fun theViewfindersCost() {
        assumeTrue("the permission is granted", hasCameraPermission())
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val without = mutableListOf<Frames>()
            val with = mutableListOf<Frames>()
            repeat(COST_ROUNDS) { round ->
                set {
                    Scene.camera = null
                    Scene.facing = CameraView.LensFacing.BACK
                    Scene.mode = Scene.Mode.CAMERA_VIEW
                }
                val alone = await("camera-view opens") { Scene.cameraView?.takeIf { it.isOpen } }
                framesPerSecond(scenario) { alone.asTextureView() }
                without += framesPerSecond(scenario, MEASURE_MILLIS) { alone.asTextureView() }

                set { Scene.open("BACK") }
                assertIs<CameraSessionState.Open>(await("open") { Scene.opened })
                val view = await("shown") { bridged(scenario) }
                framesPerSecond(scenario) { view.asTextureView() }
                with += framesPerSecond(scenario, MEASURE_MILLIS) { view.asTextureView() }
                report("costRound", "round" to round, "without" to without.last(), "with" to with.last())
            }
            report("cost", "without" to mean(without), "with" to mean(with))
        }
    }

    /** The mean of each of [frames]' figures. */
    private fun mean(frames: List<Frames>) = Frames(
        camera = frames.map { it.camera }.average().toFloat(),
        app = frames.map { it.app }.average().toFloat(),
        meanMillis = frames.map { it.meanMillis }.average().toFloat(),
        p95Millis = frames.map { it.p95Millis }.average().toFloat(),
        late = frames.map { it.late }.average().toFloat(),
    )

    /** What a stretch of frames came to. */
    private data class Frames(
        /** Camera frames shown per second. */
        val camera: Float,
        /** Frames the app drew per second. */
        val app: Float,
        /** The app's mean frame time, CPU and GPU, in milliseconds. */
        val meanMillis: Float,
        /** The 95th percentile of it. */
        val p95Millis: Float,
        /** The share of the app's frames that missed their deadline. */
        val late: Float,
    )

    /** Counts camera frames as the texture shows them, and the app's frames, for [millis]. */
    private fun framesPerSecond(
        scenario: ActivityScenario<out Activity>,
        millis: Long = WARM_MILLIS,
        texture: () -> TextureView,
    ): Frames {
        val durations = mutableListOf<Long>()
        val late = intArrayOf(0)
        var window: Window? = null
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            val total = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            val deadline = if (Build.VERSION.SDK_INT >= 31) {
                metrics.getMetric(FrameMetrics.DEADLINE)
            } else {
                16_666_667L
            }
            synchronized(durations) {
                durations += total
                if (total > deadline) late[0]++
            }
        }
        scenario.onActivity {
            window = it.window
            it.window.addOnFrameMetricsAvailableListener(listener, Handler(copies.looper))
        }
        val stamps = mutableSetOf<Long>()
        val running = booleanArrayOf(true)
        val done = CountDownLatch(1)
        val callback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                val stamp = texture().surfaceTexture?.timestamp ?: 0L
                if (stamp != 0L) stamps += stamp
                if (running[0]) Choreographer.getInstance().postFrameCallback(this) else done.countDown()
            }
        }
        instrumentation.runOnMainSync { Choreographer.getInstance().postFrameCallback(callback) }
        Thread.sleep(millis)
        instrumentation.runOnMainSync { running[0] = false }
        done.await(1, TimeUnit.SECONDS)
        instrumentation.runOnMainSync { window?.removeOnFrameMetricsAvailableListener(listener) }
        val seconds = millis / 1000f
        val sorted = synchronized(durations) { durations.sorted() }
        return Frames(
            camera = stamps.size / seconds,
            app = sorted.size / seconds,
            meanMillis = if (sorted.isEmpty()) 0f else sorted.average().toFloat() / 1e6f,
            p95Millis = if (sorted.isEmpty()) 0f else sorted[(sorted.size - 1) * 95 / 100] / 1e6f,
            late = if (sorted.isEmpty()) 0f else synchronized(durations) { late[0] } / sorted.size.toFloat(),
        )
    }

    /** The texture's transform once the backend has stopped changing it. */
    private fun settledTransform(view: () -> CameraView): Matrix {
        var last = onMain { view().asTextureView().getTransform(null) }
        var stableSince = SystemClock.elapsedRealtime()
        val deadline = stableSince + TIMEOUT_MILLIS
        while (SystemClock.elapsedRealtime() - stableSince < 500) {
            check(SystemClock.elapsedRealtime() < deadline) { "The transform never settled" }
            Thread.sleep(50)
            val now = onMain { view().asTextureView().getTransform(null) }
            if (now != last) {
                last = now
                stableSince = SystemClock.elapsedRealtime()
            }
        }
        return last
    }

    /** How far apart, in pixels, two transforms put the view's corners. */
    private fun cornerError(expected: Matrix, actual: Matrix, view: View): Float {
        val corners = floatArrayOf(0f, 0f, view.width.toFloat(), 0f, 0f, view.height.toFloat(),
            view.width.toFloat(), view.height.toFloat())
        val a = corners.copyOf().also { expected.mapPoints(it) }
        val b = corners.copyOf().also { actual.mapPoints(it) }
        return a.indices.maxOf { abs(a[it] - b[it]) }
    }

    /**
     * Waits until the fitted frames on screen end where the shared transform puts them, and
     * returns the geometry they were measured against with the error, in pixels, last measured.
     * The geometry may change with the placement: captures follow what shows, and on the
     * emulator's back camera, Camera2 streams in the captures' shape. So the frames are held to
     * the geometry as it stands, for as long as the test waits for anything.
     */
    private fun awaitFitted(
        scenario: ActivityScenario<out Activity>,
        view: View,
    ): Pair<PreviewGeometry?, Float> {
        var fitted: PreviewGeometry? = null
        var error = Float.MAX_VALUE
        runCatching {
            awaitTrue("fitted") {
                val now = Scene.session?.preview?.value?.geometry?.value
                now?.let { fitError(scenario, view, it) }?.let {
                    fitted = now
                    error = it
                }
                error < 3f
            }
        }
        return fitted to error
    }

    /** The fitted frames' edges last measured, and where the shared transform puts them. */
    private var edges = ""

    /**
     * How far the edges of the fitted frames on screen are from where the shared transform puts
     * them, in pixels, or null while the frames still fill the view. Each edge is found walking
     * out from the view's centre to the first marker pixel, so that what the system draws over
     * the window's edges (a navigation bar's scrim) isn't taken for frames.
     */
    private fun fitError(
        scenario: ActivityScenario<out Activity>,
        view: View,
        geometry: PreviewGeometry,
    ): Float? {
        val (bitmap, origin) = capture(scenario, view)
        val expected = assertNotNull(
            previewTransform(
                geometry, Size(view.width.toFloat(), view.height.toFloat()), ContentScale.Fit,
                Alignment.Center, LayoutDirection.Ltr)).shown
        val midX = view.width / 2
        val midY = view.height / 2
        fun marker(x: Int, y: Int): Boolean {
            val pixel = bitmap.getPixel(origin[0] + x, origin[1] + y)
            return Color.red(pixel) > 230 && Color.green(pixel) < 30 && Color.blue(pixel) > 230
        }
        val top = (midY downTo 0).firstOrNull { marker(midX, it) }?.plus(1) ?: 0
        val bottom = (midY until view.height).firstOrNull { marker(midX, it) } ?: view.height
        val left = (midX downTo 0).firstOrNull { marker(it, midY) }?.plus(1) ?: 0
        val right = (midX until view.width).firstOrNull { marker(it, midY) } ?: view.width
        if (top == 0 && left == 0 && bottom == view.height && right == view.width) return null
        edges = "[$left,$top,$right,$bottom] expected=[${expected.left},${expected.top}," +
            "${expected.right},${expected.bottom}] view=${view.width}x${view.height}"
        return maxOf(
            abs(top - expected.top), abs(bottom - expected.bottom),
            abs(left - expected.left), abs(right - expected.right))
    }

    /** A small grey picture of what [view] shows, to compare two of; it never leaves the device. */
    private fun thumbnail(scenario: ActivityScenario<out Activity>, view: View): FloatArray {
        val (bitmap, origin) = capture(scenario, view)
        val region = Bitmap.createBitmap(bitmap, origin[0], origin[1], view.width, view.height)
        val small = Bitmap.createScaledBitmap(region, THUMBNAIL, THUMBNAIL, true)
        return FloatArray(THUMBNAIL * THUMBNAIL) {
            val pixel = small.getPixel(it % THUMBNAIL, it / THUMBNAIL)
            0.299f * Color.red(pixel) + 0.587f * Color.green(pixel) + 0.114f * Color.blue(pixel)
        }
    }

    /** The window as it shows now, and where [view] sits in it. */
    private fun capture(scenario: ActivityScenario<out Activity>, view: View): Pair<Bitmap, IntArray> {
        var window: Window? = null
        val origin = IntArray(2)
        scenario.onActivity {
            window = it.window
            view.getLocationInWindow(origin)
        }
        val decor = onMain { assertNotNull(window).decorView }
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        val done = CountDownLatch(1)
        var result = -1
        PixelCopy.request(assertNotNull(window), bitmap, { result = it; done.countDown() },
            Handler(copies.looper))
        assertTrue(done.await(5, TimeUnit.SECONDS) && result == PixelCopy.SUCCESS, "copied: $result")
        return bitmap to origin
    }

    /** The bridged CameraView, while the viewfinder shows one that streams. */
    private fun bridged(scenario: ActivityScenario<out Activity>): BridgedCameraView? {
        var view: BridgedCameraView? = null
        scenario.onActivity { view = it.window.decorView.find() }
        return view?.takeIf { onMain { it.isOpen } }
    }

    private fun View.find(): BridgedCameraView? = when (this) {
        is BridgedCameraView -> this
        is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).find() }
        else -> null
    }

    /** The distinct states a session goes through, as a thread watching it saw them. */
    private class Watched(
        /** The thread watching. */
        private val thread: Thread,
        /** What it has seen, guarded by itself. */
        private val states: MutableList<CameraSessionState>,
    ) {
        /** What the session has been so far. */
        fun seen(): List<CameraSessionState> = synchronized(states) { states.toList() }

        /** Stops watching. */
        fun stop() {
            thread.interrupt()
            thread.join()
        }
    }

    /** Watches [session]'s state change from now on. */
    private fun watch(session: CameraSession): Watched {
        val states = mutableListOf<CameraSessionState>()
        val thread = Thread {
            var last: CameraSessionState? = null
            while (!Thread.currentThread().isInterrupted) {
                val now = session.state.value
                if (now != last) synchronized(states) { states += now }
                last = now
                try {
                    Thread.sleep(5)
                } catch (e: InterruptedException) {
                    break
                }
            }
        }.apply { start() }
        return Watched(thread, states)
    }

    /** How many TextureViews the activity's window holds. */
    private fun textureViews(scenario: ActivityScenario<out Activity>): Int {
        var count = 0
        fun View.visit() {
            if (this is TextureView) count++
            if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).visit()
        }
        scenario.onActivity { it.window.decorView.visit() }
        return count
    }

    /**
     * Waits until the camera service says every camera is free for any app, and returns how long
     * that took.
     */
    private fun awaitCamerasReleased(): Long {
        val manager = assertNotNull(ContextCompat.getSystemService(context, CameraManager::class.java))
        val ids = manager.cameraIdList.toSet()
        val available = Collections.synchronizedSet(mutableSetOf<String>())
        val released = CountDownLatch(1)
        val callback = object : CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(cameraId: String) {
                available += cameraId
                if (available.containsAll(ids)) released.countDown()
            }

            override fun onCameraUnavailable(cameraId: String) {
                available -= cameraId
            }
        }
        val start = SystemClock.elapsedRealtime()
        manager.registerAvailabilityCallback(callback, Handler(copies.looper))
        try {
            assertTrue(
                released.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS),
                "every camera is released: ${available.toSet()} of $ids")
        } finally {
            manager.unregisterAvailabilityCallback(callback)
        }
        return SystemClock.elapsedRealtime() - start
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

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

    /** Waits until [condition] holds. */
    private fun awaitTrue(description: String, condition: () -> Boolean) {
        await(description) { if (condition()) Unit else null }
    }

    /** Logs one result as a line of fields. */
    private fun report(what: String, vararg fields: Pair<String, Any?>) {
        val line = fields.joinToString(" ") { (key, value) -> "$key=$value" }
        Log.i(TAG, "$what backend=$backend sdk=${Build.VERSION.SDK_INT} model=${Build.MODEL} $line")
    }

    private companion object {
        /** The tag every result is logged under. */
        const val TAG = "BridgeDeviceTest"

        /** How long anything gets to happen. */
        const val TIMEOUT_MILLIS = 15_000L

        /**
         * The fewest camera frames a second that count as streaming: an emulator's rendered scene
         * runs as slowly as 5, through camera-view's own CameraView as through the viewfinder.
         */
        const val MIN_FPS = 2f

        /** How long frames are counted to see that they arrive. */
        const val WARM_MILLIS = 2_000L

        /** How long frames are counted to compare costs. */
        const val MEASURE_MILLIS = 5_000L

        /** How long the camera is held for the host to revoke the permission. */
        const val HOLD_MILLIS = 60_000L

        /** How many times the app leaves for the background and comes back. */
        const val BACKGROUND_ROUNDS = 3

        /** How many times each way of showing the camera is measured for its cost. */
        const val COST_ROUNDS = 3

        /** A thumbnail's side, in pixels. */
        const val THUMBNAIL = 24

        /** How alike two thumbnails are, from -1 to 1. */
        fun correlation(a: FloatArray, b: FloatArray): Float {
            val meanA = a.average()
            val meanB = b.average()
            var ab = 0.0
            var aa = 0.0
            var bb = 0.0
            for (i in a.indices) {
                val da = a[i] - meanA
                val db = b[i] - meanB
                ab += da * db
                aa += da * da
                bb += db * db
            }
            return (ab / max(sqrt(aa * bb), 1e-9)).toFloat()
        }

        /** [thumbnail] mirrored left to right. */
        fun mirror(thumbnail: FloatArray): FloatArray =
            FloatArray(thumbnail.size) { thumbnail[(it / THUMBNAIL) * THUMBNAIL + THUMBNAIL - 1 - it % THUMBNAIL] }

        /** [thumbnail] turned a half turn. */
        fun turnHalf(thumbnail: FloatArray): FloatArray =
            FloatArray(thumbnail.size) { thumbnail[thumbnail.size - 1 - it] }
    }
}
