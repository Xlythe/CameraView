package com.xlythe.compose.camera

import android.Manifest
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.util.Log
import android.util.Size
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import androidx.annotation.RequiresPermission
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.xlythe.view.camera.ArAnchor
import com.xlythe.view.camera.Barcode
import com.xlythe.view.camera.Bracket
import com.xlythe.view.camera.CameraError
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.CaptureResult
import com.xlythe.view.camera.Face
import com.xlythe.view.camera.FrameStream
import com.xlythe.view.camera.MotionStream
import com.xlythe.view.camera.VideoStream
import com.xlythe.view.camera.gl.BackgroundReplacer
import com.xlythe.view.camera.gl.FaceMask
import com.xlythe.view.camera.text.RecognizedText
import com.xlythe.view.camera.text.TextRecognizer
import java.io.File

private const val TAG = "CameraController"

/**
 * Remembers a [CameraController] to hand to [Camera] and call from anywhere in the composition.
 * It exists from the first composition, before the camera does: a call made while no [Camera]
 * shows it, or before the camera opens, is logged and dropped, as the controller [Camera] used to
 * publish dropped it. [CameraController.state] says what the camera can do once it opens.
 */
@Composable
fun rememberCameraController(): CameraController = remember { HoistedCameraController() }

/**
 * The controller [rememberCameraController] remembers. [Camera] binds the controller it makes for
 * its view to this one, publishes what the camera can do through it, and gives it the settings, so
 * that [toggleCamera] changes the lens there rather than behind their back.
 */
@Stable
internal class HoistedCameraController : CameraController {
    /** The controller [Camera] made for its view, or null while no [Camera] shows this one. */
    val bound: MutableState<CameraController?> = mutableStateOf(null)

    /** What the camera can do, published by [Camera]; null while it is closed. */
    val published: MutableState<CameraState?> = mutableStateOf(null)

    /** The settings of the [Camera] showing this controller, or null for none. */
    var settings: CameraSettings? = null

    /**
     * Whether the volume keys work the shutter, as last asked, or null if never asked. Kept so a
     * camera that shows this controller later, or after a rotation, is given it too.
     */
    private var volumeKeysEnabled: Boolean? = null

    /** What holding a shutter key does, as last asked, or null if never asked; kept likewise. */
    private var keyHoldAction: KeyHoldAction? = null

    override val state: CameraState?
        get() = published.value

    /** The bound controller, or null with the call logged as dropped. */
    private fun target(call: String): CameraController? =
        bound.value ?: null.also { Log.e(TAG, "No camera is showing for $call") }

    /** What a capture reports when it is asked for while no camera shows this controller. */
    private fun unbound(): CaptureResult =
        CaptureResult.Failure(CameraError.Cancelled("No camera is showing"))

    override fun takePicture() {
        target("takePicture")?.takePicture()
    }

    override fun takePicture(file: File) {
        target("takePicture")?.takePicture(file)
    }

    override suspend fun capturePicture(file: File?): CaptureResult =
        target("capturePicture")?.capturePicture(file) ?: unbound()

    override fun startBurst(count: Int, onImageSaved: (uri: Uri) -> Unit,
            onFinished: (count: Int) -> Unit) {
        target("startBurst")?.startBurst(count, onImageSaved, onFinished) ?: onFinished(0)
    }

    override fun startBurst(directory: File, count: Int, onImageCaptured: (file: File) -> Unit,
            onFinished: (count: Int) -> Unit) {
        target("startBurst")?.startBurst(directory, count, onImageCaptured, onFinished)
            ?: onFinished(0)
    }

    override fun stopBurst() {
        target("stopBurst")?.stopBurst()
    }

    override fun takeBracket(bracket: Bracket, onImageSaved: (uri: Uri, step: Float) -> Unit,
            onFinished: (count: Int) -> Unit) {
        target("takeBracket")?.takeBracket(bracket, onImageSaved, onFinished) ?: onFinished(0)
    }

    override fun takeBracket(directory: File, bracket: Bracket,
            onImageCaptured: (file: File, step: Float) -> Unit, onFinished: (count: Int) -> Unit) {
        target("takeBracket")?.takeBracket(directory, bracket, onImageCaptured, onFinished)
            ?: onFinished(0)
    }

    override fun cancelCapture() {
        target("cancelCapture")?.cancelCapture()
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    override fun startRecording() {
        target("startRecording")?.startRecording()
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    override fun startRecording(file: File) {
        target("startRecording")?.startRecording(file)
    }

    override fun stopRecording() {
        target("stopRecording")?.stopRecording()
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    override suspend fun recordVideo(file: File?): CaptureResult =
        target("recordVideo")?.recordVideo(file) ?: unbound()

    override fun pauseRecording() {
        target("pauseRecording")?.pauseRecording()
    }

    override fun resumeRecording() {
        target("resumeRecording")?.resumeRecording()
    }

    @RequiresPermission(allOf = [Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO])
    override fun stream(): VideoStream? = target("stream")?.stream()

    @RequiresPermission(allOf = [Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO])
    override fun stream(params: VideoStream.Params): VideoStream? =
        target("stream")?.stream(params)

    /**
     * Switches the lens in the settings, which are the source of truth, so a recomposition keeps
     * it. Without settings, as for a [Camera] given none of these, the view switches itself.
     */
    override fun toggleCamera() {
        val current = settings
        if (current == null) {
            target("toggleCamera")?.toggleCamera()
            return
        }
        if (published.value?.hasFrontFacingCamera == false) {
            return
        }
        current.lensFacing =
            if (current.lensFacing == LensFacing.BACK) LensFacing.FRONT else LensFacing.BACK
    }

    /** Knows of no camera while no camera shows this controller. */
    override fun hasCamera(lensFacing: LensFacing): Boolean =
        bound.value?.hasCamera(lensFacing) ?: false

    /** Promises no second camera while no camera shows this controller. */
    override fun canStreamWith(other: LensFacing): Boolean =
        bound.value?.canStreamWith(other) ?: false

    /** Promises no switch while no camera shows this controller. */
    override fun isLensSwitchWhileRecordingSupported(): Boolean =
        bound.value?.isLensSwitchWhileRecordingSupported() ?: false

    /** Promises no inset while no camera shows this controller. */
    override fun isRecordingInsetSupported(other: CameraController): Boolean =
        bound.value?.isRecordingInsetSupported(other) ?: false

    override fun setRecordingInset(other: CameraController?, bounds: RectF?) {
        val target = bound.value
        if (target == null) {
            // Nothing is drawn without a camera, so there is nothing to take off.
            if (other != null) throw IllegalStateException("No camera shows this controller")
            return
        }
        target.setRecordingInset(other, bounds)
    }

    /** Knows of no size while no camera shows this controller. */
    override fun getVideoSize(quality: Quality): Size? = bound.value?.getVideoSize(quality)

    override fun confirmPicture() {
        target("confirmPicture")?.confirmPicture()
    }

    override fun confirmVideo() {
        target("confirmVideo")?.confirmVideo()
    }

    override fun rejectPicture() {
        target("rejectPicture")?.rejectPicture()
    }

    override fun rejectVideo() {
        target("rejectVideo")?.rejectVideo()
    }

    @Deprecated("Set CameraSettings.detections to Suggestion.BARCODE and take Camera's " +
        "onSuggestions.")
    @Suppress("DEPRECATION")
    override fun enterBarcodeScanner(listener: (List<Barcode>) -> Unit,
            @Barcode.Format vararg formats: Int) {
        target("enterBarcodeScanner")?.enterBarcodeScanner(listener, *formats)
    }

    override fun enterBarcodeScanner(
        listener: (List<Barcode>) -> Unit,
        onBarcodeChosen: (Barcode) -> Unit,
        onBarcodeDismissed: (Barcode) -> Unit,
        @Barcode.Format vararg formats: Int,
    ) {
        target("enterBarcodeScanner")
            ?.enterBarcodeScanner(listener, onBarcodeChosen, onBarcodeDismissed, *formats)
    }

    override fun enterBarcodeScanner(
        listener: (List<Barcode>) -> Unit,
        onBarcodeChosen: (Barcode) -> Unit,
        onBarcodeDismissed: (Barcode) -> Unit,
        onCreateBarcodeActions: (Barcode, Menu) -> Unit,
        onBarcodeActionClicked: (Barcode, MenuItem) -> Boolean,
        @Barcode.Format vararg formats: Int,
    ) {
        target("enterBarcodeScanner")?.enterBarcodeScanner(listener, onBarcodeChosen,
            onBarcodeDismissed, onCreateBarcodeActions, onBarcodeActionClicked, *formats)
    }

    override fun dismissBarcode() {
        target("dismissBarcode")?.dismissBarcode()
    }

    override fun exitBarcodeScanner() {
        target("exitBarcodeScanner")?.exitBarcodeScanner()
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    override fun enterTextRecognizer(@TextRecognizer.Script script: Int,
            listener: (RecognizedText) -> Unit): Boolean =
        target("enterTextRecognizer")?.enterTextRecognizer(script, listener) ?: false

    override fun exitTextRecognizer() {
        target("exitTextRecognizer")?.exitTextRecognizer()
    }

    override fun focus(focusArea: Rect, meteringArea: Rect) {
        target("focus")?.focus(focusArea, meteringArea)
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    override fun startFrameAnalysis(analyzer: (frame: FrameStream.Frame) -> Unit,
            params: FrameStream.Params): Boolean =
        target("startFrameAnalysis")?.startFrameAnalysis(analyzer, params) ?: false

    override fun stopFrameAnalysis() {
        target("stopFrameAnalysis")?.stopFrameAnalysis()
    }

    override fun startMotionStream(listener: (sample: MotionStream.Sample) -> Unit): Boolean =
        target("startMotionStream")?.startMotionStream(listener) ?: false

    override fun stopMotionStream() {
        target("stopMotionStream")?.stopMotionStream()
    }

    override fun setFaceDetectionListener(
        listener: ((faces: List<Face>, faceToView: Matrix) -> Unit)?
    ): Boolean = target("setFaceDetectionListener")?.setFaceDetectionListener(listener) ?: false

    override fun setSubjectTrackingListener(
        onTracked: ((bounds: RectF) -> Unit)?,
        onLost: () -> Unit
    ) {
        target("setSubjectTrackingListener")?.setSubjectTrackingListener(onTracked, onLost)
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    override fun startPanorama(mode: PanoramaMode, onProgress: (progress: Float) -> Unit,
            onSaved: (uri: Uri) -> Unit, onFailed: () -> Unit): Boolean =
        target("startPanorama")?.startPanorama(mode, onProgress, onSaved, onFailed) ?: false

    @RequiresPermission(Manifest.permission.CAMERA)
    override fun startPanorama(file: File, mode: PanoramaMode,
            onProgress: (progress: Float) -> Unit, onCaptured: (file: File) -> Unit,
            onFailed: () -> Unit): Boolean =
        target("startPanorama")?.startPanorama(file, mode, onProgress, onCaptured, onFailed)
            ?: false

    override fun stopPanorama() {
        target("stopPanorama")?.stopPanorama()
    }

    override fun cancelPanorama() {
        target("cancelPanorama")?.cancelPanorama()
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    override fun enterBackgroundReplacement(replacer: BackgroundReplacer): Boolean =
        target("enterBackgroundReplacement")?.enterBackgroundReplacement(replacer) ?: false

    override fun exitBackgroundReplacement() {
        target("exitBackgroundReplacement")?.exitBackgroundReplacement()
    }

    override suspend fun getLogLut(): Uri? = target("getLogLut")?.getLogLut()

    @RequiresPermission(Manifest.permission.CAMERA)
    override fun applyFaceMask(mask: FaceMask?): Boolean =
        target("applyFaceMask")?.applyFaceMask(mask) ?: false

    @RequiresPermission(Manifest.permission.CAMERA)
    override fun enterAr(onTrackingChanged: (CameraView.ArTracking) -> Unit): Boolean =
        target("enterAr")?.enterAr(onTrackingChanged) ?: false

    override fun exitAr() {
        target("exitAr")?.exitAr()
    }

    override fun addArAnchor(x: Float, y: Float): ArAnchor? =
        target("addArAnchor")?.addArAnchor(x, y)

    /** A key while no camera shows this controller is not taken, and goes elsewhere. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        bound.value?.dispatchKeyEvent(event) ?: false

    override fun setVolumeKeysEnabled(enabled: Boolean) {
        volumeKeysEnabled = enabled
        bound.value?.setVolumeKeysEnabled(enabled)
    }

    override fun setKeyHoldAction(action: KeyHoldAction) {
        keyHoldAction = action
        bound.value?.setKeyHoldAction(action)
    }

    /** Gives a camera that has just bound the key settings asked of this controller before. */
    fun applyKeySettings(controller: CameraController) {
        volumeKeysEnabled?.let(controller::setVolumeKeysEnabled)
        keyHoldAction?.let(controller::setKeyHoldAction)
    }
}
