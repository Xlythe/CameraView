package com.xlythe.camera.compose

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.xlythe.view.camera.CameraView
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A panorama on a real camera, through the backend the run names with `-e backend CAMERA2`,
 * `CAMERA_X` or `LEGACY`: it says it can, starts on the camera's frames, reports progress, ends
 * cleanly when cancelled, and once finished writes an upright JPEG with the place it was taken.
 * The phone lies still, so it never turns: what it stitches is one frame, and nothing here says
 * how a turn stitches. Each picture is written to the test's own cache and deleted once checked;
 * the flash is off and the shutter silent. Runs once the camera permission is granted, which the
 * run does with `-g`.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class PanoramaDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The test package, whose permissions the run grants or not. */
    private val context = instrumentation.targetContext

    /** The backend this run drives. */
    private val backend: CameraView.Backend = CameraView.Backend.valueOf(
        InstrumentationRegistry.getArguments().getString("backend") ?: "CAMERA2")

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
    }

    @Test
    fun aPanoramaStartsReportsCancelsAndFinishes() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val session = await("the session") { Scene.session }
            await("cameras are listed") { session.cameras.value.takeIf { it.isNotEmpty() } }
            try {
                val camera = session.cameras.value.first { it.facing == CameraFacing.BACK }
                set { Scene.open(camera.id.value) }
                val open = assertIs<CameraSessionState.Open>(await("the session opens") { Scene.opened })
                val view = await("the viewfinder shows the camera") { bridged(scenario) }
                set {
                    view.setShutterSoundEnabled(false)
                    view.flash = CameraView.Flash.OFF
                }
                assertEquals(backend, onMain { view.backend })
                assertEquals(Capability.Supported(Unit), open.capabilities.panorama)
                Thread.sleep(SETTLE_MILLIS)

                // Cancelled: nothing is written, and the camera takes pictures again.
                val gone = File(context.cacheDir, "pano-cancelled.jpg")
                val cancelled = runBlocking { session.startPanorama(MediaDestination.File(gone.path)) }
                Thread.sleep(500)
                cancelled.cancel()
                val failure = assertFailsWith<CaptureException> { runBlocking { cancelled.await() } }
                assertEquals(CaptureFailure.Cancelled, failure.failure)
                assertTrue(!gone.exists())

                // Finished: the frame it began on, upright, with its place.
                val file = File(context.cacheDir, "pano.jpg")
                try {
                    val cpu = Debug.threadCpuTimeNanos()
                    val started = SystemClock.elapsedRealtime()
                    val panorama = runBlocking {
                        session.startPanorama(
                            MediaDestination.File(file.path), PictureOptions(FlashMode.OFF, location = PLACE))
                    }
                    val startMillis = SystemClock.elapsedRealtime() - started
                    Thread.sleep(PAN_MILLIS)
                    val progress = panorama.progress.value
                    val finishing = SystemClock.elapsedRealtime()
                    val media = runBlocking { panorama.finish() }
                    val finishMillis = SystemClock.elapsedRealtime() - finishing
                    assertEquals(MediaOrientation.NORMAL, media.orientation)
                    assertEquals(MimeType.JPEG, media.mimeType)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.path, bounds)
                    val exif = ExifInterface(file)
                    report(
                        "panorama", "startMillis" to startMillis, "finishMillis" to finishMillis,
                        "progress" to progress, "size" to "${bounds.outWidth}x${bounds.outHeight}",
                        "orientation" to exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0),
                        "place" to exif.latLong?.joinToString(),
                        "callerCpuMillis" to (Debug.threadCpuTimeNanos() - cpu) / 1_000_000,
                        "bytes" to file.length())
                    assertTrue(bounds.outWidth > 0 && bounds.outHeight > 0)
                    assertEquals(ExifInterface.ORIENTATION_NORMAL, exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0))
                    val place = assertNotNull(exif.latLong)
                    assertEquals(35.6586, place[0], 0.001)
                    assertNotNull(exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: exif.getAttribute(ExifInterface.TAG_DATETIME))
                } finally {
                    file.delete()
                }

                // And the camera takes pictures again.
                val after = File(context.cacheDir, "after.jpg")
                try {
                    runBlocking { session.takePicture(MediaDestination.File(after.path), PictureOptions(FlashMode.OFF)) }
                    assertTrue(after.length() > 0)
                } finally {
                    after.delete()
                }
            } finally {
                set { Scene.camera = null }
                await("closed") { session.state.value.takeIf { it == CameraSessionState.Closed } }
            }
        }
    }

    private fun bridged(scenario: ActivityScenario<ViewfinderActivity>): BridgedCameraView? {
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
        const val TAG = "PanoramaDeviceTest"

        /** How long anything gets to happen. */
        const val TIMEOUT_MILLIS = 15_000L

        /** How long a camera's preview gets to settle. */
        const val SETTLE_MILLIS = 1_500L

        /** How long the panorama runs before it's finished. */
        const val PAN_MILLIS = 3_000L

        /** Where the panorama says it was taken. */
        val PLACE = CaptureLocation.Given(GeoLocation(35.6586, 139.7454))
    }
}
