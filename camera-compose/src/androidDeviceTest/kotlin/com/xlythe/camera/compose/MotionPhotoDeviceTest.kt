package com.xlythe.camera.compose

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Log
import android.view.View
import android.view.ViewGroup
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
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A motion photo on the back camera through the backend the run names with `-e backend`: the
 * picture must carry a clip as Google's motion photos do, of more than a second and ten frames,
 * which decodes on the device at the still's moment. Its length, frames, size and timing are
 * logged.
 *
 * The flash is off and the camera's sounds are silenced. Every picture stays on the device and is
 * deleted; the numbers are logged under [TAG].
 */
@RunWith(AndroidJUnit4::class)
class MotionPhotoDeviceTest {
    /** What runs the test, and the activity's main thread. */
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The test package, whose permissions the run grants. */
    private val context = instrumentation.targetContext

    /** Where this run's pictures are written, and deleted from. */
    private val folder = File(context.cacheDir, "motion-photo-test")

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
    fun aMotionPhotoCarriesAClipThatPlays() {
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
            report("capability", "motionPhoto" to open.capabilities.motionPhoto)
            assertEquals(Capability.Supported(Unit), open.capabilities.motionPhoto)
            try {
                motionPhoto(session)
            } finally {
                set { Scene.camera = null }
                await("closed") { session.state.value.takeIf { it == CameraSessionState.Closed } }
            }
        }
    }

    /** Takes a motion photo, reports its clip, checks it plays, and deletes it. */
    private fun motionPhoto(session: CameraSession) {
        runBlocking { session.setMotionPhoto(true) }
        // The clip holds only what the camera saw since it opened, and a second and a half before.
        Thread.sleep(SETTLE_MILLIS)
        val file = File(folder, "motion.jpg")
        val started = System.nanoTime()
        runBlocking {
            session.takePicture(MediaDestination.File(file.path), PictureOptions(flash = FlashMode.OFF))
        }
        val millis = (System.nanoTime() - started) / 1_000_000
        val bytes = file.readBytes()
        val clip = assertNotNull(PictureExtras.read(bytes).clip, "the picture carries a clip")
        val movie = File(folder, "clip.mp4").apply { writeBytes(clip.mp4) }
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(movie.path)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong()
            // Counted by the retriever from API 28.
            val frames = if (Build.VERSION.SDK_INT >= 28) {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toInt()
            } else {
                null
            }
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            val still = retriever.getFrameAtTime(clip.presentationUs.coerceAtLeast(0))
            val last = retriever.getFrameAtTime((duration ?: 0) * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            report(
                "motionPhoto", "ms" to millis, "pictureBytes" to bytes.size, "clipBytes" to clip.mp4.size,
                "clipMs" to duration, "frames" to frames, "size" to "${width}x$height",
                "stillUs" to clip.presentationUs,
                "decodedStill" to still?.let { "${it.width}x${it.height}" },
                "decodedLast" to last?.let { "${it.width}x${it.height}" })
            assertNotNull(still, "the clip decodes at the still")
            assertTrue((duration ?: 0) > 1_000, "a clip of more than a second: $duration ms")
            if (frames != null) assertTrue(frames > 10, "more than ten frames: $frames")
        } finally {
            retriever.release()
            movie.delete()
            file.delete()
        }
        runBlocking { session.setMotionPhoto(false) }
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
        const val TAG = "MotionPhotoTest"

        /** How long a wait may take: opening a camera. */
        const val TIMEOUT_MILLIS = 15_000L

        /** How often a wait looks again. */
        const val POLL_MILLIS = 50L

        /** How long the camera is given to fill the moments before the shutter. */
        const val SETTLE_MILLIS = 1_500L
    }
}
