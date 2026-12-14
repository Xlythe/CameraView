package com.xlythe.compose.camera

import android.content.Context
import android.graphics.Matrix
import android.graphics.Rect
import android.net.Uri
import androidx.compose.runtime.mutableStateOf
import com.xlythe.view.camera.Barcode
import com.xlythe.view.camera.CameraError
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.CaptureResult
import com.xlythe.view.camera.Face
import com.xlythe.view.camera.FrameStream
import com.xlythe.view.camera.VideoStream
import com.xlythe.view.camera.VideoView
import com.xlythe.view.camera.gl.BackgroundReplacer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class ComposeControllersTest {

    private lateinit var context: Context

    @Before
    fun setup() {
        context = RuntimeEnvironment.application
    }

    @Test
    fun testVideoController() {
        val controllerState = mutableStateOf<VideoController?>(null)
        val videoView = VideoView(context)
        
        val controller = object : VideoController {
            override fun seekToFirstFrame() {
                videoView.seekToFirstFrame()
            }

            override fun play() {
                videoView.play()
            }

            override fun pause() {
                videoView.pause()
            }
        }
        
        controllerState.value = controller
        assertNotNull(controllerState.value)
    }

    @Test
    fun testCameraController() {
        val controllerState = mutableStateOf<CameraController?>(null)
        val cameraView = CameraView(context)
        val scanned = mutableListOf<IntArray>()

        val controller = object : CameraController {
            override fun takePicture() {
                cameraView.takePicture()
            }

            override fun takePicture(file: File) {
                cameraView.takePicture(file)
            }

            override fun startBurst(
                count: Int,
                onImageSaved: (uri: Uri) -> Unit,
                onFinished: (count: Int) -> Unit
            ) {}

            override fun startBurst(
                directory: File,
                count: Int,
                onImageCaptured: (file: File) -> Unit,
                onFinished: (count: Int) -> Unit
            ) {}

            override fun stopBurst() {
                cameraView.stopBurst()
            }

            override fun startRecording() {
                cameraView.startRecording()
            }

            override fun startRecording(file: File) {
                cameraView.startRecording(file)
            }

            override fun stopRecording() {
                cameraView.stopRecording()
            }

            override fun stream(): VideoStream? {
                return null
            }

            override fun toggleCamera() {
                cameraView.toggleCamera()
            }

            override fun confirmPicture() {
                cameraView.confirmPicture()
            }

            override fun confirmVideo() {
                cameraView.confirmVideo()
            }

            override fun rejectPicture() {
                cameraView.rejectPicture()
            }

            override fun rejectVideo() {
                cameraView.rejectVideo()
            }

            override fun enterBarcodeScanner(listener: (List<Barcode>) -> Unit, vararg formats: Int) {
                scanned.add(formats)
            }

            override fun exitBarcodeScanner() {}

            override fun focus(focusArea: Rect, meteringArea: Rect) {
                cameraView.focus(focusArea, meteringArea)
            }

            override fun startFrameAnalysis(
                analyzer: (frame: FrameStream.Frame) -> Unit,
                params: FrameStream.Params
            ): Boolean = false

            override fun stopFrameAnalysis() {}

            override fun setFaceDetectionListener(
                listener: ((faces: List<Face>, faceToView: Matrix) -> Unit)?
            ): Boolean = false

            override fun startPanorama(
                mode: PanoramaMode,
                onProgress: (progress: Float) -> Unit,
                onSaved: (uri: Uri) -> Unit,
                onFailed: () -> Unit
            ): Boolean = false

            override fun startPanorama(
                file: File,
                mode: PanoramaMode,
                onProgress: (progress: Float) -> Unit,
                onCaptured: (file: File) -> Unit,
                onFailed: () -> Unit
            ): Boolean = false

            override fun stopPanorama() {}

            override fun cancelPanorama() {}
            override fun enterBackgroundReplacement(replacer: BackgroundReplacer): Boolean = false

            override fun exitBackgroundReplacement() {}
        }

        controllerState.value = controller
        assertNotNull(controllerState.value)

        // A controller written against 3.0.0 still scans when asked for the highlight's
        // callbacks, and has nothing to dismiss.
        controller.enterBarcodeScanner({}, {}, {}, Barcode.Format.QR_CODE)
        controller.dismissBarcode()
        assertEquals(1, scanned.size)
        assertArrayEquals(intArrayOf(Barcode.Format.QR_CODE), scanned[0])
        // And when asked for actions beside the code, which it has nowhere to show.
        controller.enterBarcodeScanner({}, {}, {}, { _, _ -> }, { _, _ -> false },
            Barcode.Format.AZTEC)
        assertEquals(2, scanned.size)
        assertArrayEquals(intArrayOf(Barcode.Format.AZTEC), scanned[1])

        // A controller written before the suspending captures existed still compiles, and says
        // it cannot capture rather than leaving its caller waiting.
        val picture = runBlocking { controller.capturePicture() }
        val recording = runBlocking { controller.recordVideo(File("unused.mp4")) }
        assertTrue((picture as CaptureResult.Failure).error is CameraError.UnsupportedFeature)
        assertTrue((recording as CaptureResult.Failure).error is CameraError.UnsupportedFeature)

        // A controller written before the query existed promises no second camera.
        assertFalse(controller.canStreamWith(LensFacing.FRONT))
        // Nor a recording carried through a lens switch.
        assertFalse(controller.isLensSwitchWhileRecordingSupported())

        // Nor did one written before subject tracking follow anything, so it calls neither.
        val heard = mutableListOf<String>()
        controller.setSubjectTrackingListener({ heard.add("tracked") }, { heard.add("lost") })
        controller.setSubjectTrackingListener(null)
        assertTrue(heard.isEmpty())

        // A controller written before AR existed still compiles, and declines it.
        assertFalse(controller.enterAr())
        controller.exitAr()
        assertNull(controller.addArAnchor(0f, 0f))
    }
}
