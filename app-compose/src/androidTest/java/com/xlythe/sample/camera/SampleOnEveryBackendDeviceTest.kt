package com.xlythe.sample.camera

import android.Manifest
import android.content.ContentUris
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.MediaActionSound
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performSemanticsAction
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.xlythe.view.camera.CameraView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The sample as it ships, through the backend the run names with `-e backend CAMERA2`,
 * `CAMERA_X` or `LEGACY`: the camera screen opens, switches lens, takes a picture with each lens
 * and records a short video, each checked on the device and then deleted.
 *
 * It never fires the flash: before each picture the flash is turned off with the sample's own
 * button, and every capture first checks the camera has it off or has none. The shutter sound is off on the view
 * before every capture, and it captures only where the platform doesn't force the sound and,
 * on a phone, only while the phone is silent. It reports numbers only, under the log tag [TAG].
 */
@RunWith(AndroidJUnit4::class)
// The captures are found by their owner in MediaStore, which says so from API 29.
@SdkSuppress(minSdkVersion = 29)
@OptIn(ExperimentalTestApi::class)
class SampleOnEveryBackendDeviceTest {
    /** Finds and clicks the sample's controls in whatever activity shows them. */
    @get:Rule
    val compose = createEmptyComposeRule()

    /** What runs the test, and the sample's main thread. */
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The sample's own context, whose captures this finds and deletes. */
    private val context = instrumentation.targetContext

    /** The backend this run drives. */
    private val backend: CameraView.Backend = CameraView.Backend.valueOf(
        InstrumentationRegistry.getArguments().getString("backend") ?: "CAMERA2")

    /** What this run captured, deleted at the end. */
    private val captured = mutableListOf<Uri>()

    @Before
    fun setUp() {
        for (permission in listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)) {
            assumeTrue("$permission is granted", ContextCompat.checkSelfPermission(context,
                permission) == PackageManager.PERMISSION_GRANTED)
        }
        assumeFalse("the platform forces the shutter sound", MediaActionSound.mustPlayShutterSound())
        // An emulator's sound, where it has any, plays on the machine that runs it.
        val emulator = Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish"
        val audio = context.getSystemService(AudioManager::class.java)
        assumeTrue("the phone is silent",
            emulator || audio.ringerMode != AudioManager.RINGER_MODE_NORMAL)
        instrumentation.runOnMainSync { CameraView.setDefaultBackend(backend) }
    }

    @After
    fun tearDown() {
        for (uri in captured) context.contentResolver.delete(uri, null, null)
        instrumentation.runOnMainSync { CameraView.setDefaultBackend(CameraView.Backend.AUTO) }
    }

    @Test
    fun theCameraScreenOpensSwitchesTakesPicturesAndRecords() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var start = SystemClock.elapsedRealtime()
            tap(hasText("Full-screen photo and video"))
            val back = awaitCamera(scenario, CameraView.LensFacing.BACK)
            awaitFrames(back)
            val openMillis = SystemClock.elapsedRealtime() - start
            assertEquals(backend, onMain { back.backend })
            val backPicture = takePicture(back)

            start = SystemClock.elapsedRealtime()
            val front = switchTo(scenario, CameraView.LensFacing.FRONT)
            val switchMillis = SystemClock.elapsedRealtime() - start
            val frontPicture = takePicture(front)

            val camera = switchTo(scenario, CameraView.LensFacing.BACK)
            tap(hasText("Video"))
            compose.waitUntil(TIMEOUT_MILLIS) {
                compose.onAllNodes(hasContentDescription("Record")).fetchSemanticsNodes()
                    .isNotEmpty()
            }
            val video = record(camera)

            report(
                "openMillis" to openMillis,
                "switchMillis" to switchMillis,
                "backPicture" to backPicture,
                "frontPicture" to frontPicture,
                "video" to video,
            )
        }
    }

    /** Takes a picture with the shutter, and says what was saved and how long it took. */
    private fun takePicture(camera: CameraView): String {
        // The flash off, with the sample's own button, on a camera that has one.
        repeat(3) {
            if (onMain { camera.hasFlash() && camera.flash != CameraView.Flash.OFF }) {
                tap(hasContentDescription("Flash", substring = true))
            }
        }
        quiet(camera)
        val before = newest(MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
        val start = SystemClock.elapsedRealtime()
        tap(hasContentDescription("Take a picture"))
        val uri = awaitNew(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, before)
        val millis = SystemClock.elapsedRealtime() - start
        captured += uri
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, bounds) }
        assertTrue("the picture decodes", bounds.outWidth > 0 && bounds.outHeight > 0)
        return "${bounds.outWidth}x${bounds.outHeight}/${bounds.outMimeType}/${millis}ms"
    }

    /** Records for [RECORD_MILLIS] with the shutter, and says what was saved. */
    private fun record(camera: CameraView): String {
        quiet(camera)
        assertFalse("the torch is off", onMain { camera.isTorchEnabled })
        val before = newest(MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
        tap(hasContentDescription("Record"))
        compose.waitUntil(TIMEOUT_MILLIS) { onMain { camera.isRecording } }
        Thread.sleep(RECORD_MILLIS)
        tap(hasContentDescription("Stop recording"))
        val uri = awaitNew(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, before)
        captured += uri
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            fun read(key: Int) = retriever.extractMetadata(key)
            val duration = read(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0
            val hasVideo = read(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            val hasAudio = read(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            assertTrue("a video track", hasVideo)
            assertTrue("the recording's length: $duration ms", duration in 1_000..RECORD_MILLIS + 2_000)
            return "${read(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)}x" +
                "${read(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)}" +
                "r${read(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)}/${duration}ms/" +
                "audio=$hasAudio"
        } finally {
            retriever.release()
        }
    }

    /**
     * Clicks the one enabled control [matcher] finds, through its click action: the same
     * onClick a tap calls.
     */
    private fun tap(matcher: SemanticsMatcher) {
        val control = hasClickAction() and isEnabled() and matcher
        compose.waitUntil(TIMEOUT_MILLIS) {
            compose.onAllNodes(control).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodes(control).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    /** Turns [camera]'s shutter sound off, and checks the flash can't fire. */
    private fun quiet(camera: CameraView) {
        onMain { camera.isShutterSoundEnabled = false }
        assertFalse("the shutter sound is off", onMain { camera.isShutterSoundEnabled })
        val (hasFlash, flash) = onMain { camera.hasFlash() to camera.flash }
        assertTrue("the flash is off: hasFlash=$hasFlash flash=$flash",
            !hasFlash || flash == CameraView.Flash.OFF)
    }

    /** The newest item of this app's in [collection], or -1 for none. */
    private fun newest(collection: Uri): Long =
        context.contentResolver.query(collection, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?", arrayOf(context.packageName),
            "${MediaStore.MediaColumns._ID} DESC")?.use {
            if (it.moveToFirst()) it.getLong(0) else -1L
        } ?: -1L

    /** Waits for an item of this app's in [collection] newer than [after]. */
    private fun awaitNew(collection: Uri, after: Long): Uri {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MILLIS
        while (true) {
            val id = newest(collection)
            if (id > after) return ContentUris.withAppendedId(collection, id)
            check(SystemClock.elapsedRealtime() < deadline) { "Nothing was saved to $collection" }
            Thread.sleep(50)
        }
    }

    /**
     * Switches lens with the sample's button, and waits for the camera service to open a camera
     * facing that way and for its frames to reach the view. The view says it's open, facing the
     * new way, from the moment it's asked to switch.
     */
    private fun switchTo(
        scenario: ActivityScenario<MainActivity>,
        facing: CameraView.LensFacing,
    ): CameraView {
        val manager = context.getSystemService(CameraManager::class.java)
        val wanted = if (facing == CameraView.LensFacing.FRONT) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val ids = manager.cameraIdList.filter {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == wanted
        }.toSet()
        val freed = mutableSetOf<String>()
        var opened = false
        val watch = object : CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(cameraId: String) {
                if (cameraId in ids) freed += cameraId
            }

            override fun onCameraUnavailable(cameraId: String) {
                if (cameraId in freed) opened = true
            }
        }
        // Called back on the main thread, so the fields need no lock.
        manager.registerAvailabilityCallback(watch, Handler(Looper.getMainLooper()))
        try {
            tap(hasContentDescription("Switch lens"))
            val camera = awaitCamera(scenario, facing)
            val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MILLIS
            while (!onMain { opened }) {
                check(SystemClock.elapsedRealtime() < deadline) { "No $facing camera opened" }
                Thread.sleep(20)
            }
            awaitFrames(camera)
            return camera
        } finally {
            manager.unregisterAvailabilityCallback(watch)
        }
    }

    /** Waits for [FRAMES] new frames to reach [camera]'s view. */
    private fun awaitFrames(camera: CameraView) {
        val texture = onMain { camera.find(TextureView::class.java) }
            ?: error("The camera shows no TextureView")
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MILLIS
        var last = onMain { texture.surfaceTexture?.timestamp }
        var frames = 0
        while (frames < FRAMES) {
            check(SystemClock.elapsedRealtime() < deadline) { "No frames reached the view" }
            Thread.sleep(10)
            val now = onMain { texture.surfaceTexture?.timestamp }
            if (now != null && now != 0L && now != last) frames++
            last = now
        }
    }

    /** Waits for the sample's camera to be open with [facing], and returns it. */
    private fun awaitCamera(
        scenario: ActivityScenario<MainActivity>,
        facing: CameraView.LensFacing,
    ): CameraView {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MILLIS
        while (true) {
            var camera: CameraView? = null
            scenario.onActivity { camera = it.window.decorView.find(CameraView::class.java) }
            val found = camera
            if (found != null && onMain { found.isOpen && found.lensFacing == facing }) return found
            check(SystemClock.elapsedRealtime() < deadline) {
                "The $facing camera never opened: " +
                    (found?.let { onMain { "open=${it.isOpen} facing=${it.lensFacing}" } } ?: "none")
            }
            Thread.sleep(50)
        }
    }

    /** The first view of [type] in this view's tree, itself included. */
    private fun <T : View> View.find(type: Class<T>): T? = when {
        type.isInstance(this) -> type.cast(this)
        this is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).find(type) }
        else -> null
    }

    /** Reads [read] on the main thread. */
    private fun <T> onMain(read: () -> T): T {
        var value: Result<T>? = null
        instrumentation.runOnMainSync { value = runCatching(read) }
        return value!!.getOrThrow()
    }

    /** Logs the run's figures as a line of fields. */
    private fun report(vararg fields: Pair<String, Any?>) {
        val line = fields.joinToString(" ") { (key, value) -> "$key=$value" }
        Log.i(TAG, "sample backend=$backend sdk=${Build.VERSION.SDK_INT} model=${Build.MODEL} $line")
    }

    private companion object {
        /** The tag every result is logged under. */
        const val TAG = "SampleDeviceTest"

        /** How long anything gets to happen. */
        const val TIMEOUT_MILLIS = 20_000L

        /** How many new frames show a camera is streaming into the view. */
        const val FRAMES = 3

        /**
         * How long the shutter leaves a video recording. An emulator's CameraX recorder can take
         * over 3 s to start, and its encoder longer still to write anything.
         */
        const val RECORD_MILLIS = 5_000L
    }
}
