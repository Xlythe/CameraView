package com.xlythe.compose.camera

import android.Manifest
import android.media.FakeImage
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.xlythe.view.camera.CameraError
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.CaptureResult
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader
import com.xlythe.view.camera.v2.FakeCamera2
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowPausedAsyncTask
import java.io.File

/**
 * Pictures taken through the suspending calls: [CameraController.capturePicture] from the
 * composable, and [CameraView.capturePicture] on the view, return what the picture came to.
 */
@RunWith(RobolectricTestRunner::class)
// At API 34 for the reason CameraComposableTest gives: Compose's own view needs a call the
// platform removed afterwards.
@Config(sdk = [34],
        shadows = [ShadowAvailableTextureView::class, ShadowInjectableImageReader::class])
class CaptureResultComposeTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun setUp() {
        Shadows.shadowOf(RuntimeEnvironment.getApplication())
            .grantPermissions(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        FakeCamera2.addBackAndFrontCameras(RuntimeEnvironment.getApplication())
        // The JPEG is written on AsyncTask's pool. Inline, the capture completes within the test.
        ShadowPausedAsyncTask.overrideExecutor { it.run() }
    }

    /** The controller's picture, given a file, comes back as a success with that file. */
    @Test
    fun theControllerReturnsAPictureGivenAFile() {
        val controller = composeCamera()
        val file = File.createTempFile("compose", ".jpg").apply { deleteOnExit() }
        var result: CaptureResult? = null

        CoroutineScope(Dispatchers.Unconfined).launch {
            result = controller.capturePicture(file)
        }
        compose.waitForIdle()
        assertNull("the picture is still being taken", result)
        offerFrame()
        awaitUntil { result != null }

        val success = result as CaptureResult.Success
        assertEquals(file, success.file)
        assertNotNull(success.metadata)
    }

    /** The controller's picture without a file is filed in the gallery and comes back by uri. */
    @Test
    fun theControllerReturnsAFiledPictureByUri() {
        val controller = composeCamera()
        var result: CaptureResult? = null

        CoroutineScope(Dispatchers.Unconfined).launch { result = controller.capturePicture() }
        compose.waitForIdle()
        offerFrame()
        awaitUntil { result != null }

        val success = result as CaptureResult.Success
        assertNull("the gallery owns it", success.file)
        assertTrue(success.uri.toString()
            .startsWith(MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString()))
    }

    /**
     * The view's own suspending call reports a picture it cannot take as a failure, to be read
     * with an exhaustive `when` over the errors.
     */
    @Test
    fun theViewReturnsAFailureToReadExhaustively() {
        val view = CameraView(RuntimeEnvironment.getApplication())
        var result: CaptureResult? = null

        CoroutineScope(Dispatchers.Unconfined).launch {
            result = view.capturePicture(File.createTempFile("view", ".jpg"))
        }
        awaitUntil { result != null }

        // No else branch: Kotlin reads the Java types as sealed.
        val explanation = when (val finished = result!!) {
            is CaptureResult.Success -> "saved"
            is CaptureResult.Failure -> when (finished.error) {
                is CameraError.UnsupportedFeature -> "unsupported"
                is CameraError.StorageFull -> "full"
                is CameraError.CameraDisconnected -> "disconnected"
                is CameraError.PermissionDenied -> "permission"
                is CameraError.CameraBusy -> "busy"
                is CameraError.Cancelled -> "cancelled"
                is CameraError.Unknown -> "unknown"
            }
        }
        assertEquals("a camera never opened is not open to it", "cancelled", explanation)
    }

    private fun composeCamera(): CameraController {
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(controller = controller) }
        compose.waitForIdle()
        awaitUntil { ShadowInjectableImageReader.latestReader() != null }
        return requireNotNull(controller.value)
    }

    private fun offerFrame() {
        val reader = requireNotNull(ShadowInjectableImageReader.latestReader())
        ShadowInjectableImageReader.offerImage(reader, FakeImage.jpeg(1920, 1080, EMPTY_JPEG))
    }

    private fun awaitUntil(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 30_000
        while (!done() && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
    }

    private companion object {
        /** The smallest JPEG that Exif can be written into. */
        val EMPTY_JPEG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
    }
}
