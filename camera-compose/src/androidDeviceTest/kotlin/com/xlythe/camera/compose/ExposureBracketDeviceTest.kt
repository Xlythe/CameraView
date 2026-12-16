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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.roundToLong
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * An exposure bracket on the back camera through the backend the run names with `-e backend`:
 * three pictures two stops under, at and two stops over the metered exposure, each kept, with
 * the ISO, exposure time and bias its Exif reports and how bright it is. Each must have been
 * taken at its step, as its Exif tells: through the ISO and exposure time, within half a stop of
 * the metered picture's, or through the exposure bias, which a camera whose metering is already
 * at its limit can't follow. The exposure compensation set before it must be back after.
 *
 * The flash is off and the camera's sounds are silenced. Every picture stays on the device and is
 * deleted; the numbers are logged under [TAG].
 */
@RunWith(AndroidJUnit4::class)
class ExposureBracketDeviceTest {
    /** What runs the test, and the activity's main thread. */
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The test package, whose permissions the run grants. */
    private val context = instrumentation.targetContext

    /** Where this run's pictures are written, and deleted from. */
    private val folder = File(context.cacheDir, "exposure-bracket-test")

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
    fun aBracketKeepsAPictureAtEachStep() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val session = await("the session") { Scene.session }
            await("cameras are listed") { session.cameras.value.takeIf { it.isNotEmpty() } }
            set { Scene.open("BACK") }
            val open = assertIs<CameraSessionState.Open>(await("the session opens") { Scene.opened })
            val view = await("the viewfinder shows the camera") { bridged(scenario) }
            set {
                view.setShutterSoundEnabled(false)
                view.flash = CameraView.Flash.OFF
            }
            assertEquals(backend, onMain { view.backend })
            val range = assertIs<Capability.Supported<SupportedRange>>(open.capabilities.exposureBracket)
            report("capability", "exposureBracket" to range.value)
            try {
                bracket(session, view)
            } finally {
                set { Scene.camera = null }
                await("closed") { session.state.value.takeIf { it == CameraSessionState.Closed } }
            }
        }
    }

    /** Takes the bracket, reports each picture, and checks they step and the exposure is back. */
    private fun bracket(session: CameraSession, view: BridgedCameraView) {
        val step = onMain { view.exposureCompensationStep }
        runBlocking { session.setExposureCompensation(step) }
        Thread.sleep(SETTLE_MILLIS)
        val before = onMain { view.exposureCompensation }
        val started = System.nanoTime()
        val media = runBlocking {
            session.takeExposureBracket(
                STEPS, { MediaDestination.File(File(folder, "bracket-$it.jpg").path) },
                PictureOptions(flash = FlashMode.OFF)).toList()
        }
        val millis = (System.nanoTime() - started) / 1_000_000
        assertEquals(STEPS.size, media.size)
        val exifs = media.map { ExifInterface((it.source as MediaSource.File).path) }
        val metered = lightOf(exifs[STEPS.indexOf(0f)])
        media.forEachIndexed { index, picture ->
            val path = (picture.source as MediaSource.File).path
            val exif = exifs[index]
            val stops = log2(lightOf(exif) / metered)
            val bias = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_BIAS_VALUE, Double.NaN)
            report(
                "picture", "step" to STEPS[index],
                "exifIso" to exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY),
                "exifSeconds" to exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, -1.0)
                    .let { if (it > 0) "1/${(1 / it).roundToLong()}" else "none" },
                "exifBias" to exif.getAttribute(ExifInterface.TAG_EXPOSURE_BIAS_VALUE),
                "stops" to "%.2f".format(stops),
                "luma" to "%.1f".format(meanLuma(File(path))),
                "bytes" to File(path).length())
            File(path).delete()
            assertTrue(
                abs(stops - STEPS[index]) <= 0.5 || abs(bias - STEPS[index]) <= 0.1,
                "step ${STEPS[index]} was taken $stops stops from the metered picture, at bias $bias")
        }
        val after = onMain { view.exposureCompensation }
        report("done", "ms" to millis, "compensationBefore" to before, "compensationAfter" to after)
        assertEquals(before, after, "the exposure compensation is back")
        runBlocking { session.setExposureCompensation(0f) }
    }

    /** The light a picture took in, as its Exif's ISO times its exposure time in seconds. */
    private fun lightOf(exif: ExifInterface): Double =
        exif.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0) *
            exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)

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
        const val TAG = "ExposureBracketTest"

        /** The bracket's steps, in EV. */
        val STEPS = listOf(-2f, 0f, 2f)

        /** How long a wait may take: opening a camera. */
        const val TIMEOUT_MILLIS = 15_000L

        /** How often a wait looks again. */
        const val POLL_MILLIS = 50L

        /** How long the camera is given to settle after its exposure changes. */
        const val SETTLE_MILLIS = 1_500L
    }
}
