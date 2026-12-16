package com.xlythe.camera.compose

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.ImageDecoder
import android.os.Build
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
import com.xlythe.camera.compose.CameraViewCapture.Companion.toCameraView
import com.xlythe.view.camera.CameraView
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Each picture format on a real camera, through the backend the run names with
 * `-e backend CAMERA2`, `CAMERA_X` or `LEGACY`: what each camera says it writes, as camera-view
 * says, and a picture in each of those that decodes as its format and carries its orientation
 * and the place it was taken. Each picture is written to the test's own cache and deleted once
 * checked. Runs once the camera permission is granted, which the run does with `-g`.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class PictureFormatDeviceTest {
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

    /**
     * Each camera says it writes the formats camera-view writes, and a PNG wherever it writes a
     * JPEG; each picture decodes as its format with its orientation and place; and a look makes
     * the camera's own formats unavailable until it's gone.
     */
    @Test
    fun eachCameraWritesEachFormatItSays() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        withViewfinder { scenario, session ->
            for (camera in session.cameras.value.filter { it.facing != CameraFacing.EXTERNAL }) {
                val (open, view) = open(scenario, camera.id)
                val formats = open.capabilities.pictureFormats
                report(
                    "formats", "facing" to camera.facing,
                    *formats.map { (format, can) -> format.name to can.describe() }.toTypedArray())
                for (format in PictureFormat.entries) {
                    val written = onMain { view.isPictureFormatSupported(format.toCameraView()) }
                    assertEquals(supportedIf(written), formats[format], "$format on ${camera.facing}")
                }

                for (format in formats.filterValues { it is Capability.Supported }.keys) {
                    runBlocking { session.setPictureFormat(format) }
                    val file = File(context.cacheDir, "format-${camera.facing}-$format")
                    try {
                        val started = SystemClock.elapsedRealtime()
                        val media = runBlocking {
                            session.takePicture(
                                MediaDestination.File(file.path), PictureOptions(FlashMode.OFF, location = PLACE))
                        }
                        val millis = SystemClock.elapsedRealtime() - started
                        assertEquals(format.mimeType, media.mimeType)
                        check(file, format, media, camera.facing, millis)
                    } finally {
                        file.delete()
                    }
                }
                runBlocking { session.setPictureFormat(PictureFormat.JPEG) }

                val owns = formats.filter { (format, can) -> format.isCamerasOwn && can is Capability.Supported }.keys
                if (owns.isNotEmpty() && open.capabilities.look is Capability.Supported) {
                    session.setLook(Look(intensity = 0.5f))
                    val drawn = await("the look rules out ${owns.joinToString()}") {
                        formatsNow(session)?.takeIf { now -> owns.all { now[it] is Capability.Unavailable } }
                    }
                    assertEquals(Capability.Supported(Unit), drawn[PictureFormat.JPEG])
                    session.setLook(null)
                    await("${owns.joinToString()} come back") {
                        formatsNow(session)?.takeIf { now -> owns.all { now[it] is Capability.Supported } }
                    }
                }
            }
        }
    }

    /** The open camera's picture formats now, or null while it isn't open. */
    private fun formatsNow(session: CameraSession): Map<PictureFormat, Capability<Unit>>? =
        (session.state.value as? CameraSessionState.Open)?.capabilities?.pictureFormats

    /**
     * Checks that [file] decodes as [format], with an EXIF orientation that says what [media]
     * says, and the place it was taken; and an Ultra HDR picture's gain map. Logs its numbers.
     */
    private fun check(file: File, format: PictureFormat, media: Media, facing: CameraFacing, millis: Long) {
        var decodedAs: String? = null
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            decodedAs = info.mimeType
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            // A quarter's enough to know it decodes, and a 50 MP DNG would take a while.
            decoder.setTargetSampleSize(4)
        }
        val exif = ExifInterface(file)
        val orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0)
        val place = exif.latLong
        val gainmap = Build.VERSION.SDK_INT >= 34 && bitmap.hasGainmap()
        report(
            "picture", "facing" to facing, "format" to format, "decodedAs" to decodedAs,
            "bytes" to file.length(), "quarter" to "${bitmap.width}x${bitmap.height}",
            "exifOrientation" to orientation, "mediaOrientation" to media.orientation,
            "lat" to place?.get(0), "lon" to place?.get(1), "gainmap" to gainmap, "ms" to millis)
        assertEquals(
            when (format) {
                PictureFormat.HEIF -> "image/heif"
                else -> format.mimeType.value
            },
            decodedAs, "$format decodes as its format")
        assertTrue(orientation in 1..8, "$format carries its EXIF orientation: $orientation")
        if (format == PictureFormat.PNG) assertEquals(1, orientation, "a PNG is stored upright")
        assertEquals(EXIF_ORIENTATIONS.getValue(media.orientation), orientation, "$format's orientation")
        assertNotNull(place, "$format carries the place it was taken")
        assertEquals(PLACE.location.latitude, place[0], 1e-4)
        assertEquals(PLACE.location.longitude, place[1], 1e-4)
        if (format == PictureFormat.ULTRA_HDR) assertTrue(gainmap, "an Ultra HDR picture has its gain map")
        bitmap.recycle()
    }

    /** Shows a viewfinder, runs [block] with it, and closes the camera after. */
    private fun withViewfinder(block: (ActivityScenario<ViewfinderActivity>, CameraSession) -> Unit) {
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val session = await("the session") { Scene.session }
            await("cameras are listed") { session.cameras.value.takeIf { it.isNotEmpty() } }
            try {
                block(scenario, session)
            } finally {
                session.setLook(null)
                set { Scene.camera = null }
                await("closed") { session.state.value.takeIf { it == CameraSessionState.Closed } }
            }
        }
    }

    /** Opens [id] in the viewfinder, silences its sounds and turns its flash off. */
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
        const val TAG = "PictureFormatDeviceTest"

        /** How long anything gets to happen. */
        const val TIMEOUT_MILLIS = 15_000L

        /** How long a camera's preview gets to settle. */
        const val SETTLE_MILLIS = 1_500L

        /** Where every picture says it was taken. */
        val PLACE = CaptureLocation.Given(GeoLocation(35.6586, 139.7454))

        /** The EXIF orientation each shared orientation is. */
        val EXIF_ORIENTATIONS = mapOf(
            MediaOrientation.NORMAL to 1,
            MediaOrientation.FLIP_HORIZONTAL to 2,
            MediaOrientation.ROTATE_180 to 3,
            MediaOrientation.FLIP_VERTICAL to 4,
            MediaOrientation.TRANSPOSE to 5,
            MediaOrientation.ROTATE_90 to 6,
            MediaOrientation.TRANSVERSE to 7,
            MediaOrientation.ROTATE_270 to 8,
        )

        /** Supported where [supported], and otherwise unsupported. */
        fun supportedIf(supported: Boolean): Capability<Unit> =
            if (supported) Capability.Supported(Unit) else Capability.Unsupported

        /** As a report gives it. */
        fun Capability<*>.describe(): String = when (this) {
            is Capability.Supported -> "yes"
            Capability.Unsupported -> "no"
            Capability.NotImplemented -> "notImplemented"
            is Capability.Unavailable -> "unavailable($reason)"
        }
    }
}
