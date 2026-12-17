package com.xlythe.camera.compose

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Log
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ColorMatrix
import androidx.core.content.ContextCompat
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
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The front camera inset into the back camera's frames, with a look set, on the backend the run
 * names with `-e backend`: the back camera lists the front one, and the inset shows at the same
 * place in the preview, read from the screen, in a recording, read from its middle frame, and in a
 * picture. A
 * camera that isn't listed, the back camera itself, draws no inset and nothing fails.
 *
 * The look paints the back camera red, whatever it faces, so the inset is found where the
 * picture isn't red; only numbers are logged under [TAG], and no picture leaves the device. No
 * sound is recorded and the
 * camera's sounds are silenced.
 */
@RunWith(AndroidJUnit4::class)
class RecordingInsetDeviceTest {
    /** What runs the test, and the activity's main thread. */
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The test package, whose permissions the run grants. */
    private val context = instrumentation.targetContext

    /** Where this run's recordings are written, and deleted from. */
    private val folder = File(context.cacheDir, "inset-test")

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
    fun theInsetShowsAtTheSamePlaceInThePreviewTheRecordingAndThePicture() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val session = await("the session") { Scene.session }
            await("cameras are listed") { session.cameras.value.takeIf { it.isNotEmpty() } }
            set { Scene.open("BACK") }
            val open = assertIs<CameraSessionState.Open>(await("the session opens") { Scene.opened })
            val view = await("the viewfinder shows the camera") { bridged(scenario) }
            set { view.setShutterSoundEnabled(false) }
            val listed = open.capabilities.recordingInset
            report("capability", "recordingInset" to listed)
            assumeTrue("the back camera lists the front one", listed == Capability.Supported(listOf(CameraId("FRONT"))))
            try {
                // A look that paints the back camera's frames red, whatever it sees; the inset,
                // drawn over the look, shows the front camera as it is.
                session.setLook(Look(PAINT_RED))
                // Not listed: the camera itself. Nothing is drawn and nothing fails.
                session.setRecordingInset(RecordingInset(CameraId("BACK"), BOUNDS))
                Thread.sleep(SETTLE_MILLIS)
                val unlisted = findBox("unlisted", screen(view))
                report("unlisted", "box" to unlisted)
                assertEquals(null, unlisted, "no inset for an unlisted camera")

                session.setRecordingInset(RecordingInset(CameraId("FRONT"), BOUNDS))
                Thread.sleep(SETTLE_MILLIS)
                val preview = findBox("preview", screen(view))
                val recorded = findBox("recording", recordingFrame(session))
                val pictured = findBox("picture", picture(session))
                report("inset", "bounds" to BOUNDS.precise(), "preview" to preview?.precise(),
                    "recording" to recorded?.precise(), "picture" to pictured?.precise())
                assertTrue(preview != null && recorded != null && pictured != null, "the inset shows in all")
                for (box in listOf(preview, recorded, pictured)) {
                    for ((asked, seen) in listOf(
                        BOUNDS.left to box.left, BOUNDS.top to box.top,
                        BOUNDS.right to box.right, BOUNDS.bottom to box.bottom,
                    )) {
                        assertTrue(abs(asked - seen) < TOLERANCE, "$asked against $seen")
                    }
                }
                session.setRecordingInset(null)
                session.setLook(null)
            } finally {
                set { Scene.camera = null }
                await("closed") { session.state.value.takeIf { it == CameraSessionState.Closed } }
            }
        }
    }

    /** What the screen shows of [view], read on the device. */
    private fun screen(view: View): Bitmap {
        val location = IntArray(2)
        set { view.getLocationOnScreen(location) }
        val shot = instrumentation.uiAutomation.takeScreenshot()
        // Copied, as the screenshot may be in GPU memory, which can't be read pixel by pixel.
        val readable = shot.copy(Bitmap.Config.ARGB_8888, false)
        shot.recycle()
        val width = onMain { view.width }
        val height = onMain { view.height }
        return Bitmap.createBitmap(readable, location[0], location[1], width, height)
    }

    /** Takes a picture, and returns it upright, as the preview showed it, deleting the file. */
    private fun picture(session: CameraSession): Bitmap {
        val file = File(folder, "inset.jpg")
        val media = runBlocking { session.takePicture(MediaDestination.File(file.path), PictureOptions(flash = FlashMode.OFF)) }
        try {
            val stored = BitmapFactory.decodeFile(file.path)!!
            val upright = Matrix().apply {
                if (media.orientation.isMirrored) postScale(-1f, 1f)
                postRotate(media.orientation.rotationDegrees.toFloat())
            }
            return Bitmap.createBitmap(stored, 0, 0, stored.width, stored.height, upright, false)
        } finally {
            file.delete()
        }
    }

    /** The edges to three places, for the log. */
    private fun Rect.precise() = "%.3f,%.3f,%.3f,%.3f".format(left, top, right, bottom)

    /** Records a second without sound, and returns its middle frame, deleting the file. */
    private fun recordingFrame(session: CameraSession): Bitmap {
        val file = File(folder, "inset.mp4")
        runBlocking {
            val recording = session.startRecording(
                MediaDestination.File(file.path), RecordingOptions(audio = false))
            Thread.sleep(RECORD_MILLIS)
            recording.stop()
        }
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.path)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
            return retriever.getFrameAtTime(duration * 500, MediaMetadataRetriever.OPTION_CLOSEST)!!
        } finally {
            retriever.release()
            file.delete()
        }
    }

    /**
     * The box, as fractions of [picture], that isn't the look's red: the rows and columns where
     * many pixels aren't. Null where none are. Logs how much isn't red inside [BOUNDS] and out.
     */
    private fun findBox(what: String, picture: Bitmap): Rect? {
        val w = picture.width
        val h = picture.height
        fun inInset(x: Int, y: Int) = picture.getPixel(x, y).let {
            Color.red(it) < MIN_RED || Color.green(it) > MAX_OTHER || Color.blue(it) > MAX_OTHER
        }
        var inside = 0
        var insideInset = 0
        var outside = 0
        var outsideInset = 0
        for (y in 0 until h step 16) for (x in 0 until w step 16) {
            val inset = inInset(x, y)
            if (BOUNDS.contains(Offset(x / w.toFloat(), y / h.toFloat()))) {
                inside++
                if (inset) insideInset++
            } else {
                outside++
                if (inset) outsideInset++
            }
        }
        report("notRed", "of" to what, "size" to "${w}x$h", "inside%" to insideInset * 100 / inside,
            "outside%" to outsideInset * 100 / outside)
        val step = 4
        // A row through the inset is a good part inset, where stray pixels are few.
        val rows = (0 until h step step).filter { y ->
            (0 until w step step).count { inInset(it, y) } > w / step * MIN_SHARE
        }
        val cols = (0 until w step step).filter { x ->
            (0 until h step step).count { inInset(x, it) } > h / step * MIN_SHARE
        }
        // The longest run of rows and columns that hold the inset's pixels, against stray ones.
        fun longestRun(values: List<Int>): IntRange? {
            var best: IntRange? = null
            var start = -1
            var last = -1
            for (value in values + Int.MAX_VALUE) {
                if (value != last + step) {
                    if (start >= 0 && (best == null || last - start > best.last - best.first)) best = start..last
                    start = value
                }
                last = value
            }
            return best
        }
        val y = longestRun(rows) ?: return null
        val x = longestRun(cols) ?: return null
        return Rect(x.first / w.toFloat(), y.first / h.toFloat(), (x.last + step) / w.toFloat(), (y.last + step) / h.toFloat())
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
        const val TAG = "RecordingInsetTest"

        /** Where the inset goes: the lower right, off the middle, not square. */
        val BOUNDS = Rect(0.55f, 0.6f, 0.95f, 0.9f)

        /** How far apart, as a fraction of the picture, the edges found may be. */
        const val TOLERANCE = 0.04f

        /** The share of a row or column that's inset for it to count as crossing the inset. */
        const val MIN_SHARE = 0.15f

        /** Paints every pixel red: no colour in, all red out. */
        val PAINT_RED = ColorMatrix(floatArrayOf(
            0f, 0f, 0f, 0f, 255f,
            0f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        ))

        /** The least red, from 0 to 255, a pixel of the look's red has after encoding. */
        const val MIN_RED = 180

        /** The most green or blue a pixel of the look's red has after encoding. */
        const val MAX_OTHER = 80

        /** How long a wait may take: opening a camera. */
        const val TIMEOUT_MILLIS = 15_000L

        /** How often a wait looks again. */
        const val POLL_MILLIS = 50L

        /** How long the second camera is given to open and show. */
        const val SETTLE_MILLIS = 3_000L

        /** How long the recording runs. */
        const val RECORD_MILLIS = 1_500L
    }
}
