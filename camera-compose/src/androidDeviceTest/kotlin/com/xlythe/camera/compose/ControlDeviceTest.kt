package com.xlythe.camera.compose

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.compose.ui.geometry.Offset
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.xlythe.view.camera.CameraView
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The shared controls on a real camera, through the backend the run names with
 * `-e backend CAMERA2`, `CAMERA_X` or `LEGACY`: what each camera says it can set, each setting
 * read back from camera-view, the preview darkening and brightening with the exposure
 * compensation, a tap's focus and one that replaces it, every lens held in turn, and a switch of
 * cameras in the middle of a focus.
 *
 * Everything is reported as numbers under the log tag [TAG]. Nothing is captured. The torch is
 * never lit, since the flash stays dark on a shared device; turning it off is all that's asked.
 */
@RunWith(AndroidJUnit4::class)
// PixelCopy of a window, which the preview's brightness is read from.
@SdkSuppress(minSdkVersion = 26)
class ControlDeviceTest {
    /** What runs the test, and the activity's main thread. */
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The test package, whose permissions the run grants or not. */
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
        instrumentation.runOnMainSync {
            Scene.reset()
            CameraView.setDefaultBackend(CameraView.Backend.AUTO)
        }
        copies.quitSafely()
    }

    /**
     * Each camera's controls: what it says it can set, as camera-view says; each setter read back
     * from camera-view and the session; the preview's brightness at the darkest, no and the
     * brightest exposure compensation; and how long each setter takes.
     */
    @Test
    fun eachCameraTakesItsControls() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        withViewfinder { scenario, session ->
            for (camera in session.cameras.value.filter { it.facing != CameraFacing.EXTERNAL }) {
                val (open, view) = open(scenario, camera.id)
                val can = open.capabilities
                report(
                    "capabilities",
                    "facing" to camera.facing,
                    "lenses" to camera.lenses.joinToString("/") { "${it.zoomRatio}" },
                    "zoom" to can.zoomRatio.describe(),
                    "exposure" to can.exposureCompensation.describe(),
                    "focusPoint" to can.focusPoint.describe(),
                    "meteringPoint" to can.meteringPoint.describe(),
                    "focusLock" to can.focusLock.describe(),
                    "exposureLock" to can.exposureLock.describe(),
                    "torch" to can.torch.describe(),
                    "lensSelection" to can.lensSelection.describe())
                assertEquals(supportedIf(onMain { view.isFocusSupported }), can.focusPoint)
                assertEquals(supportedIf(onMain { view.isFocusSupported }), can.focusLock)
                assertEquals(
                    supportedIf(onMain { view.isExposureLockSupported }), can.exposureLock)
                assertEquals(supportedIf(onMain { view.hasFlash() }), can.torch)
                assertEquals(supportedIf(onMain { view.lenses.size > 1 }), can.lensSelection)
                assertEquals(CameraControls(), session.controls.value, "it opens at the defaults")

                (can.zoomRatio as? Capability.Supported)?.value?.let { range ->
                    val wide = thumbnail(scenario, view)
                    for (target in listOf(range.range.start, 2f, 1f)) {
                        val (applied, millis) = timed { session.setZoomRatio(target) }
                        assertEquals(applied, onMain { view.zoomRatio }, 0.01f)
                        assertEquals(applied, session.controls.value.zoomRatio)
                        val zoomedR = if (applied == 2f) {
                            Thread.sleep(SETTLE_MILLIS)
                            "%.2f".format(correlation(wide, thumbnail(scenario, view)))
                        } else {
                            null
                        }
                        report(
                            "zoom", "facing" to camera.facing, "asked" to target,
                            "applied" to applied, "ms" to millis, "against1xR" to zoomedR)
                    }
                }

                (can.exposureCompensation as? Capability.Supported)?.value?.let { range ->
                    val step = onMain { view.exposureCompensationStep }
                    val (darkest, none, brightest) =
                        listOf(range.range.start, 0f, range.range.endInclusive).map { target ->
                            val (applied, millis) =
                                timed { session.setExposureCompensation(target) }
                            assertEquals(applied, session.controls.value.exposureCompensation)
                            // CameraX reports an index once the camera confirms it, a frame or
                            // two on.
                            val index = (applied / step).roundToInt()
                            val confirmed = timed {
                                await("camera-view reports index $index") {
                                    onMain { view.exposureCompensation }.takeIf { it == index }
                                }
                            }.second
                            Thread.sleep(EXPOSURE_SETTLE_MILLIS)
                            val mean = thumbnail(scenario, view).average().toFloat()
                            report(
                                "exposure", "facing" to camera.facing, "asked" to target,
                                "applied" to applied, "ms" to millis, "confirmedMs" to confirmed,
                                "previewMean" to "%.1f".format(mean))
                            mean
                        }
                    // Only where the scene has light to shift and room to shift it in, and on a
                    // real camera: the emulator's takes a compensation without applying it.
                    if (none in LIT && !emulated) {
                        assertTrue(darkest < none && none < brightest,
                            "the preview darkens and brightens: $darkest, $none, $brightest")
                    }
                }

                if (can.focusLock is Capability.Supported) {
                    for (locked in listOf(true, false)) {
                        val (_, millis) = timed { session.setFocusLocked(locked) }
                        assertEquals(locked, onMain { view.isFocusLocked })
                        assertEquals(locked, session.controls.value.focusLocked)
                        report("focusLock", "facing" to camera.facing, "locked" to locked, "ms" to millis)
                    }
                }
                if (can.exposureLock is Capability.Supported) {
                    for (locked in listOf(true, false)) {
                        val (_, millis) = timed { session.setExposureLocked(locked) }
                        assertEquals(locked, onMain { view.isExposureLocked })
                        assertEquals(locked, session.controls.value.exposureLocked)
                        report(
                            "exposureLock", "facing" to camera.facing, "locked" to locked,
                            "ms" to millis)
                    }
                }
                if (can.torch is Capability.Supported) {
                    // Turned off only: the flash stays dark here.
                    timed { session.setTorchEnabled(false) }
                    assertEquals(false, onMain { view.isTorchEnabled })
                }
            }
        }
    }

    /**
     * Each camera's manual controls: what it says it can set, as camera-view says; ISO, exposure
     * time, focus distance and colour temperature each read back from camera-view; the preview
     * brighter at the highest ISO than at the lowest for one exposure time; and each handed back
     * to the camera with null.
     */
    @Test
    fun eachCameraTakesItsManualControls() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        withViewfinder { scenario, session ->
            for (camera in session.cameras.value.filter { it.facing != CameraFacing.EXTERNAL }) {
                val (open, view) = open(scenario, camera.id)
                val can = open.capabilities
                report(
                    "manualCapabilities",
                    "facing" to camera.facing,
                    "iso" to can.iso.describe(),
                    "exposureTime" to can.exposureTime.describe(),
                    "focusDistance" to can.focusDistance.describe(),
                    "colorTemperature" to can.colorTemperature.describe())
                val manual = onMain { view.isManualExposureSupported }
                assertEquals(manual, can.iso is Capability.Supported)
                assertEquals(manual, can.exposureTime is Capability.Supported)
                assertEquals(
                    onMain { view.isManualFocusSupported }, can.focusDistance is Capability.Supported)
                assertEquals(
                    onMain { view.isColorTemperatureSupported },
                    can.colorTemperature is Capability.Supported)

                (can.iso as? Capability.Supported)?.value?.let { isos ->
                    val times = (can.exposureTime as Capability.Supported).value.range
                    val time = timed { session.setExposureTime((1 / 60f).coerceIn(times)) }.first
                    val (darkest, brightest) =
                        listOf(isos.range.start, isos.range.endInclusive).map { target ->
                            val (applied, millis) = timed { session.setIso(target) }
                            assertEquals(applied?.roundToInt(), onMain { view.iso })
                            Thread.sleep(EXPOSURE_SETTLE_MILLIS)
                            val mean = thumbnail(scenario, view).average().toFloat()
                            report(
                                "iso", "facing" to camera.facing, "asked" to target,
                                "applied" to applied, "seconds" to time, "ms" to millis,
                                "previewMean" to "%.1f".format(mean))
                            mean
                        }
                    assertEquals(
                        session.controls.value.exposureTime?.let { (it * 1e9).roundToLong() },
                        onMain { view.getExposureTime(TimeUnit.NANOSECONDS) })
                    // Where either has light to tell apart, on a real camera.
                    if ((darkest in LIT || brightest in LIT) && !emulated) {
                        assertTrue(darkest < brightest, "brighter at a higher ISO: $darkest, $brightest")
                    }
                    timed { session.setIso(null) }
                    timed { session.setExposureTime(null) }
                    assertEquals(CameraView.ISO_AUTO, onMain { view.iso })
                    assertEquals(
                        CameraView.EXPOSURE_TIME_AUTO,
                        onMain { view.getExposureTime(TimeUnit.NANOSECONDS) })
                }

                (can.focusDistance as? Capability.Supported)?.value?.let { focus ->
                    val closest = onMain { view.minimumFocusDistance }
                    for (target in listOf(focus.distances.range.endInclusive, 0f)) {
                        val (applied, millis) = timed { session.setFocusDistance(target) }
                        val expected = if (focus.calibrated) applied else applied?.times(closest)
                        assertEquals(assertNotNull(expected), onMain { view.focusDistance }, 0.001f)
                        report(
                            "focusDistance", "facing" to camera.facing,
                            "calibrated" to focus.calibrated, "asked" to target,
                            "applied" to applied, "ms" to millis)
                    }
                    timed { session.setFocusDistance(null) }
                    assertEquals(CameraView.FOCUS_DISTANCE_AUTO, onMain { view.focusDistance })
                }

                (can.colorTemperature as? Capability.Supported)?.value?.let { kelvins ->
                    for (target in listOf(3000f, 7000f).map { it.coerceIn(kelvins.range) }) {
                        val (applied, millis) = timed { session.setColorTemperature(target) }
                        assertEquals(applied?.roundToInt(), onMain { view.colorTemperature })
                        report(
                            "colorTemperature", "facing" to camera.facing, "asked" to target,
                            "applied" to applied, "ms" to millis)
                    }
                    timed { session.setColorTemperature(null) }
                    assertEquals(CameraView.COLOR_TEMPERATURE_AUTO, onMain { view.colorTemperature })
                }
                assertEquals(CameraControls(), session.controls.value, "all automatic again")
            }
        }
    }

    /**
     * A tap's focus on each camera, answered with whether it converged and how long that took,
     * and a second asked at once after a first, which answers the first false.
     */
    @Test
    fun aFocusIsAnsweredAndOneReplacedIsToldSo() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        withViewfinder { scenario, session ->
            for (camera in session.cameras.value.filter { it.facing != CameraFacing.EXTERNAL }) {
                val (open, _) = open(scenario, camera.id)
                val can = open.capabilities
                if (can.focusPoint !is Capability.Supported &&
                    can.meteringPoint !is Capability.Supported) {
                    report("focus", "facing" to camera.facing, "skipped" to "noFocusOrMetering")
                    continue
                }
                val (converged, millis) = timed { session.focusAt(Offset(0.5f, 0.5f)) }
                if (can.focusPoint !is Capability.Supported) {
                    assertEquals(false, converged, "a camera that only meters answers false")
                }
                // The second replaces the first only where the first is still focusing as the
                // second reaches the camera, which a quick camera may already have answered, so
                // what's checked here is that both are answered; the replacing itself is the
                // host tests'.
                val (replaced, replacing) = runBlocking {
                    val first = async { timedNow { session.focusAt(Offset(0.3f, 0.3f)) } }
                    delay(REPLACE_AFTER_MILLIS)
                    val second = async { timedNow { session.focusAt(Offset(0.7f, 0.7f)) } }
                    first.await() to second.await()
                }
                assertTrue(millis < FOCUS_ANSWER_MILLIS, "answered in $millis ms")
                assertTrue(replaced.second < FOCUS_ANSWER_MILLIS, "answered in ${replaced.second} ms")
                assertTrue(replacing.second < FOCUS_ANSWER_MILLIS, "answered in ${replacing.second} ms")
                report(
                    "focus", "facing" to camera.facing,
                    "focusPoint" to can.focusPoint.describe(), "converged" to converged,
                    "ms" to millis, "firstConverged" to replaced.first,
                    "firstMs" to replaced.second,
                    "replacingConverged" to replacing.first, "replacingMs" to replacing.second)
            }
        }
    }

    /**
     * Every lens of each camera that offers a choice, held in turn: the zoom held at its ratio,
     * zooming unavailable meanwhile, the preview streaming throughout, and zooming back once let
     * go.
     */
    @Test
    fun eachLensCanBeHeld() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        withViewfinder { scenario, session ->
            var held = 0
            for (camera in session.cameras.value.filter { it.facing != CameraFacing.EXTERNAL }) {
                val (open, view) = open(scenario, camera.id)
                if (open.capabilities.lensSelection !is Capability.Supported) {
                    report("lens", "facing" to camera.facing, "skipped" to "oneLens")
                    continue
                }
                val lenses = assertIs<CameraSessionState.Open>(session.state.value).camera.lenses
                for (lens in lenses) {
                    val (_, millis) = timed { session.setLens(lens) }
                    assertEquals(lens.zoomRatio, onMain { view.lens?.zoomRatio })
                    assertEquals(
                        CameraControls(zoomRatio = lens.zoomRatio, lens = lens),
                        session.controls.value)
                    val zoom = await("zooming is unavailable") {
                        (session.state.value as? CameraSessionState.Open)?.capabilities?.zoomRatio
                            ?.takeIf { it is Capability.Unavailable }
                    }
                    assertEquals(Capability.Unavailable(UnavailableReason.Combination), zoom)
                    val streaming = await("the preview streams") {
                        session.preview.value?.geometry?.value?.takeIf { onMain { view.isOpen } }
                    }
                    Thread.sleep(SETTLE_MILLIS)
                    report(
                        "lens", "facing" to camera.facing, "held" to lens.zoomRatio,
                        "ms" to millis, "viewZoom" to onMain { view.zoomRatio },
                        "buffer" to "${streaming.buffer.width}x${streaming.buffer.height}",
                        "previewMean" to "%.1f".format(thumbnail(scenario, view).average()))
                    held++
                }
                timed { session.setLens(null) }
                assertEquals(null, onMain { view.lens })
                await("zooming is back") {
                    (session.state.value as? CameraSessionState.Open)?.capabilities?.zoomRatio
                        ?.takeIf { it is Capability.Supported }
                }
            }
            report("lenses", "held" to held)
        }
    }

    /**
     * Switching cameras in the middle of a focus ends it, as the camera it was for closes, and the
     * new camera opens at the defaults, whatever the last was set to.
     */
    @Test
    fun switchingCamerasMidAdjustmentStartsTheNextAtTheDefaults() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        withViewfinder { scenario, session ->
            val cameras = session.cameras.value.filter { it.facing != CameraFacing.EXTERNAL }
            assumeTrue("there are two cameras", cameras.size >= 2)
            val (first, _) = open(scenario, cameras[0].id)
            val can = first.capabilities
            (can.zoomRatio as? Capability.Supported)?.let { runBlocking { session.setZoomRatio(2f) } }
            (can.exposureCompensation as? Capability.Supported)?.value?.let {
                runBlocking { session.setExposureCompensation(it.range.endInclusive) }
            }
            if (can.exposureLock is Capability.Supported) {
                runBlocking { session.setExposureLocked(true) }
            }
            val focusing = runBlocking {
                val focus = async { runCatching { session.focusAt(Offset(0.5f, 0.5f)) } }
                delay(REPLACE_AFTER_MILLIS)
                set { Scene.open(cameras[1].id.value) }
                focus.await()
            }
            val outcome = focusing.exceptionOrNull()?.let {
                assertIs<ControlException>(it).failure
            } ?: focusing.getOrNull()
            // Answered either way: by the camera, if it was quicker than the switch, or as closed.
            assertTrue(
                outcome == ControlFailure.CameraClosed || outcome is Boolean,
                "the focus ended with $outcome")

            assertIs<CameraSessionState.Open>(await("the next camera opens") { Scene.opened })
            val view = await("the viewfinder shows it") { bridged(scenario) }
            Thread.sleep(SETTLE_MILLIS)
            assertEquals(CameraControls(), session.controls.value)
            assertEquals(1f, onMain { view.zoomRatio }, 0.01f)
            await("camera-view reports no exposure compensation") {
                onMain { view.exposureCompensation }.takeIf { it == 0 }
            }
            assertEquals(false, onMain { view.isExposureLocked })
            report(
                "switch", "from" to cameras[0].facing, "to" to cameras[1].facing,
                "focusEndedWith" to outcome)
        }
    }

    /** Whether this runs on the emulator, whose camera is a scene of its own. */
    private val emulated = Build.MODEL.startsWith("sdk_gphone")

    /** Runs [block] against the session and returns what it returned and how long it took. */
    private fun <T> timed(block: suspend () -> T): Pair<T, Long> = runBlocking { timedNow(block) }

    /** Runs [block] and returns what it returned and how many milliseconds it took. */
    private suspend fun <T> timedNow(block: suspend () -> T): Pair<T, Long> {
        val started = SystemClock.elapsedRealtimeNanos()
        val value = block()
        return value to (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000
    }

    /** Shows a viewfinder, runs [block] with it, and closes the camera after. */
    private fun withViewfinder(block: (ActivityScenario<ViewfinderActivity>, CameraSession) -> Unit) {
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val session = await("the session") { Scene.session }
            await("cameras are listed") { session.cameras.value.takeIf { it.isNotEmpty() } }
            try {
                block(scenario, session)
            } finally {
                set { Scene.camera = null }
                await("closed") { session.state.value.takeIf { it == CameraSessionState.Closed } }
            }
        }
    }

    /**
     * Opens [id] in the viewfinder, silences its sounds and turns its flash off, and waits for
     * its preview to settle.
     */
    private fun open(
        scenario: ActivityScenario<ViewfinderActivity>,
        id: CameraId,
    ): Pair<CameraSessionState.Open, BridgedCameraView> {
        set { Scene.open(id.value) }
        val open = assertIs<CameraSessionState.Open>(await("the session opens") { Scene.opened })
        val view = await("the viewfinder shows the camera") { bridged(scenario) }
        set {
            view.setShutterSoundEnabled(false)
            view.flash = CameraView.Flash.OFF
        }
        assertEquals(backend, onMain { view.backend })
        Thread.sleep(SETTLE_MILLIS)
        return open to view
    }

    /** What [view] shows now, as a small grey picture. */
    private fun thumbnail(scenario: ActivityScenario<out Activity>, view: View): FloatArray {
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
        val region = Bitmap.createBitmap(bitmap, origin[0], origin[1], view.width, view.height)
        val small = Bitmap.createScaledBitmap(region, THUMBNAIL, THUMBNAIL, true)
        return FloatArray(THUMBNAIL * THUMBNAIL) {
            val pixel = small.getPixel(it % THUMBNAIL, it / THUMBNAIL)
            0.299f * Color.red(pixel) + 0.587f * Color.green(pixel) + 0.114f * Color.blue(pixel)
        }.also {
            small.recycle()
            region.recycle()
            bitmap.recycle()
        }
    }

    /** Pearson's r between two pictures of one size. */
    private fun correlation(a: FloatArray, b: FloatArray): Double {
        val meanA = a.average()
        val meanB = b.average()
        var covariance = 0.0
        var varianceA = 0.0
        var varianceB = 0.0
        for (i in a.indices) {
            val da = a[i] - meanA
            val db = b[i] - meanB
            covariance += da * db
            varianceA += da * da
            varianceB += db * db
        }
        return if (varianceA == 0.0 || varianceB == 0.0) 0.0 else
            covariance / kotlin.math.sqrt(varianceA * varianceB)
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
        const val TAG = "ControlDeviceTest"

        /** How long anything gets to happen. */
        const val TIMEOUT_MILLIS = 15_000L

        /** How long a camera's preview gets to settle, its exposure and focus with it. */
        const val SETTLE_MILLIS = 1_500L

        /** How long the preview's exposure gets to follow a new compensation. */
        const val EXPOSURE_SETTLE_MILLIS = 1_000L

        /** How long after a focus a second is asked for, to replace it. */
        const val REPLACE_AFTER_MILLIS = 30L

        /** The longest a focus may take to be answered, camera-view's wait and some. */
        const val FOCUS_ANSWER_MILLIS = 5_000L

        /** A thumbnail's side, in pixels. */
        const val THUMBNAIL = 24

        /** A preview bright enough to darken and dark enough to brighten, on a 0 to 255 scale. */
        val LIT = 20f..235f

        /** Supported where [supported], and otherwise unsupported. */
        fun supportedIf(supported: Boolean): Capability<Unit> =
            if (supported) Capability.Supported(Unit) else Capability.Unsupported

        /** As a report gives it. */
        fun Capability<*>.describe(): String = when (this) {
            is Capability.Supported -> when (val value = value) {
                is SupportedRange ->
                    "${value.range.start}..${value.range.endInclusive}/${value.step}"
                else -> "yes"
            }
            Capability.Unsupported -> "no"
            Capability.NotImplemented -> "notImplemented"
            is Capability.Unavailable -> "unavailable(${reason})"
        }
    }
}
