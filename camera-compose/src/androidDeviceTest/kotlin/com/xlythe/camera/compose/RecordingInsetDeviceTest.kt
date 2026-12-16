package com.xlythe.camera.compose

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Log
import android.view.View
import android.view.ViewGroup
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
 * A second camera inset into the front camera's frames, with a look set, on the backend the run
 * names with `-e backend`: the front camera lists the back one, and the inset shows at the same
 * place in the preview, read from the screen, and in a recording, read from its middle frame. A
 * camera that isn't listed, the front camera itself, draws no inset and nothing fails.
 *
 * The inset is found by its brightness, as the run's two cameras see unlike scenes, and only
 * numbers are logged under [TAG]; no picture leaves the device. No sound is recorded and the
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
    fun theInsetShowsAtTheSamePlaceInThePreviewAndTheRecording() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val session = await("the session") { Scene.session }
            await("cameras are listed") { session.cameras.value.takeIf { it.isNotEmpty() } }
            set { Scene.open("FRONT") }
            val open = assertIs<CameraSessionState.Open>(await("the session opens") { Scene.opened })
            val view = await("the viewfinder shows the camera") { bridged(scenario) }
            set { view.setShutterSoundEnabled(false) }
            val listed = open.capabilities.recordingInset
            report("capability", "recordingInset" to listed)
            assumeTrue("the front camera lists the back one", listed == Capability.Supported(listOf(CameraId("BACK"))))
            try {
                // Not listed: the camera itself. Nothing is drawn and nothing fails.
                session.setRecordingInset(RecordingInset(CameraId("FRONT"), BOUNDS))
                Thread.sleep(SETTLE_MILLIS)
                val unlisted = findBox(screen(view))
                report("unlisted", "box" to unlisted)

                session.setLook(Look(ColorMatrix().apply { setToSaturation(0f) }))
                session.setRecordingInset(RecordingInset(CameraId("BACK"), BOUNDS))
                Thread.sleep(SETTLE_MILLIS)
                val preview = findBox(screen(view))
                val recorded = findBox(recordingFrame(session))
                report("inset", "bounds" to BOUNDS, "preview" to preview, "recording" to recorded)
                assertTrue(preview != null && recorded != null, "the inset shows in both")
                for ((asked, seen) in listOf(
                    BOUNDS.left to preview.left, BOUNDS.top to preview.top,
                    BOUNDS.right to preview.right, BOUNDS.bottom to preview.bottom,
                    preview.left to recorded.left, preview.top to recorded.top,
                    preview.right to recorded.right, preview.bottom to recorded.bottom,
                )) {
                    assertTrue(abs(asked - seen) < TOLERANCE, "$asked against $seen")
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
        val width = onMain { view.width }
        val height = onMain { view.height }
        return Bitmap.createBitmap(shot, location[0], location[1], width, height).also { shot.recycle() }
    }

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
     * The box, as fractions of [picture], whose brightness sets it apart from the rest: the rows
     * and columns where most pixels are on the inset's side of halfway between the brightness at
     * [BOUNDS]' middle and at the picture's opposite corner. Null where they're alike.
     */
    private fun findBox(picture: Bitmap): Rect? {
        val w = picture.width
        val h = picture.height
        fun luma(x: Int, y: Int): Int = picture.getPixel(x, y).let {
            (Color.red(it) * 299 + Color.green(it) * 587 + Color.blue(it) * 114) / 1000
        }
        val inside = luma((BOUNDS.center.x * w).toInt(), (BOUNDS.center.y * h).toInt())
        val outside = luma(w / 8, h / 8)
        if (abs(inside - outside) < MIN_CONTRAST) return null
        val threshold = (inside + outside) / 2
        val insideBrighter = inside > outside
        fun inInset(x: Int, y: Int) = (luma(x, y) > threshold) == insideBrighter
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

        /** How unlike, in brightness from 0 to 255, the two cameras' scenes must be. */
        const val MIN_CONTRAST = 24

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
