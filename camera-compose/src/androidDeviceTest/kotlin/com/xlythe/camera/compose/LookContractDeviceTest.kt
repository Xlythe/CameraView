package com.xlythe.camera.compose

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.gl.SegmentationMask
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TestName
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [LookContract] on a real camera, through the backend the run names with `-e backend CAMERA2`,
 * `CAMERA_X` or `LEGACY`, and the camera it names with `-e facing BACK` or `FRONT`, in the shared
 * viewfinder: the preview as the window shows it, and the pictures and recordings as Android's
 * decoders read them back. Every number is logged under [TAG]; every capture is deleted. The
 * flash is off and the camera's sounds are silenced.
 */
@RunWith(AndroidJUnit4::class)
// PixelCopy of a window, which the preview is read from.
@SdkSuppress(minSdkVersion = 26)
class LookContractDeviceTest : LookContract() {
    /** What runs the test, and the activity's main thread. */
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The test package, whose permissions the run grants or not. */
    private val context = instrumentation.targetContext

    /** The backend this run drives. */
    private val backend: CameraView.Backend = CameraView.Backend.valueOf(
        InstrumentationRegistry.getArguments().getString("backend") ?: "CAMERA2")

    /** The camera this run opens. */
    private val facing: CameraFacing = CameraFacing.valueOf(
        InstrumentationRegistry.getArguments().getString("facing") ?: "BACK")

    /** Where this run's captures are written, and deleted from. */
    private val folder = File(context.cacheDir, "look-contract")

    /** A thread for PixelCopy's answers, since the test thread waits for them. */
    private val copies = HandlerThread("copies").apply { start() }

    /** The running test's name, for its numbers. */
    @get:Rule
    val name = TestName()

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
        copies.quitSafely()
        instrumentation.runOnMainSync {
            Scene.reset()
            CameraView.setDefaultBackend(CameraView.Backend.AUTO)
        }
    }

    override fun withLookCamera(test: suspend LookScene.() -> Unit) {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val cameraSession = await("the session") { Scene.session }
            val cameras = await("cameras are listed") {
                cameraSession.cameras.value.takeIf { it.isNotEmpty() }
            }
            val camera = cameras.firstOrNull { it.facing == facing }
            assumeTrue("a $facing camera", camera != null)
            instrumentation.runOnMainSync { Scene.open(camera!!.id.value) }
            assertIs<CameraSessionState.Open>(await("the camera opens") { Scene.opened })
            val view = await("the viewfinder shows the camera") {
                var found: BridgedCameraView? = null
                scenario.onActivity { found = it.window.decorView.find() }
                found?.takeIf { onMain { it.isOpen } }
            }
            instrumentation.runOnMainSync {
                view.setShutterSoundEnabled(false)
                view.flash = CameraView.Flash.OFF
            }
            assertEquals(backend, onMain { view.backend })
            Thread.sleep(SETTLE_MILLIS)

            val scene = object : LookScene {
                override val session = cameraSession
                override val capabilities: CameraCapabilities
                    get() = assertIs<CameraSessionState.Open>(cameraSession.state.value).capabilities
                override fun file(name: String): String = File(folder, name).path
                override suspend fun stream(millis: Long) = delay(millis)

                override suspend fun previewPixels(): Pixels = shown(scenario, view)

                override fun findPersonOnTheLeft() {
                    val provider = assertIs<CameraViewProvider>(cameraSession.provider)
                    instrumentation.runOnMainSync { provider.useTestMasks(::personOnTheLeft) }
                }

                override fun picturePixels(path: String): Pixels {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(path, bounds)
                    val sample = Integer.highestOneBit(maxOf(1, maxOf(bounds.outWidth, bounds.outHeight) / DECODE_SIDE))
                    val bitmap = assertNotNull(
                        BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample }),
                        "a picture at $path")
                    return pixelsOf(bitmap)
                }

                override suspend fun recordingPixels(path: String): Pixels {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(path)
                        val millis = assertNotNull(
                            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)).toLong()
                        val frame = assertNotNull(
                            retriever.getFrameAtTime(millis * 500, MediaMetadataRetriever.OPTION_CLOSEST),
                            "a frame of $path")
                        return pixelsOf(frame)
                    } finally {
                        retriever.release()
                    }
                }

                override fun report(test: String, vararg fields: Pair<String, Any?>) {
                    Log.i(
                        TAG,
                        "look-contract platform=android backend=$backend sdk=${Build.VERSION.SDK_INT} " +
                            "model=${Build.MODEL} camera=$facing test=$test " +
                            fields.joinToString(" ") { (name, value) -> "$name=$value" })
                }
            }
            val started = SystemClock.elapsedRealtime()
            try {
                runBlocking { scene.test() }
            } finally {
                Log.i(
                    TAG,
                    "look-contract-done backend=$backend camera=$facing test=${name.methodName} " +
                        "ms=${SystemClock.elapsedRealtime() - started}")
                instrumentation.runOnMainSync {
                    cameraSession.setLook(null)
                    Scene.camera = null
                }
            }
            await("closed") {
                cameraSession.state.value.takeIf { it == CameraSessionState.Closed }
            }
        }
    }

    /** What [view] shows now, copied from the window as the screen gets it. */
    private fun shown(scenario: ActivityScenario<ViewfinderActivity>, view: View): Pixels {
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
        PixelCopy.request(assertNotNull(window), bitmap, { result = it; done.countDown() }, Handler(copies.looper))
        assertTrue(done.await(5, TimeUnit.SECONDS) && result == PixelCopy.SUCCESS, "copied: $result")
        val region = Bitmap.createBitmap(bitmap, origin[0], origin[1], view.width, view.height)
        bitmap.recycle()
        return pixelsOf(region)
    }

    /** [bitmap]'s pixels, made smaller where it's large, and the bitmap let go. */
    private fun pixelsOf(bitmap: Bitmap): Pixels {
        val scale = minOf(1f, DECODE_SIDE.toFloat() / maxOf(bitmap.width, bitmap.height))
        val small = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1), true)
        } else {
            bitmap
        }
        val argb = IntArray(small.width * small.height)
        small.getPixels(argb, 0, small.width, 0, 0, small.width, small.height)
        val pixels = Pixels(small.width, small.height, argb)
        if (small !== bitmap) small.recycle()
        bitmap.recycle()
        return pixels
    }

    private fun View.find(): BridgedCameraView? = when (this) {
        is BridgedCameraView -> this
        is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).find() }
        else -> null
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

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

    private companion object {
        /** The tag every result is logged under. */
        const val TAG = "LookContract"

        /** How long anything gets to happen. */
        const val TIMEOUT_MILLIS = 15_000L

        /** How long a camera's preview gets to settle, its exposure and focus with it. */
        const val SETTLE_MILLIS = 1_500L

        /** The longest side pixels are compared at: enough for a mean, small enough to be quick. */
        const val DECODE_SIDE = 640

        /** The test masks' columns, enough for a sharp edge down the middle. */
        const val MASK_COLUMNS = 64

        /**
         * A mask of a person filling the left half of the frame as it's drawn, as
         * [PersonOnTheLeft] finds one on the other platforms.
         */
        fun personOnTheLeft(): SegmentationMask {
            val confidence = ByteBuffer.allocateDirect(MASK_COLUMNS * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
            for (column in 0 until MASK_COLUMNS) confidence.putFloat(if (column < MASK_COLUMNS / 2) 1f else 0f)
            confidence.rewind()
            return SegmentationMask(confidence, MASK_COLUMNS, 1, false)
        }
    }
}
