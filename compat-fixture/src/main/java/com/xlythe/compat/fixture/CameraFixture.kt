// A deprecated declaration is API until it is removed, so it is called here too.
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.xlythe.compat.fixture

import android.Manifest
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.media.AudioDeviceInfo
import android.net.Uri
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import androidx.annotation.RequiresPermission
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import com.xlythe.compose.camera.AspectRatio
import com.xlythe.compose.camera.Camera
import com.xlythe.compose.camera.CameraController
import com.xlythe.compose.camera.CameraSettings
import com.xlythe.compose.camera.CameraState
import com.xlythe.compose.camera.ColorSpace
import com.xlythe.compose.camera.DynamicRange
import com.xlythe.compose.camera.Extension
import com.xlythe.compose.camera.Flash
import com.xlythe.compose.camera.Gesture
import com.xlythe.compose.camera.KeyHoldAction
import com.xlythe.compose.camera.LensFacing
import com.xlythe.compose.camera.Metering
import com.xlythe.compose.camera.PanoramaMode
import com.xlythe.compose.camera.PhotoMode
import com.xlythe.compose.camera.PictureFormat
import com.xlythe.compose.camera.ProcessingLevel
import com.xlythe.compose.camera.Quality
import com.xlythe.compose.camera.StabilizationMode
import com.xlythe.compose.camera.VideoCodec
import com.xlythe.compose.camera.WhiteBalance
import com.xlythe.compose.camera.capturePicture
import com.xlythe.compose.camera.recordVideo
import com.xlythe.view.camera.ArAnchor
import com.xlythe.view.camera.AudioProcessor
import com.xlythe.view.camera.Barcode
import com.xlythe.view.camera.Bracket
import com.xlythe.view.camera.CameraLens
import com.xlythe.view.camera.CameraReadings
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.CaptureResult
import com.xlythe.view.camera.Face
import com.xlythe.view.camera.FrameStream
import com.xlythe.view.camera.Histogram
import com.xlythe.view.camera.MotionStream
import com.xlythe.view.camera.Suggestion
import com.xlythe.view.camera.VideoStream
import com.xlythe.view.camera.Waveform
import com.xlythe.view.camera.ZoomPreset
import com.xlythe.view.camera.gl.BackgroundReplacer
import com.xlythe.view.camera.gl.CameraTextureProvider
import com.xlythe.view.camera.gl.FaceMask
import com.xlythe.view.camera.gl.FrameRenderer
import com.xlythe.view.camera.text.RecognizedText
import java.io.File
import kotlin.time.Duration

fun qualityEntries() {
    read<Quality>(Quality.LOW)
    read<Quality>(Quality.MEDIUM)
    read<Quality>(Quality.HIGH)
    read<Quality>(Quality.MAX)
}

fun flashEntries() {
    read<Flash>(Flash.ON)
    read<Flash>(Flash.OFF)
    read<Flash>(Flash.AUTO)
}

fun lensFacingEntries() {
    read<LensFacing>(LensFacing.BACK)
    read<LensFacing>(LensFacing.FRONT)
    read<LensFacing>(LensFacing.EXTERNAL)
}

fun gestureEntries() {
    read<Gesture>(Gesture.SWIPE_VERTICAL)
    read<Gesture>(Gesture.DOUBLE_TAP)
    read<Gesture>(Gesture.LONG_PRESS_LOCK)
}

fun meteringEntries() {
    read<Metering>(Metering.MATRIX)
    read<Metering>(Metering.CENTER_WEIGHTED)
    read<Metering>(Metering.SPOT)
}

fun colorSpaceEntries() {
    read<ColorSpace>(ColorSpace.SRGB)
    read<ColorSpace>(ColorSpace.DISPLAY_P3)
}

fun processingLevelEntries() {
    read<ProcessingLevel>(ProcessingLevel.AUTO)
    read<ProcessingLevel>(ProcessingLevel.OFF)
    read<ProcessingLevel>(ProcessingLevel.FAST)
    read<ProcessingLevel>(ProcessingLevel.HIGH_QUALITY)
}

fun stabilizationModeEntries() {
    read<StabilizationMode>(StabilizationMode.OFF)
    read<StabilizationMode>(StabilizationMode.STANDARD)
    read<StabilizationMode>(StabilizationMode.PREVIEW)
    read<StabilizationMode>(StabilizationMode.OPTICAL)
}

fun aspectRatioEntries() {
    read<AspectRatio>(AspectRatio.AUTO)
    read<AspectRatio>(AspectRatio.VIEW)
    read<AspectRatio>(AspectRatio.RATIO_4_3)
    read<AspectRatio>(AspectRatio.RATIO_16_9)
    read<AspectRatio>(AspectRatio.RATIO_1_1)
}

fun pictureFormatEntries() {
    read<PictureFormat>(PictureFormat.JPEG)
    read<PictureFormat>(PictureFormat.ULTRA_HDR)
    read<PictureFormat>(PictureFormat.RAW)
    read<PictureFormat>(PictureFormat.RAW_JPEG)
    read<PictureFormat>(PictureFormat.HEIF)
}

fun videoCodecEntries() {
    read<VideoCodec>(VideoCodec.AUTO)
    read<VideoCodec>(VideoCodec.H264)
    read<VideoCodec>(VideoCodec.HEVC)
    read<VideoCodec>(VideoCodec.AV1)
}

fun dynamicRangeEntries() {
    read<DynamicRange>(DynamicRange.SDR)
    read<DynamicRange>(DynamicRange.HDR)
    read<DynamicRange>(DynamicRange.LOG)
}

fun panoramaModeEntries() {
    read<PanoramaMode>(PanoramaMode.PANORAMA)
    read<PanoramaMode>(PanoramaMode.PHOTOSPHERE)
}

fun keyHoldActionEntries() {
    read<KeyHoldAction>(KeyHoldAction.NONE)
    read<KeyHoldAction>(KeyHoldAction.RECORD)
    read<KeyHoldAction>(KeyHoldAction.BURST)
}

fun whiteBalanceEntries() {
    read<WhiteBalance>(WhiteBalance.AUTO)
    read<WhiteBalance>(WhiteBalance.DAYLIGHT)
    read<WhiteBalance>(WhiteBalance.CLOUDY)
    read<WhiteBalance>(WhiteBalance.SHADE)
    read<WhiteBalance>(WhiteBalance.TWILIGHT)
    read<WhiteBalance>(WhiteBalance.TUNGSTEN)
    read<WhiteBalance>(WhiteBalance.FLUORESCENT)
    read<WhiteBalance>(WhiteBalance.WARM_FLUORESCENT)
}

fun photoModeEntries() {
    read<PhotoMode>(PhotoMode.NONE)
    read<PhotoMode>(PhotoMode.BACKGROUND_BLUR)
    read<PhotoMode>(PhotoMode.HDR)
    read<PhotoMode>(PhotoMode.NIGHT)
    read<PhotoMode>(PhotoMode.FACE_RETOUCH)
    read<PhotoMode>(PhotoMode.AUTO)
}

fun extensionEntries() {
    read<Extension>(Extension.NONE)
    read<Extension>(Extension.BOKEH)
    read<Extension>(Extension.HDR)
    read<Extension>(Extension.NIGHT)
    read<Extension>(Extension.FACE_RETOUCH)
    read<Extension>(Extension.AUTO)
}

fun cameraStateEveryArgument() {
    read<CameraState>(CameraState(
        hasFlash = stub<Boolean>(),
        hasFrontFacingCamera = stub<Boolean>(),
        isUsingFrontFacingCamera = stub<Boolean>(),
        isZoomSupported = stub<Boolean>(),
        maxZoomLevel = stub<Int>(),
        minZoomRatio = stub<Float>(),
        maxZoomRatio = stub<Float>(),
        zoomPresets = stub<List<ZoomPreset>>(),
        isExposureCompensationSupported = stub<Boolean>(),
        minExposureCompensation = stub<Int>(),
        maxExposureCompensation = stub<Int>(),
        exposureCompensationStep = stub<Float>(),
        supportedColorSpaces = stub<Set<ColorSpace>>(),
        supportedPictureFormats = stub<Set<PictureFormat>>(),
        supportedDynamicRanges = stub<Set<DynamicRange>>(),
        supportedExtensions = stub<Set<Extension>>(),
        isStabilizationSupported = stub<Boolean>(),
        isLowLightBoostSupported = stub<Boolean>(),
        isMotionPhotoSupported = stub<Boolean>(),
        isSnapshotWhileRecordingSupported = stub<Boolean>(),
        isFaceDetectionSupported = stub<Boolean>(),
        horizontalFieldOfView = stub<Float>(),
        verticalFieldOfView = stub<Float>(),
        isRecording = stub<Boolean>(),
        isAnalyzingFrames = stub<Boolean>(),
        isFrameEffectSupported = stub<Boolean>(),
        isReplacingBackground = stub<Boolean>(),
        isCapturingPanorama = stub<Boolean>(),
        supportedSlowMotionFrameRates = stub<List<Int>>(),
        isSubjectTrackingSupported = stub<Boolean>(),
        supportedWhiteBalances = stub<Set<WhiteBalance>>(),
        isColorTemperatureSupported = stub<Boolean>(),
        minColorTemperature = stub<Int>(),
        maxColorTemperature = stub<Int>(),
        isManualExposureSupported = stub<Boolean>(),
        minIso = stub<Int>(),
        maxIso = stub<Int>(),
        minExposureTime = stub<Duration>(),
        maxExposureTime = stub<Duration>(),
        isRecordingPaused = stub<Boolean>(),
        isRecordingPauseSupported = stub<Boolean>(),
        audioInputs = stub<List<AudioDeviceInfo>>(),
        isWindNoiseReductionSupported = stub<Boolean>(),
        supportedNoiseReductions = stub<Set<ProcessingLevel>>(),
        supportedSharpenings = stub<Set<ProcessingLevel>>(),
        supportedStabilizationModes = stub<Set<StabilizationMode>>(),
        isExposureLockSupported = stub<Boolean>(),
        isWhiteBalanceLockSupported = stub<Boolean>(),
        supportedMetering = stub<Set<Metering>>(),
        supportedVideoFrameRates = stub<List<Int>>(),
        supportedVideoCodecs = stub<Set<VideoCodec>>(),
        supportedPhotoModes = stub<Set<PhotoMode>>(),
        isManualFocusSupported = stub<Boolean>(),
        minimumFocusDistance = stub<Float>(),
        isFocusDistanceCalibrated = stub<Boolean>(),
        lenses = stub<List<CameraLens>>(),
        isMicrophoneDirectionSupported = stub<Boolean>(),
        isArSupported = stub<Boolean>(),
        isInAr = stub<Boolean>(),
        arTracking = stub<CameraView.ArTracking?>(),
        isArDepthSupported = stub<Boolean>(),
    ))
}

fun cameraStateRequiredArguments() {
    read<CameraState>(CameraState())
}

fun cameraStateProperties(value: CameraState) {
    read<Boolean>(value.hasFlash)
    read<Boolean>(value.hasFrontFacingCamera)
    read<Boolean>(value.isUsingFrontFacingCamera)
    read<Boolean>(value.isZoomSupported)
    read<Int>(value.maxZoomLevel)
    read<Float>(value.minZoomRatio)
    read<Float>(value.maxZoomRatio)
    read<List<ZoomPreset>>(value.zoomPresets)
    read<Boolean>(value.isExposureCompensationSupported)
    read<Int>(value.minExposureCompensation)
    read<Int>(value.maxExposureCompensation)
    read<Float>(value.exposureCompensationStep)
    read<Set<ColorSpace>>(value.supportedColorSpaces)
    read<Set<PictureFormat>>(value.supportedPictureFormats)
    read<Set<DynamicRange>>(value.supportedDynamicRanges)
    read<Set<Extension>>(value.supportedExtensions)
    read<Boolean>(value.isStabilizationSupported)
    read<Boolean>(value.isLowLightBoostSupported)
    read<Boolean>(value.isMotionPhotoSupported)
    read<Boolean>(value.isSnapshotWhileRecordingSupported)
    read<Boolean>(value.isFaceDetectionSupported)
    read<Float>(value.horizontalFieldOfView)
    read<Float>(value.verticalFieldOfView)
    read<Boolean>(value.isRecording)
    read<Boolean>(value.isAnalyzingFrames)
    read<Boolean>(value.isFrameEffectSupported)
    read<Boolean>(value.isReplacingBackground)
    read<Boolean>(value.isCapturingPanorama)
    read<List<Int>>(value.supportedSlowMotionFrameRates)
    read<Boolean>(value.isSubjectTrackingSupported)
    read<Set<WhiteBalance>>(value.supportedWhiteBalances)
    read<Boolean>(value.isColorTemperatureSupported)
    read<Int>(value.minColorTemperature)
    read<Int>(value.maxColorTemperature)
    read<Boolean>(value.isManualExposureSupported)
    read<Int>(value.minIso)
    read<Int>(value.maxIso)
    read<Duration>(value.minExposureTime)
    read<Duration>(value.maxExposureTime)
    read<Boolean>(value.isRecordingPaused)
    read<Boolean>(value.isRecordingPauseSupported)
    read<List<AudioDeviceInfo>>(value.audioInputs)
    read<Boolean>(value.isWindNoiseReductionSupported)
    read<Set<ProcessingLevel>>(value.supportedNoiseReductions)
    read<Set<ProcessingLevel>>(value.supportedSharpenings)
    read<Set<StabilizationMode>>(value.supportedStabilizationModes)
    read<Boolean>(value.isExposureLockSupported)
    read<Boolean>(value.isWhiteBalanceLockSupported)
    read<Set<Metering>>(value.supportedMetering)
    read<List<Int>>(value.supportedVideoFrameRates)
    read<Set<VideoCodec>>(value.supportedVideoCodecs)
    read<Set<PhotoMode>>(value.supportedPhotoModes)
    read<Boolean>(value.isManualFocusSupported)
    read<Float>(value.minimumFocusDistance)
    read<Boolean>(value.isFocusDistanceCalibrated)
    read<List<CameraLens>>(value.lenses)
    read<Boolean>(value.isMicrophoneDirectionSupported)
    read<Boolean>(value.isArSupported)
    read<Boolean>(value.isInAr)
    read<CameraView.ArTracking?>(value.arTracking)
    read<Boolean>(value.isArDepthSupported)
    read<CameraState>(value.copy(
        hasFlash = stub<Boolean>(),
        hasFrontFacingCamera = stub<Boolean>(),
        isUsingFrontFacingCamera = stub<Boolean>(),
        isZoomSupported = stub<Boolean>(),
        maxZoomLevel = stub<Int>(),
        minZoomRatio = stub<Float>(),
        maxZoomRatio = stub<Float>(),
        zoomPresets = stub<List<ZoomPreset>>(),
        isExposureCompensationSupported = stub<Boolean>(),
        minExposureCompensation = stub<Int>(),
        maxExposureCompensation = stub<Int>(),
        exposureCompensationStep = stub<Float>(),
        supportedColorSpaces = stub<Set<ColorSpace>>(),
        supportedPictureFormats = stub<Set<PictureFormat>>(),
        supportedDynamicRanges = stub<Set<DynamicRange>>(),
        supportedExtensions = stub<Set<Extension>>(),
        isStabilizationSupported = stub<Boolean>(),
        isLowLightBoostSupported = stub<Boolean>(),
        isMotionPhotoSupported = stub<Boolean>(),
        isSnapshotWhileRecordingSupported = stub<Boolean>(),
        isFaceDetectionSupported = stub<Boolean>(),
        horizontalFieldOfView = stub<Float>(),
        verticalFieldOfView = stub<Float>(),
        isRecording = stub<Boolean>(),
        isAnalyzingFrames = stub<Boolean>(),
        isFrameEffectSupported = stub<Boolean>(),
        isReplacingBackground = stub<Boolean>(),
        isCapturingPanorama = stub<Boolean>(),
        supportedSlowMotionFrameRates = stub<List<Int>>(),
        isSubjectTrackingSupported = stub<Boolean>(),
        supportedWhiteBalances = stub<Set<WhiteBalance>>(),
        isColorTemperatureSupported = stub<Boolean>(),
        minColorTemperature = stub<Int>(),
        maxColorTemperature = stub<Int>(),
        isManualExposureSupported = stub<Boolean>(),
        minIso = stub<Int>(),
        maxIso = stub<Int>(),
        minExposureTime = stub<Duration>(),
        maxExposureTime = stub<Duration>(),
        isRecordingPaused = stub<Boolean>(),
        isRecordingPauseSupported = stub<Boolean>(),
        audioInputs = stub<List<AudioDeviceInfo>>(),
        isWindNoiseReductionSupported = stub<Boolean>(),
        supportedNoiseReductions = stub<Set<ProcessingLevel>>(),
        supportedSharpenings = stub<Set<ProcessingLevel>>(),
        supportedStabilizationModes = stub<Set<StabilizationMode>>(),
        isExposureLockSupported = stub<Boolean>(),
        isWhiteBalanceLockSupported = stub<Boolean>(),
        supportedMetering = stub<Set<Metering>>(),
        supportedVideoFrameRates = stub<List<Int>>(),
        supportedVideoCodecs = stub<Set<VideoCodec>>(),
        supportedPhotoModes = stub<Set<PhotoMode>>(),
        isManualFocusSupported = stub<Boolean>(),
        minimumFocusDistance = stub<Float>(),
        isFocusDistanceCalibrated = stub<Boolean>(),
        lenses = stub<List<CameraLens>>(),
        isMicrophoneDirectionSupported = stub<Boolean>(),
        isArSupported = stub<Boolean>(),
        isInAr = stub<Boolean>(),
        arTracking = stub<CameraView.ArTracking?>(),
        isArDepthSupported = stub<Boolean>(),
    ))
}

@RequiresPermission(allOf = [Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO])
fun cameraControllerMembers(value: CameraController) {
    read<CameraState?>(value.state)
    value.takePicture()
    value.takePicture(
        file = stub<File>(),
    )
    value.startBurst(
        count = stub<Int>(),
        onImageSaved = stub<(uri: Uri) -> Unit>(),
        onFinished = stub<(count: Int) -> Unit>(),
    )
    value.startBurst(
        count = stub<Int>(),
    )
    value.startBurst(
        directory = stub<File>(),
        count = stub<Int>(),
        onImageCaptured = stub<(file: File) -> Unit>(),
        onFinished = stub<(count: Int) -> Unit>(),
    )
    value.startBurst(
        directory = stub<File>(),
        count = stub<Int>(),
    )
    value.stopBurst()
    value.takeBracket(
        bracket = stub<Bracket>(),
        onImageSaved = stub<(uri: Uri, step: Float) -> Unit>(),
        onFinished = stub<(count: Int) -> Unit>(),
    )
    value.takeBracket(
        bracket = stub<Bracket>(),
    )
    value.takeBracket(
        directory = stub<File>(),
        bracket = stub<Bracket>(),
        onImageCaptured = stub<(file: File, step: Float) -> Unit>(),
        onFinished = stub<(count: Int) -> Unit>(),
    )
    value.takeBracket(
        directory = stub<File>(),
        bracket = stub<Bracket>(),
    )
    value.cancelCapture()
    value.startRecording()
    value.startRecording(
        file = stub<File>(),
    )
    value.stopRecording()
    value.pauseRecording()
    value.resumeRecording()
    read<VideoStream?>(value.stream())
    read<VideoStream?>(value.stream(
        params = stub<VideoStream.Params>(),
    ))
    value.toggleCamera()
    read<Boolean>(value.hasCamera(
        lensFacing = stub<LensFacing>(),
    ))
    read<Boolean>(value.canStreamWith(
        other = stub<LensFacing>(),
    ))
    value.confirmPicture()
    value.confirmVideo()
    value.rejectPicture()
    value.rejectVideo()
    value.enterBarcodeScanner(
        listener = stub<(List<Barcode>) -> Unit>(),
        formats = stub<IntArray>(),
    )
    value.enterBarcodeScanner(
        listener = stub<(List<Barcode>) -> Unit>(),
        onBarcodeChosen = stub<(Barcode) -> Unit>(),
        onBarcodeDismissed = stub<(Barcode) -> Unit>(),
        formats = stub<IntArray>(),
    )
    value.enterBarcodeScanner(
        listener = stub<(List<Barcode>) -> Unit>(),
        onBarcodeChosen = stub<(Barcode) -> Unit>(),
        onBarcodeDismissed = stub<(Barcode) -> Unit>(),
        onCreateBarcodeActions = stub<(Barcode, Menu) -> Unit>(),
        onBarcodeActionClicked = stub<(Barcode, MenuItem) -> Boolean>(),
        formats = stub<IntArray>(),
    )
    value.dismissBarcode()
    value.exitBarcodeScanner()
    read<Boolean>(value.enterTextRecognizer(
        script = stub<Int>(),
        listener = stub<(RecognizedText) -> Unit>(),
    ))
    read<Boolean>(value.enterTextRecognizer(
        listener = stub<(RecognizedText) -> Unit>(),
    ))
    value.exitTextRecognizer()
    value.focus(
        focusArea = stub<Rect>(),
        meteringArea = stub<Rect>(),
    )
    read<Boolean>(value.startFrameAnalysis(
        analyzer = stub<(frame: FrameStream.Frame) -> Unit>(),
        params = stub<FrameStream.Params>(),
    ))
    read<Boolean>(value.startFrameAnalysis(
        analyzer = stub<(frame: FrameStream.Frame) -> Unit>(),
    ))
    value.stopFrameAnalysis()
    read<Boolean>(value.startMotionStream(
        listener = stub<(sample: MotionStream.Sample) -> Unit>(),
    ))
    value.stopMotionStream()
    read<Boolean>(value.setFaceDetectionListener(
        listener = stub<((faces: List<Face>, faceToView: Matrix) -> Unit)?>(),
    ))
    value.setSubjectTrackingListener(
        onTracked = stub<((bounds: RectF) -> Unit)?>(),
        onLost = stub<() -> Unit>(),
    )
    value.setSubjectTrackingListener(
        onTracked = stub<((bounds: RectF) -> Unit)?>(),
    )
    read<Boolean>(value.startPanorama(
        mode = stub<PanoramaMode>(),
        onProgress = stub<(progress: Float) -> Unit>(),
        onSaved = stub<(uri: Uri) -> Unit>(),
        onFailed = stub<() -> Unit>(),
    ))
    read<Boolean>(value.startPanorama())
    read<Boolean>(value.startPanorama(
        file = stub<File>(),
        mode = stub<PanoramaMode>(),
        onProgress = stub<(progress: Float) -> Unit>(),
        onCaptured = stub<(file: File) -> Unit>(),
        onFailed = stub<() -> Unit>(),
    ))
    read<Boolean>(value.startPanorama(
        file = stub<File>(),
    ))
    value.stopPanorama()
    value.cancelPanorama()
    read<Boolean>(value.enterBackgroundReplacement(
        replacer = stub<BackgroundReplacer>(),
    ))
    value.exitBackgroundReplacement()
    read<Boolean>(value.applyFaceMask(
        mask = stub<FaceMask?>(),
    ))
    read<Boolean>(value.dispatchKeyEvent(
        event = stub<KeyEvent>(),
    ))
    value.setVolumeKeysEnabled(
        enabled = stub<Boolean>(),
    )
    value.setKeyHoldAction(
        action = stub<KeyHoldAction>(),
    )
    read<Boolean>(value.enterAr(
        onTrackingChanged = stub<(CameraView.ArTracking) -> Unit>(),
    ))
    read<Boolean>(value.enterAr())
    value.exitAr()
    read<ArAnchor?>(value.addArAnchor(
        x = stub<Float>(),
        y = stub<Float>(),
    ))
}

@RequiresPermission(allOf = [Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO])
suspend fun cameraControllerSuspendingMembers(value: CameraController) {
    read<CaptureResult>(value.capturePicture(
        file = stub<File?>(),
    ))
    read<CaptureResult>(value.capturePicture())
    read<CaptureResult>(value.recordVideo(
        file = stub<File?>(),
    ))
    read<CaptureResult>(value.recordVideo())
    read<Uri?>(value.getLogLut())
}

/** Implements only what [CameraController] leaves abstract, as a test's fake does. */
class FakeCameraController : CameraController {
    override val state: CameraState? = stub()
    override fun takePicture() {}
    override fun takePicture(file: File) {}
    override fun startBurst(
        count: Int,
        onImageSaved: (uri: Uri) -> Unit,
        onFinished: (count: Int) -> Unit,
    ) {}
    override fun startBurst(
        directory: File,
        count: Int,
        onImageCaptured: (file: File) -> Unit,
        onFinished: (count: Int) -> Unit,
    ) {}
    override fun stopBurst() {}
    override fun startRecording() {}
    override fun startRecording(file: File) {}
    override fun stopRecording() {}
    override fun stream(): VideoStream? = stub()
    override fun toggleCamera() {}
    override fun confirmPicture() {}
    override fun confirmVideo() {}
    override fun rejectPicture() {}
    override fun rejectVideo() {}
    override fun enterBarcodeScanner(listener: (List<Barcode>) -> Unit, vararg formats: Int) {}
    override fun exitBarcodeScanner() {}
    override fun focus(focusArea: Rect, meteringArea: Rect) {}
    override fun startFrameAnalysis(
        analyzer: (frame: FrameStream.Frame) -> Unit,
        params: FrameStream.Params,
    ): Boolean = stub()
    override fun stopFrameAnalysis() {}
    override fun setFaceDetectionListener(
        listener: ((faces: List<Face>, faceToView: Matrix) -> Unit)?,
    ): Boolean = stub()
    override fun startPanorama(
        mode: PanoramaMode,
        onProgress: (progress: Float) -> Unit,
        onSaved: (uri: Uri) -> Unit,
        onFailed: () -> Unit,
    ): Boolean = stub()
    override fun startPanorama(
        file: File,
        mode: PanoramaMode,
        onProgress: (progress: Float) -> Unit,
        onCaptured: (file: File) -> Unit,
        onFailed: () -> Unit,
    ): Boolean = stub()
    override fun stopPanorama() {}
    override fun cancelPanorama() {}
    override fun enterBackgroundReplacement(replacer: BackgroundReplacer): Boolean = stub()
    override fun exitBackgroundReplacement() {}
}

@RequiresPermission(Manifest.permission.CAMERA)
@Composable
fun CameraEveryArgument() {
    Camera(
        settings = stub<CameraSettings>(),
        controller = stub<CameraController>(),
        modifier = stub<Modifier>(),
        frameRenderer = stub<FrameRenderer?>(),
        cameraTextureProvider = stub<CameraTextureProvider?>(),
        audioProcessor = stub<AudioProcessor?>(),
        onShutter = stub<() -> Unit>(),
        onImageConfirmation = stub<() -> Unit>(),
        onImageCaptured = stub<(file: File) -> Unit>(),
        onImageSaved = stub<(uri: Uri) -> Unit>(),
        onImageCaptureFailed = stub<() -> Unit>(),
        onVideoConfirmation = stub<() -> Unit>(),
        onVideoCaptured = stub<(file: File) -> Unit>(),
        onVideoSaved = stub<(uri: Uri) -> Unit>(),
        onVideoCaptureFailed = stub<() -> Unit>(),
        onCameraOpened = stub<() -> Unit>(),
        onCameraClosed = stub<() -> Unit>(),
        onGesture = stub<(gesture: Gesture) -> Unit>(),
        onCountdown = stub<(remainingMillis: Long) -> Unit>(),
        onCountdownCancelled = stub<() -> Unit>(),
        onReadings = stub<((readings: CameraReadings) -> Unit)?>(),
        onAudioLevel = stub<((peakDbfs: Float, rmsDbfs: Float) -> Unit)?>(),
        onHistogram = stub<((histogram: Histogram) -> Unit)?>(),
        onWaveform = stub<((waveform: Waveform) -> Unit)?>(),
        onSuggestions = stub<(suggestions: List<Suggestion>) -> Unit>(),
        onCreateSuggestionActions = stub<((suggestion: Suggestion, menu: Menu) -> Unit)?>(),
        onSuggestionActionClicked = stub<(suggestion: Suggestion, item: MenuItem) -> Boolean>(),
    )
}

@RequiresPermission(Manifest.permission.CAMERA)
@Composable
fun CameraRequiredArguments() {
    Camera()
}

@RequiresPermission(Manifest.permission.CAMERA)
@Composable
fun CameraEveryArgument2() {
    Camera(
        modifier = stub<Modifier>(),
        quality = stub<Quality>(),
        flash = stub<Flash>(),
        lensFacing = stub<LensFacing>(),
        pinchToZoom = stub<Boolean>(),
        gestures = stub<Set<Gesture>>(),
        maxVideoDuration = stub<Long?>(),
        maxVideoSize = stub<Long?>(),
        imageConfirmationEnabled = stub<Boolean>(),
        videoConfirmationEnabled = stub<Boolean>(),
        matchPreviewAspectRatioEnabled = stub<Boolean>(),
        zoomRatio = stub<Float?>(),
        animateZoom = stub<Boolean>(),
        exposureCompensation = stub<Int>(),
        torchEnabled = stub<Boolean>(),
        colorSpace = stub<ColorSpace>(),
        pictureFormat = stub<PictureFormat>(),
        dynamicRange = stub<DynamicRange>(),
        extension = stub<Extension>(),
        pictureQuality = stub<Int>(),
        stabilizationEnabled = stub<Boolean>(),
        lowLightBoostEnabled = stub<Boolean>(),
        motionPhotoEnabled = stub<Boolean>(),
        timeLapseSpeed = stub<Int>(),
        slowMotionFrameRate = stub<Int>(),
        shutterSoundEnabled = stub<Boolean>(),
        shutterSound = stub<Int>(),
        gridEnabled = stub<Boolean>(),
        levelEnabled = stub<Boolean>(),
        barcodeHighlightEnabled = stub<Boolean>(),
        frameRenderer = stub<FrameRenderer?>(),
        cameraTextureProvider = stub<CameraTextureProvider?>(),
        controller = stub<MutableState<CameraController?>>(),
        state = stub<MutableState<CameraState?>>(),
        onShutter = stub<() -> Unit>(),
        onImageConfirmation = stub<() -> Unit>(),
        onImageCaptured = stub<(file: File) -> Unit>(),
        onImageSaved = stub<(uri: Uri) -> Unit>(),
        onImageCaptureFailed = stub<() -> Unit>(),
        onVideoConfirmation = stub<() -> Unit>(),
        onVideoCaptured = stub<(file: File) -> Unit>(),
        onVideoSaved = stub<(uri: Uri) -> Unit>(),
        onVideoCaptureFailed = stub<() -> Unit>(),
        onCameraOpened = stub<() -> Unit>(),
        onCameraClosed = stub<() -> Unit>(),
        onGesture = stub<(gesture: Gesture) -> Unit>(),
        onZoomChanged = stub<(ratio: Float) -> Unit>(),
    )
}

@RequiresPermission(Manifest.permission.CAMERA)
@Composable
fun CameraRequiredArguments2() {
    Camera(
        controller = stub<MutableState<CameraController?>>(),
    )
}

@RequiresPermission(Manifest.permission.CAMERA)
@Composable
fun CameraEveryArgument3() {
    Camera(
        modifier = stub<Modifier>(),
        quality = stub<Quality>(),
        flash = stub<Flash>(),
        lensFacing = stub<LensFacing>(),
        pinchToZoom = stub<Boolean>(),
        maxVideoDuration = stub<Long?>(),
        maxVideoSize = stub<Long?>(),
        imageConfirmationEnabled = stub<Boolean>(),
        videoConfirmationEnabled = stub<Boolean>(),
        matchPreviewAspectRatioEnabled = stub<Boolean>(),
        zoomLevel = stub<Int?>(),
        exposureCompensation = stub<Int>(),
        torchEnabled = stub<Boolean>(),
        colorSpace = stub<ColorSpace>(),
        pictureFormat = stub<PictureFormat>(),
        dynamicRange = stub<DynamicRange>(),
        extension = stub<Extension>(),
        pictureQuality = stub<Int>(),
        stabilizationEnabled = stub<Boolean>(),
        lowLightBoostEnabled = stub<Boolean>(),
        shutterSoundEnabled = stub<Boolean>(),
        shutterSound = stub<Int>(),
        controller = stub<MutableState<CameraController?>>(),
        state = stub<MutableState<CameraState?>>(),
        onShutter = stub<() -> Unit>(),
        onImageConfirmation = stub<() -> Unit>(),
        onImageCaptured = stub<(file: File) -> Unit>(),
        onImageSaved = stub<(uri: Uri) -> Unit>(),
        onImageCaptureFailed = stub<() -> Unit>(),
        onVideoConfirmation = stub<() -> Unit>(),
        onVideoCaptured = stub<(file: File) -> Unit>(),
        onVideoSaved = stub<(uri: Uri) -> Unit>(),
        onVideoCaptureFailed = stub<() -> Unit>(),
        onCameraOpened = stub<() -> Unit>(),
        onCameraClosed = stub<() -> Unit>(),
    )
}

@RequiresPermission(Manifest.permission.CAMERA)
@Composable
fun CameraRequiredArguments3() {
    Camera(
        zoomLevel = stub<Int?>(),
        controller = stub<MutableState<CameraController?>>(),
    )
}
