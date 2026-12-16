package com.xlythe.camera.compose

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xlythe.view.camera.CameraView
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * What the back camera's photo modes make of a manual exposure, through the backend the run names
 * with `-e backend CAMERA2`, `CAMERA_X` or `LEGACY`: a picture in each mode the camera takes, at
 * the camera's own exposure, at the lowest ISO and a short exposure time set on camera-view, and
 * at its brightest exposure compensation, with the ISO and exposure time its Exif reports and how
 * bright it is. The same manual exposure without a mode shows what honouring it looks like. In
 * each mode, the session says the manual controls it had are unavailable.
 *
 * The flash is off and the camera's sounds are silenced. Every picture stays on the device and is
 * deleted; the numbers are logged under [TAG].
 */
@RunWith(AndroidJUnit4::class)
class PhotoModeExposureDeviceTest {
    /** What runs the test, and the activity's main thread. */
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The test package, whose permissions the run grants. */
    private val context = instrumentation.targetContext

    /** Where this run's pictures are written, and deleted from. */
    private val folder = File(context.cacheDir, "photo-mode-exposure-test")

    /** The backend this run drives. */
    private val backend: CameraView.Backend = CameraView.Backend.valueOf(
        InstrumentationRegistry.getArguments().getString("backend") ?: "CAMERA2")

    @Before
    fun setUp() {
        folder.deleteRecursively()
        folder.mkdirs()
        instrumentation.runOnMainSync {
            CameraView.setDefaultBackend(backend)
            Scene.reset()
        }
    }

    @After
    fun tearDown() {
        folder.deleteRecursively()
        instrumentation.runOnMainSync {
            Scene.reset()
            CameraView.setDefaultBackend(CameraView.Backend.AUTO)
        }
    }

    @Test
    fun eachPhotoModeSaysWhatItMakesOfAManualExposure() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val session = await("the session") { Scene.session }
            await("cameras are listed") { session.cameras.value.takeIf { it.isNotEmpty() } }
            set { Scene.open("BACK") }
            assertIs<CameraSessionState.Open>(await("the session opens") { Scene.opened })
            val view = await("the viewfinder shows the camera") { bridged(scenario) }
            set {
                view.setShutterSoundEnabled(false)
                view.flash = CameraView.Flash.OFF
            }
            assertEquals(backend, onMain { view.backend })
            try {
                measure(session, view)
            } finally {
                set { Scene.camera = null }
                await("closed") { session.state.value.takeIf { it == CameraSessionState.Closed } }
            }
        }
    }

    /** Takes and measures each picture the class describes. */
    private fun measure(session: CameraSession, view: BridgedCameraView) {
        val can = await("the photo modes are known") {
            (session.state.value as? CameraSessionState.Open)?.capabilities?.takeIf { capabilities ->
                capabilities.photoModes.values.none { it == Capability.Unavailable(UnavailableReason.Pending) }
            }
        }
        val modes = PhotoMode.entries.filter { can.photoModes[it] is Capability.Supported }
        report("capabilities", "modes" to modes, *manualOf(can))
        assumeTrue("the camera exposes by hand", onMain { view.isManualExposureSupported })
        assumeTrue("the camera takes a photo mode", modes.isNotEmpty())
        val iso = onMain { view.minIso }
        val nanos = TimeUnit.SECONDS.toNanos(1).div(SHORT_EXPOSURE_DIVISOR)
            .coerceIn(onMain { view.getMinExposureTime(TimeUnit.NANOSECONDS) },
                onMain { view.getMaxExposureTime(TimeUnit.NANOSECONDS) })
        val brightest = onMain { view.maxExposureCompensation }
        Thread.sleep(SETTLE_MILLIS)

        shoot(session, "none", "auto")
        manual(view, iso, nanos)
        shoot(session, "none", "manual iso=$iso ns=$nanos")
        automatic(view)
        for (mode in modes) {
            runBlocking { session.setPhotoMode(mode) }
            val inMode = assertIs<CameraSessionState.Open>(session.state.value).capabilities
            report("inMode", "mode" to mode, *manualOf(inMode))
            // The phone maker's modes take none of these, so no mode claims them.
            for ((before, now) in manualCapabilities(can).zip(manualCapabilities(inMode))) {
                if (before is Capability.Supported) {
                    assertEquals(Capability.Unavailable(UnavailableReason.Combination), now, "in $mode")
                }
            }
            Thread.sleep(SETTLE_MILLIS)
            shoot(session, mode.name, "auto")
            manual(view, iso, nanos)
            shoot(session, mode.name, "manual iso=$iso ns=$nanos")
            automatic(view)
            set { view.exposureCompensation = brightest }
            Thread.sleep(SETTLE_MILLIS)
            shoot(session, mode.name, "ev index=$brightest")
            set { view.exposureCompensation = 0 }
            runBlocking { session.setPhotoMode(null) }
        }
    }

    /** The manual controls in [capabilities], in the order [manualOf] reports them. */
    private fun manualCapabilities(capabilities: CameraCapabilities): List<Capability<*>> = listOf(
        capabilities.iso, capabilities.exposureTime, capabilities.focusDistance,
        capabilities.colorTemperature, capabilities.exposureCompensation,
    )

    /** The manual controls in [capabilities], as fields to report. */
    private fun manualOf(capabilities: CameraCapabilities): Array<Pair<String, Any?>> = arrayOf(
        "iso" to capabilities.iso.describe(),
        "exposureTime" to capabilities.exposureTime.describe(),
        "focusDistance" to capabilities.focusDistance.describe(),
        "colorTemperature" to capabilities.colorTemperature.describe(),
        "exposureCompensation" to capabilities.exposureCompensation.describe(),
    )

    /** Sets [iso] and [nanos] on camera-view, and lets the exposure settle. */
    private fun manual(view: BridgedCameraView, iso: Int, nanos: Long) {
        set {
            view.iso = iso
            view.setExposureTime(nanos, TimeUnit.NANOSECONDS)
        }
        Thread.sleep(SETTLE_MILLIS)
    }

    /** Leaves the exposure to the camera again. */
    private fun automatic(view: BridgedCameraView) {
        set {
            view.iso = CameraView.ISO_AUTO
            view.setExposureTime(CameraView.EXPOSURE_TIME_AUTO, TimeUnit.NANOSECONDS)
        }
        Thread.sleep(SETTLE_MILLIS)
    }

    /** Takes a picture, reports its Exif exposure and brightness, and deletes it. */
    private fun shoot(session: CameraSession, mode: String, exposure: String) {
        val file = File(folder, "picture-${System.nanoTime()}.jpg")
        val started = System.nanoTime()
        runBlocking {
            session.takePicture(MediaDestination.File(file.path), PictureOptions(flash = FlashMode.OFF))
        }
        val millis = (System.nanoTime() - started) / 1_000_000
        val exif = ExifInterface(file.path)
        report(
            "picture",
            "mode" to mode,
            "asked" to "'$exposure'",
            "exifIso" to exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY),
            "exifSeconds" to exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, -1.0)
                .let { if (it > 0) "1/${(1 / it).roundToLong()}" else "none" },
            "exifBias" to exif.getAttribute(ExifInterface.TAG_EXPOSURE_BIAS_VALUE),
            "luma" to "%.1f".format(meanLuma(file)),
            "ms" to millis)
        file.delete()
    }

    /** The mean luma of the picture at [file], from 0 to 255, read from a small copy. */
    private fun meanLuma(file: File): Double {
        val bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = 16 })
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        bitmap.recycle()
        return pixels.sumOf { pixel ->
            0.299 * (pixel shr 16 and 0xFF) + 0.587 * (pixel shr 8 and 0xFF) + 0.114 * (pixel and 0xFF)
        } / pixels.size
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
        return value!!.getOrThrow()
    }

    /**
     * Waits for [read], on the test's thread, to return something, polling, or fails saying what
     * it waited for.
     */
    private fun <T : Any> await(description: String, read: () -> T?): T {
        val deadline = System.currentTimeMillis() + TIMEOUT_MILLIS
        while (true) {
            read()?.let { return it }
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for $description" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    /** Logs one result as a line of fields. */
    private fun report(what: String, vararg fields: Pair<String, Any?>) {
        val line = fields.joinToString(" ") { (key, value) -> "$key=$value" }
        Log.i(TAG, "$what backend=$backend sdk=${Build.VERSION.SDK_INT} model=${Build.MODEL} $line")
    }

    private companion object {
        const val TAG = "PhotoModeExposureTest"

        /** How long a wait may take: opening a camera, or asking for its photo modes. */
        const val TIMEOUT_MILLIS = 15_000L

        /** How often a wait looks again. */
        const val POLL_MILLIS = 50L

        /** How long the camera is given to settle after an exposure changes. */
        const val SETTLE_MILLIS = 1_500L

        /** The manual exposure time, as a fraction of a second: short enough to darken a room. */
        const val SHORT_EXPOSURE_DIVISOR = 4_000L

        /** A capability's state, without its values. */
        fun Capability<*>.describe(): String = when (this) {
            is Capability.Supported -> "Supported"
            is Capability.Unavailable -> "Unavailable(${reason::class.simpleName})"
            Capability.Unsupported -> "Unsupported"
            Capability.NotImplemented -> "NotImplemented"
        }
    }
}
