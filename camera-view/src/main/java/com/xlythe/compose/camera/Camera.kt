package com.xlythe.compose.camera

import android.Manifest
import android.annotation.SuppressLint
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.media.AudioDeviceInfo
import android.net.Uri
import android.os.Build
import android.os.Parcelable
import android.util.Log
import android.util.Size
import android.util.SparseArray
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import androidx.annotation.RawRes
import androidx.annotation.RequiresPermission
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.xlythe.view.camera.ArAnchor
import com.xlythe.view.camera.AudioProcessor
import com.xlythe.view.camera.Barcode
import com.xlythe.view.camera.CameraError
import com.xlythe.view.camera.Bracket
import com.xlythe.view.camera.CameraLens
import com.xlythe.view.camera.CameraReadings
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.CaptureResult
import com.xlythe.view.camera.Face
import com.xlythe.view.camera.FrameStream
import com.xlythe.view.camera.Histogram
import com.xlythe.view.camera.MotionStream
import com.xlythe.view.camera.ICameraModule
import com.xlythe.view.camera.Suggestion
import com.xlythe.view.camera.VideoStream
import com.xlythe.view.camera.Waveform
import com.xlythe.view.camera.ZoomPreset
import com.xlythe.view.camera.suggestionFlow
import com.xlythe.view.camera.gl.BackgroundReplacer
import com.xlythe.view.camera.gl.CameraTextureProvider
import com.xlythe.view.camera.gl.ColorLut
import com.xlythe.view.camera.gl.FaceMask
import com.xlythe.view.camera.gl.FrameRenderer
import com.xlythe.view.camera.text.RecognizedText
import com.xlythe.view.camera.text.TextRecognizer
import java.io.File
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val TAG = "Camera"

enum class Quality {
    LOW,
    MEDIUM,
    HIGH,
    /** Video at 4K and the largest picture the camera offers apps. See [CameraView.Quality.MAX]. */
    MAX
}

enum class Flash {
    ON,
    OFF,
    AUTO
}

enum class LensFacing {
    BACK,
    FRONT,
    /**
     * A camera plugged into the device, such as a USB webcam, where the device offers one to
     * apps. [CameraController.hasCamera] says whether one is plugged in now.
     */
    EXTERNAL
}

/** A gesture on the preview that [Camera] reports to onGesture once it is in gestures. */
enum class Gesture {
    /**
     * A swipe up or down across the preview, at least a tenth of its height and mostly vertical.
     * Samsung's camera switches between the front and back cameras on it.
     */
    SWIPE_VERTICAL,
    /**
     * Two taps in quick succession at about the same place, on which Instagram and Snapchat switch
     * cameras. The first tap still focuses; the second only reports the gesture.
     */
    DOUBLE_TAP,
    /**
     * A finger held still on the preview, on which Samsung's and Pixel's cameras lock exposure and
     * focus. The camera focuses and meters there and holds both, with the reticle kept up in its
     * locked colour, until the next tap; it is reported once both are held.
     */
    LONG_PRESS_LOCK
}

/** How the camera meters the scene to set its exposure. See [CameraState.supportedMetering]. */
enum class Metering {
    /** The whole frame, as the camera weighs it itself. */
    MATRIX,
    /** The whole frame, weighted towards the middle. */
    CENTER_WEIGHTED,
    /** A small spot where the preview was last tapped or focused on, or the middle before that. */
    SPOT
}

/** The range of colours a picture is recorded in. See [CameraState.supportedColorSpaces]. */
enum class ColorSpace {
    SRGB,
    DISPLAY_P3
}

/** How much a camera processes noise or edges. See [CameraView.ProcessingLevel]. */
enum class ProcessingLevel {
    AUTO,
    OFF,
    FAST,
    HIGH_QUALITY
}

/** Which stabilization a camera applies. See [CameraView.StabilizationMode]. */
enum class StabilizationMode {
    OFF,
    STANDARD,
    PREVIEW,
    OPTICAL
}

/** The shape pictures and recordings are taken in. See [CameraView.AspectRatio]. */
enum class AspectRatio {
    AUTO,
    VIEW,
    RATIO_4_3,
    RATIO_16_9,
    RATIO_1_1
}

/**
 * The file a picture is written as. See [CameraState.supportedPictureFormats], and
 * [CameraView.PictureFormat] for what each writes.
 */
enum class PictureFormat {
    JPEG,
    ULTRA_HDR,
    RAW,
    RAW_JPEG,
    HEIF
}

/**
 * The codec a recording's video is encoded with. See [CameraState.supportedVideoCodecs] and
 * [CameraSettings.videoCodec].
 */
enum class VideoCodec {
    /** The camera's own choice for the quality, which is usually H.264. */
    AUTO,
    /** H.264 (AVC), which plays everywhere. */
    H264,
    /** H.265 (HEVC), about half H.264's size for the same picture. */
    HEVC,
    /** AV1, smaller again, which few phones encode and older players can't play. */
    AV1
}

/** Standard or high dynamic range video. See [CameraState.supportedDynamicRanges]. */
enum class DynamicRange {
    SDR,
    HDR,
    /**
     * A flat log recording for grading, in 10 bits, previewed through the LUT that
     * `ColorLut.logLut()` hands out. [CameraState.supportedDynamicRanges] says where it can be
     * recorded.
     */
    LOG
}

/** What a sweep covers. See [CameraController.startPanorama]. */
enum class PanoramaMode {
    /** All the way round, at the height the sweep starts at. */
    PANORAMA,

    /** Everything, from straight up to straight down. */
    PHOTOSPHERE
}

/** What holding a shutter key or the stylus's button does. See [CameraController.setKeyHoldAction]. */
enum class KeyHoldAction {
    /** Nothing more: the picture is taken when the key is let go. */
    NONE,
    /** Records until the key is let go, as Pixel cameras do. Needs RECORD_AUDIO. */
    RECORD,
    /** Takes a burst, filed in the gallery, until the key is let go, as Samsung's camera does. */
    BURST
}

/** The kind of light the camera balances white for. See [CameraState.supportedWhiteBalances]. */
enum class WhiteBalance {
    /** The camera judges the light itself. */
    AUTO,
    /** Direct sunlight, about 5500 K. */
    DAYLIGHT,
    /** An overcast sky, about 6500 K. */
    CLOUDY,
    /** Open shade under a clear sky, about 7500 K. */
    SHADE,
    /** The light after sunset, which is warm and low. */
    TWILIGHT,
    /** Household and studio bulbs, about 2800 K. */
    TUNGSTEN,
    /** Cool white fluorescent tubes, about 4000 K. */
    FLUORESCENT,
    /** Warm white fluorescent tubes, about 3000 K. */
    WARM_FLUORESCENT
}

/**
 * A way of taking pictures, such as a night mode, through the phone maker's own processing where
 * the camera has it and the library's where it does not. See [CameraSettings.photoMode] and
 * [CameraState.supportedPhotoModes].
 */
enum class PhotoMode {
    /** The camera's ordinary pictures. */
    NONE,
    /** Keeps the subject sharp and blurs what is behind them, as a portrait mode does. */
    BACKGROUND_BLUR,
    /** Combines several frames, so a scene's bright and dark parts both keep detail. */
    HDR,
    /** Combines several frames of a dark scene into one brighter, less noisy picture. */
    NIGHT,
    /** Smooths skin and evens out the faces in the picture. */
    FACE_RETOUCH,
    /** Lets the camera choose among its other modes, scene by scene. */
    AUTO
}

/** One of the phone maker's own photo modes. */
@Deprecated("Use PhotoMode, where BOKEH is BACKGROUND_BLUR and each other value keeps its name.",
    ReplaceWith("PhotoMode"))
enum class Extension {
    NONE,
    BOKEH,
    HDR,
    NIGHT,
    FACE_RETOUCH,
    AUTO
}

/**
 * What the camera can do, and what it is doing.
 *
 * Everything else [Camera] takes is a request the caller makes; these are the camera's answers,
 * which is why they are published rather than passed in. Ask before offering a control: a request
 * the active camera cannot honour is logged and dropped rather than applied, so a button for one
 * does nothing at all.
 *
 * A closed camera has no answers to give, so the published state is null until one opens. It is a
 * snapshot rather than a stream, taken when the camera opens, when [Camera] recomposes, and after
 * a [CameraController] action that changes it; one that finds nothing new publishes an equal value
 * and so does not recompose the caller.
 *
 * The defaults describe a camera that can do nothing, for a preview or a test that needs to stand
 * one in.
 */
data class CameraState(
    val hasFlash: Boolean = false,
    val hasFrontFacingCamera: Boolean = false,
    val isUsingFrontFacingCamera: Boolean = false,
    val isZoomSupported: Boolean = false,
    /** The far end of the range [Camera]'s zoomLevel accepts; 0 is the widest lens there is. */
    @Deprecated("Only the deprecated zoomLevel used it. Zoom by ratio, from minZoomRatio to " +
        "maxZoomRatio.")
    val maxZoomLevel: Int = 0,
    /** The widest [Camera]'s zoomRatio reaches: below 1 on a phone with an ultra-wide lens. */
    val minZoomRatio: Float = 1f,
    /** The furthest [Camera]'s zoomRatio reaches, or 1 on a camera that cannot zoom. */
    val maxZoomRatio: Float = 1f,
    /**
     * The zoom stops worth a button each, in increasing order. Always holds 1, the main lens, and
     * otherwise one stop per lens and 2 where the main sensor can crop to it without upscaling.
     * Each has the exact ratio to pass as zoomRatio and a rounded label to show.
     */
    val zoomPresets: List<ZoomPreset> = emptyList(),
    /**
     * Whether [Camera]'s exposureCompensation does anything on this camera. Where it is false the
     * range and the step are all 0.
     */
    val isExposureCompensationSupported: Boolean = false,
    /** The lowest index exposureCompensation accepts, which darkens the picture furthest. */
    val minExposureCompensation: Int = 0,
    /** The highest index exposureCompensation accepts, which brightens the picture furthest. */
    val maxExposureCompensation: Int = 0,
    /**
     * How many EV one exposure compensation index is worth, such as 1/3 or 1/6, or 0 where the
     * camera cannot compensate. An index times the step is the shift in EV to show a user.
     */
    val exposureCompensationStep: Float = 0f,
    /** Always holds at least [ColorSpace.SRGB], which every camera can produce. */
    val supportedColorSpaces: Set<ColorSpace> = emptySet(),
    /** Always holds at least [PictureFormat.JPEG], which every camera can write. */
    val supportedPictureFormats: Set<PictureFormat> = emptySet(),
    val supportedDynamicRanges: Set<DynamicRange> = emptySet(),
    @Deprecated("Read supportedPhotoModes.", ReplaceWith("supportedPhotoModes"))
    val supportedExtensions: Set<@Suppress("DEPRECATION") Extension> = emptySet(),
    val isStabilizationSupported: Boolean = false,
    val isLowLightBoostSupported: Boolean = false,
    /** Whether [Camera]'s motionPhotoEnabled can make this camera's pictures motion photos. */
    val isMotionPhotoSupported: Boolean = false,
    /** Whether [CameraController.takePicture] works while a recording is running. */
    val isSnapshotWhileRecordingSupported: Boolean = false,
    val isFaceDetectionSupported: Boolean = false,
    /**
     * The angle of view in degrees, which turns a bearing in the world into a position on the
     * preview. It narrows as the camera zooms in, so the snapshot taken after a zoom is the one to
     * read.
     */
    val horizontalFieldOfView: Float = 0f,
    val verticalFieldOfView: Float = 0f,
    val isRecording: Boolean = false,
    val isAnalyzingFrames: Boolean = false,
    /**
     * Whether [Camera]'s frameRenderer and cameraTextureProvider reach the camera's frames. A
     * camera that cannot draw them takes them and keeps showing its own frames.
     */
    val isFrameEffectSupported: Boolean = false,
    /** Whether [CameraController.enterBackgroundReplacement] is in force. */
    val isReplacingBackground: Boolean = false,
    /** Whether a panorama or photosphere is being swept or saved. */
    val isCapturingPanorama: Boolean = false,
    /**
     * The frame rates [Camera]'s slowMotionFrameRate records at on this camera, slowest first, or
     * empty where it cannot record slow motion.
     */
    val supportedSlowMotionFrameRates: List<Int> = emptyList(),
    /** Whether [CameraController.setSubjectTrackingListener] can follow a tapped subject. */
    val isSubjectTrackingSupported: Boolean = false,
    /** The white balance presets this camera offers, which always include [WhiteBalance.AUTO]. */
    val supportedWhiteBalances: Set<WhiteBalance> = emptySet(),
    /** Whether this camera balances white for a colour temperature of the app's. */
    val isColorTemperatureSupported: Boolean = false,
    /**
     * The lowest colour temperature, in kelvin, this camera balances white for, or 0 where
     * [isColorTemperatureSupported] is false.
     */
    val minColorTemperature: Int = 0,
    /**
     * The highest colour temperature, in kelvin, this camera balances white for, or 0 where
     * [isColorTemperatureSupported] is false.
     */
    val maxColorTemperature: Int = 0,
    /** Whether this camera exposes at an ISO and for a time of the app's. */
    val isManualExposureSupported: Boolean = false,
    /** The lowest ISO this camera takes, or 0 where it takes none. */
    val minIso: Int = 0,
    /** The highest ISO this camera takes, or 0 where it takes none. */
    val maxIso: Int = 0,
    /** The shortest exposure time this camera takes, or zero where it takes none. */
    val minExposureTime: Duration = Duration.ZERO,
    /** The longest exposure time this camera takes for a picture, or zero where it takes none. */
    val maxExposureTime: Duration = Duration.ZERO,
    /** Whether a recording is running and paused by [CameraController.pauseRecording]. */
    val isRecordingPaused: Boolean = false,
    /**
     * Whether [CameraController.pauseRecording] can pause a recording on this camera: the one
     * running, or else one started with the settings as they stand. Every camera can from API 30,
     * and pause a time-lapse drawn through GL from API 24.
     */
    val isRecordingPauseSupported: Boolean = false,
    /**
     * The sound inputs [CameraSettings.audioInput] takes: the built-in microphones and whatever
     * is plugged in or paired, as they were when the camera opened or last recomposed.
     */
    val audioInputs: List<AudioDeviceInfo> = emptyList(),
    /** Whether [CameraSettings.windNoiseReductionEnabled] cuts wind here. */
    val isWindNoiseReductionSupported: Boolean = false,
    /** The levels [CameraSettings.noiseReduction] takes on this camera, always with AUTO. */
    val supportedNoiseReductions: Set<ProcessingLevel> = setOf(ProcessingLevel.AUTO),
    /** The levels [CameraSettings.sharpening] takes on this camera, always with AUTO. */
    val supportedSharpenings: Set<ProcessingLevel> = setOf(ProcessingLevel.AUTO),
    /** The modes [CameraSettings.stabilizationMode] takes on this camera, always with OFF. */
    val supportedStabilizationModes: Set<StabilizationMode> = setOf(StabilizationMode.OFF),
    /** Whether this camera can hold its automatic exposure where it has settled. */
    val isExposureLockSupported: Boolean = false,
    /** Whether this camera can hold its automatic white balance where it has settled. */
    val isWhiteBalanceLockSupported: Boolean = false,
    /**
     * The ways this camera can meter: always [Metering.MATRIX], and the others on a camera that
     * can be told where to meter.
     */
    val supportedMetering: Set<Metering> = emptySet(),
    /**
     * The frame rates [CameraSettings.videoFrameRate] holds a recording to on this camera,
     * slowest first, or empty where it lists none.
     */
    val supportedVideoFrameRates: List<Int> = emptyList(),
    /** The codecs [CameraSettings.videoCodec] can encode recordings with on this device. */
    val supportedVideoCodecs: Set<VideoCodec> = setOf(VideoCodec.AUTO),
    /**
     * The photo modes [CameraSettings.photoMode] can take on this camera, through its own
     * processing or the library's. Always holds [PhotoMode.NONE].
     */
    val supportedPhotoModes: Set<PhotoMode> = emptySet(),
    /** Whether this camera's lens can be told a distance to focus at, with autofocus off. */
    val isManualFocusSupported: Boolean = false,
    /**
     * The closest this camera's lens focuses, in diopters (one over the distance in metres), or 0
     * for a fixed-focus camera.
     */
    val minimumFocusDistance: Float = 0f,
    /**
     * Whether this camera's focus distances are in diopters. Where it is false they are only
     * ordered, from 0, the farthest, to [minimumFocusDistance], the closest.
     */
    val isFocusDistanceCalibrated: Boolean = false,
    /**
     * The physical lenses behind the camera, widest first, for [CameraSettings.lens], or empty
     * where there is no choice. See [CameraView.getLenses].
     */
    val lenses: List<CameraLens> = emptyList(),
    /** Whether [CameraSettings.microphoneDirection] can choose which way the microphone hears. */
    val isMicrophoneDirectionSupported: Boolean = false,
    /**
     * Whether [CameraController.enterAr] can run here. The first answer after the app starts can
     * be false while the phone is still being checked, and a later snapshot has the settled one.
     */
    val isArSupported: Boolean = false,
    /** Whether AR is running the camera. */
    val isInAr: Boolean = false,
    /** How AR is tracking, or null outside AR. */
    val arTracking: CameraView.ArTracking? = null,
    /**
     * Whether AR measures how far away the scene is here, which is what lets a real object hide
     * something drawn behind it. False outside AR.
     */
    val isArDepthSupported: Boolean = false
)

interface CameraController {
    /**
     * What the camera can do and what it is doing, or null while it is closed, read as state so
     * a composable reading it recomposes when it changes. The controller [rememberCameraController]
     * makes publishes it while a [Camera] shows it; one written before this existed has none.
     */
    val state: CameraState?
        get() = null

    /**
     * Takes a picture and files it where the gallery looks, reporting it to [Camera]'s
     * onImageSaved. Only this overload files into MediaStore. Below API 29 that needs
     * WRITE_EXTERNAL_STORAGE, and without it onImageCaptureFailed is called instead.
     * [PictureFormat.RAW] is filed as a DNG, and [PictureFormat.RAW_JPEG] as both its files.
     */
    fun takePicture()
    fun takePicture(file: File)

    /**
     * Takes a picture and suspends until it is written or has failed: a [CaptureResult.Success]
     * with where it went and its metadata, or a [CaptureResult.Failure] with the
     * [com.xlythe.view.camera.CameraError] that says why. Given a [file], the picture is written
     * there; without one it is filed where the gallery looks, as takePicture() does. With image
     * confirmation on, it resumes once the picture is confirmed or rejected. [Camera]'s image
     * callbacks hear of the picture too.
     *
     * Cancelling the call stops the wait, not the picture. A controller written before this
     * existed reports [com.xlythe.view.camera.CameraError.UnsupportedFeature].
     */
    suspend fun capturePicture(file: File? = null): CaptureResult =
        CaptureResult.Failure(CameraError.UnsupportedFeature("This controller cannot capture"))

    /**
     * Takes up to [count] pictures in quick succession and files each where the gallery looks, as
     * takePicture() does, until [count] is reached or [stopBurst] is called. [onImageSaved] hears
     * each picture as it is filed, and [onFinished] then how many there were.
     *
     * Each picture is the one takePicture() would take with the same settings, drawn through
     * [Camera]'s frameRenderer when one is set, except that the flash never fires and no picture
     * clicks: where the shutter sound is on or required, the burst plays a click looped at its rate
     * while it runs, and a tone once it ends. Image confirmation does not apply. While
     * frames are drawn, each picture is drawn and written before the next is taken, so the burst
     * is slower.
     *
     * A burst that can't start finishes at once with 0. Below API 29, filing needs
     * WRITE_EXTERNAL_STORAGE, as it does for takePicture().
     */
    fun startBurst(
        count: Int,
        onImageSaved: (uri: Uri) -> Unit = {},
        onFinished: (count: Int) -> Unit = {}
    )

    /** Takes a burst into [directory] instead, reporting each picture's file to [onImageCaptured]. */
    fun startBurst(
        directory: File,
        count: Int,
        onImageCaptured: (file: File) -> Unit = {},
        onFinished: (count: Int) -> Unit = {}
    )

    /** Ends a burst before its count. Pictures already being taken still arrive. */
    fun stopBurst()

    /**
     * Takes one picture per step of [bracket], each a step apart in exposure or focus, and files
     * each where the gallery looks, reporting it to [onImageSaved] with what it was taken at, then
     * how many there were to [onFinished]. See [CameraView.takeBracket]. A bracket that can't
     * start finishes at once with 0, as does one asked of a controller written before this.
     */
    fun takeBracket(
        bracket: Bracket,
        onImageSaved: (uri: Uri, step: Float) -> Unit = { _, _ -> },
        onFinished: (count: Int) -> Unit = {}
    ) {
        onFinished(0)
    }

    /** Takes a bracket into [directory] instead, reporting each picture's file to [onImageCaptured]. */
    fun takeBracket(
        directory: File,
        bracket: Bracket,
        onImageCaptured: (file: File, step: Float) -> Unit = { _, _ -> },
        onFinished: (count: Int) -> Unit = {}
    ) {
        onFinished(0)
    }

    /**
     * Cancels a picture or recording counting down to [CameraSettings.captureDelayMillis], which
     * then calls [Camera]'s onCountdownCancelled. Does nothing when nothing is counting down.
     */
    fun cancelCapture() {}

    /**
     * Records a video and files it where the gallery looks, reporting it to [Camera]'s
     * onVideoSaved. Only this overload files into MediaStore. Below API 29 that needs
     * WRITE_EXTERNAL_STORAGE, and without it onVideoCaptureFailed is called instead.
     */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun startRecording()

    /** Records audio alongside the video, so the microphone is needed here and not at Camera. */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun startRecording(file: File)
    fun stopRecording()

    /**
     * Records a video and suspends until the recording ends, at [stopRecording] or a duration or
     * size limit, and is written or has failed, as [capturePicture] reports a picture. Given a
     * [file], the video is written there; without one it is filed where the gallery looks.
     *
     * Cancelling the call stops the wait, not the recording. A controller written before this
     * existed reports [com.xlythe.view.camera.CameraError.UnsupportedFeature].
     */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    suspend fun recordVideo(file: File? = null): CaptureResult =
        CaptureResult.Failure(CameraError.UnsupportedFeature("This controller cannot record"))

    /**
     * Pauses the recording in progress, keeping its file open: [resumeRecording] carries on
     * into it, and the video plays straight through the pause. Does nothing when no recording
     * runs, when it is already paused, and where [CameraState.isRecordingPauseSupported] is
     * false. [stopRecording] finishes a paused recording as it does any other.
     */
    fun pauseRecording() {}

    /** Carries a paused recording on into the same file. Does nothing unless one is paused. */
    fun resumeRecording() {}

    /**
     * A stream carries audio as well as video, so it needs the microphone too - the implementation
     * has always required it, and saying so here is what warns a caller coding against this
     * interface rather than against the class behind it.
     */
    @RequiresPermission(allOf = [Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO])
    fun stream(): VideoStream?

    /**
     * Starts a stream shaped by [params]: its size and bit rate, whether it carries audio, the
     * format the receiving device said it plays, and the speech processing to apply. Null when
     * there is no camera on screen to stream from, or when [params] carry video while AR runs.
     */
    @RequiresPermission(allOf = [Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO])
    fun stream(params: VideoStream.Params): VideoStream? = null
    fun toggleCamera()

    /**
     * Whether the device has a camera facing that way now. [LensFacing.EXTERNAL] is true while a
     * camera is plugged in that the device offers to apps. Read in a composition, it recomposes
     * when a camera is plugged in or out, so a lens picker offers what is there.
     */
    fun hasCamera(lensFacing: LensFacing): Boolean = false

    /**
     * Whether a second [Camera] on the [other] lens can open beside this one, with both showing
     * their previews and each able to record or stream at the same time. Ask before showing the
     * second one: where this is false, it may not open, or may take this one's camera.
     *
     * False where both could preview but only one could record at a time, and for this camera's
     * own lens or one the device lacks. While both are open, each streams at most a 720p preview
     * and 1440p pictures and recordings. Open the second before this one starts recording.
     */
    fun canStreamWith(other: LensFacing): Boolean = false

    /**
     * Whether [toggleCamera] during a recording switches lens and carries the recording on into
     * the same file. Where it is false, the switch waits for the recording to end. See
     * [CameraView.isLensSwitchWhileRecordingSupported].
     */
    fun isLensSwitchWhileRecordingSupported(): Boolean = false

    /**
     * Whether [setRecordingInset] can draw [other]'s camera into this camera's recordings now,
     * with both cameras open side by side. See [CameraView.isRecordingInsetSupported].
     */
    fun isRecordingInsetSupported(other: CameraController): Boolean = false

    /**
     * Draws [other]'s preview into [bounds] of this camera's frames, so a recording here holds
     * both cameras picture in picture. The bounds are fractions of the upright frame from its top
     * left; null for both takes the inset off. Throws where [isRecordingInsetSupported] says no.
     * See [CameraView.setRecordingInset].
     */
    fun setRecordingInset(other: CameraController?, bounds: RectF?) {
        if (other != null) {
            throw IllegalStateException("This controller can't record another camera")
        }
    }

    /**
     * The size a recording at [quality] would be made at on this camera now, as
     * [CameraView.getVideoSize] gives it: the longer side first, before the file is turned
     * upright. Null while the camera is not open, or where it would refuse to record.
     */
    fun getVideoSize(quality: Quality): Size? = null
    fun confirmPicture()
    fun confirmVideo()

    /** Discards a picture awaiting confirmation, deleting its file. */
    fun rejectPicture()

    /** Discards a video awaiting confirmation, deleting its file. */
    fun rejectVideo()
    @Deprecated("Set CameraSettings.detections to Suggestion.BARCODE and take Camera's " +
        "onSuggestions, which offer each code in view once, with its corners.")
    fun enterBarcodeScanner(listener: (List<Barcode>) -> Unit, @Barcode.Format vararg formats: Int)

    /**
     * Starts reporting the codes the camera can see, as the overload without the barcode
     * highlight's callbacks does, and hears what the highlight does with them.
     *
     * Both callbacks run on the main thread, and only while the camera's
     * barcodeHighlightEnabled is on.
     *
     * @param onBarcodeChosen called as a code is chosen and lifts out of the scene: the only one
     *     in view once it holds still, or the one tapped
     * @param onBarcodeDismissed called as that code is put back, by [dismissBarcode], a tap beside
     *     it, or turning the highlight off
     */
    fun enterBarcodeScanner(
        listener: (List<Barcode>) -> Unit,
        onBarcodeChosen: (Barcode) -> Unit,
        onBarcodeDismissed: (Barcode) -> Unit,
        @Barcode.Format vararg formats: Int,
    ) = enterBarcodeScanner(listener, *formats)

    /**
     * Starts reporting the codes the camera can see, hears what the barcode highlight does with
     * them, as the overload with onBarcodeChosen and onBarcodeDismissed does, and offers actions
     * beside the code it lifts.
     *
     * Every callback runs on the main thread, and all but [listener] only while the camera's
     * barcodeHighlightEnabled is on.
     *
     * @param onCreateBarcodeActions called as a code is chosen, after onBarcodeChosen, to add an
     *     item to the menu for each action to offer for it. Each grows out of the lifted code as a
     *     round button drawn with the item's icon, beside it where there is room. Nothing is drawn
     *     as text: the item's content description, or else its title, is what accessibility
     *     services read out. Items with no icon, and any that don't fit in a row, are left out.
     * @param onBarcodeActionClicked called as one of those actions is pressed, returning whether
     *     it was handled. If not, the item's intent, if it has one, is started. The code stays up
     *     until [dismissBarcode], or a tap beside it.
     */
    fun enterBarcodeScanner(
        listener: (List<Barcode>) -> Unit,
        onBarcodeChosen: (Barcode) -> Unit,
        onBarcodeDismissed: (Barcode) -> Unit,
        onCreateBarcodeActions: (Barcode, Menu) -> Unit,
        onBarcodeActionClicked: (Barcode, MenuItem) -> Boolean,
        @Barcode.Format vararg formats: Int,
    ) = enterBarcodeScanner(listener, onBarcodeChosen, onBarcodeDismissed, *formats)

    /**
     * Puts the code the barcode highlight lifted back where it sits in the scene. Does nothing
     * if none is lifted.
     */
    fun dismissBarcode() {}
    fun exitBarcodeScanner()

    /**
     * Reports the text the camera can see, on the main thread, until [exitTextRecognizer]. Its
     * corners are in [Camera]'s coordinates, so a [TextSelection] the same size as the camera
     * lets the user select and copy it.
     *
     * @param script which model reads it, one of [TextRecognizer]'s scripts. Each is an optional
     *   dependency the app includes.
     * @return whether recognition started. False while the barcode scanner is running or the
     *   background is being replaced, when the app does not include the script's model, or when
     *   the model is not available on this device.
     */
    @RequiresPermission(Manifest.permission.CAMERA)
    fun enterTextRecognizer(
        @TextRecognizer.Script script: Int = TextRecognizer.SCRIPT_LATIN,
        listener: (RecognizedText) -> Unit
    ): Boolean = false

    /** Stops recognising text. */
    fun exitTextRecognizer() {}

    /**
     * Focuses and exposes for an area of the preview, in coordinates from -1000 to 1000.
     *
     * The camera already focuses where the preview is tapped; this is for a caller driving focus
     * from something else, such as a face it is tracking.
     */
    fun focus(focusArea: Rect, meteringArea: Rect)

    /**
     * Hands every camera frame to [analyzer], on a background thread, until [stopFrameAnalysis].
     *
     * The frame's image belongs to the camera and is recycled as soon as the call returns, so
     * anything that outlives it has to be copied out.
     *
     * @return whether analysis started. False on a camera that cannot produce frames to read,
     *     and while [enterBackgroundReplacement] is in force.
     * @throws IllegalStateException if the camera is not open, or analysis is already running
     */
    @RequiresPermission(Manifest.permission.CAMERA)
    fun startFrameAnalysis(
        analyzer: (frame: FrameStream.Frame) -> Unit,
        params: FrameStream.Params = FrameStream.Params()
    ): Boolean

    /**
     * Stops the analyzer [startFrameAnalysis] started. Returns at once: a frame the analyzer is
     * reading finishes on its own thread, and no other is handed to it.
     */
    fun stopFrameAnalysis()

    /**
     * Hands the camera's motion to [listener] as the gyroscope and accelerometer read it, on the
     * clock the camera stamps its frames with and in the axes of [startFrameAnalysis]'s frames,
     * until [stopMotionStream]. Each frame's [FrameStream.Frame.getLensCalibration] says where its
     * rays land. The listener is called on the sensors' own thread.
     *
     * @return whether the stream started. False where the device has neither a gyroscope nor an
     *     accelerometer.
     * @throws IllegalStateException if the camera is not open, or a stream is already running
     */
    fun startMotionStream(listener: (sample: MotionStream.Sample) -> Unit): Boolean = false

    fun stopMotionStream() {}

    /**
     * Reports the faces the camera is tracking, or stops when given null.
     *
     * This is the camera's own detector, the one a manufacturer's app draws boxes from: it costs
     * nothing, it arrives with the preview, and it finds faces rather than describing them.
     *
     * @return whether the camera took it on. False means the listener will never be called, which
     *     is what [CameraState.isFaceDetectionSupported] says in advance.
     */
    fun setFaceDetectionListener(
        listener: ((faces: List<Face>, faceToView: Matrix) -> Unit)?
    ): Boolean

    /**
     * Makes a tap on the preview follow what it lands on, keeping focus and exposure on it, or
     * focus once again when [onTracked] is null.
     *
     * [onTracked] hears where the subject is, in the preview's coordinates, each time it is found
     * in a new frame, and [onLost] once it is gone. Nothing is drawn over the preview, so an app
     * that wants a box draws its own. [CameraState.isSubjectTrackingSupported] says in advance
     * whether a tap can follow anything on this camera.
     *
     * A controller written before this existed calls neither, as a camera that cannot track does.
     */
    fun setSubjectTrackingListener(
        onTracked: ((bounds: RectF) -> Unit)?,
        onLost: () -> Unit = {}
    ) {}

    /**
     * Sweeps a panorama or a photosphere, with the guide drawn over the preview, and files it
     * where the gallery looks. Below API 29 that needs WRITE_EXTERNAL_STORAGE, and without it
     * [onFailed] is called instead.
     *
     * The sweep finishes on its own once everything is covered, or with what it has when
     * [stopPanorama] is called, and [onSaved] or [onFailed] says what came of it. [onProgress]
     * runs from 0 to 1 along the way. All three are called on the main thread.
     *
     * @return whether the sweep started. False on a device that cannot report its rotation, or a
     *     camera that does not publish its angle of view, and while [enterBackgroundReplacement]
     *     is in force.
     * @throws IllegalStateException if the camera is not open, a sweep is already running, or
     *     the camera's frames are already going to a barcode scanner, an analyzer or a recording
     */
    @RequiresPermission(Manifest.permission.CAMERA)
    fun startPanorama(
        mode: PanoramaMode = PanoramaMode.PANORAMA,
        onProgress: (progress: Float) -> Unit = {},
        onSaved: (uri: Uri) -> Unit = {},
        onFailed: () -> Unit = {}
    ): Boolean

    /** [startPanorama], written to [file] and reported to [onCaptured] rather than filed. */
    @RequiresPermission(Manifest.permission.CAMERA)
    fun startPanorama(
        file: File,
        mode: PanoramaMode = PanoramaMode.PANORAMA,
        onProgress: (progress: Float) -> Unit = {},
        onCaptured: (file: File) -> Unit = {},
        onFailed: () -> Unit = {}
    ): Boolean

    /** Ends a sweep and saves what it covered. */
    fun stopPanorama()

    /** Ends a sweep and saves nothing. */
    fun cancelPanorama()

    /**
     * Segments the subject out of each frame and draws it over [replacer]'s background, in place
     * of [Camera]'s frameRenderer, until [exitBackgroundReplacement].
     *
     * @return whether it started. Returns false, changing nothing, while [startFrameAnalysis] or
     *     the barcode scanner is running, since it reads the same frames. False also on a camera
     *     that cannot draw frames, which [CameraState.isFrameEffectSupported] says in advance, and
     *     where the segmentation model is unavailable.
     * @throws IllegalStateException if the camera is not open
     */
    @RequiresPermission(Manifest.permission.CAMERA)
    fun enterBackgroundReplacement(replacer: BackgroundReplacer): Boolean

    /** Stops replacing the background, and draws through [Camera]'s frameRenderer again. */
    fun exitBackgroundReplacement()

    /**
     * The LUT that grades a [DynamicRange.LOG] recording, the one its preview was shown
     * through: a `.cube` file in the app's cache, 33 samples a side, from the log curve to sRGB.
     * Null while no camera shows this controller, or if the file can't be written.
     */
    suspend fun getLogLut(): Uri? = null

    /**
     * Paints [mask]'s texture onto every face the camera sees, in place of [Camera]'s
     * frameRenderer, or with null stops painting it and draws through the frameRenderer again.
     * Faces are found by MediaPipe's face landmarker, which the app adds along with its model;
     * see [FaceMask]. The model loads off the main thread, so faces are masked a moment after the
     * call, and a model MediaPipe refuses takes the mask off again.
     *
     * @return whether the mask is now as asked: true once null clears it. Returns false,
     *     changing nothing, while [startFrameAnalysis], the barcode scanner or a background
     *     replacement is running, since they read the same frames. False also on a camera that
     *     cannot draw frames, which [CameraState.isFrameEffectSupported] says in advance, below
     *     API 24, and where MediaPipe or the mask's model is missing.
     * @throws IllegalStateException if a mask is given while the camera is not open
     */
    @RequiresPermission(Manifest.permission.CAMERA)
    fun applyFaceMask(mask: FaceMask?): Boolean = false

    /**
     * Hands the camera a key, as a phone's camera app hears them: the camera key, Space, Enter
     * and a headset's button take a picture, held they do what [setKeyHoldAction] says, and the
     * volume keys do the same once [setVolumeKeysEnabled] turns them on. Pass on what
     * `Modifier.onKeyEvent` hears, the key going down and coming up.
     *
     * @return whether the camera took the key
     */
    fun dispatchKeyEvent(event: KeyEvent): Boolean = false

    /**
     * Lets the volume keys work the shutter, as in Pixel and Samsung cameras and for a Bluetooth
     * selfie remote. Off until asked for, because it takes the keys from the system's volume.
     */
    fun setVolumeKeysEnabled(enabled: Boolean) {}

    /** What holding a shutter key or the stylus's button does: [KeyHoldAction.RECORD] at first. */
    fun setKeyHoldAction(action: KeyHoldAction) {}

    /**
     * Runs the camera with AR following the phone through the room, until [exitAr], and reopens
     * it on the back camera. Each frame [Camera]'s frameRenderer draws then carries the view
     * matrix that brings the room into the camera's space and, where
     * [CameraState.isArDepthSupported], how far away the scene is. What AR leaves unavailable is
     * listed on [CameraView.enterAr]; [CameraState] reports each of those unsupported while AR
     * runs.
     *
     * @param onTrackingChanged told on the main thread whenever tracking changes, as
     *     [CameraState.arTracking] then reports it
     * Defaults to false, so a controller written before AR existed still compiles.
     *
     * @return whether AR is starting. False, changing nothing, where [CameraState.isArSupported]
     *     is false, while recording, analyzing frames, scanning barcodes or replacing the
     *     background.
     */
    @RequiresPermission(Manifest.permission.CAMERA)
    fun enterAr(onTrackingChanged: (CameraView.ArTracking) -> Unit = {}): Boolean = false

    /** Ends AR and reopens the camera [Camera] was given. */
    fun exitAr() {}

    /**
     * Places an anchor on the first surface AR finds under a point of the preview, in its pixels
     * from the top left. Waits up to half a second for the next frame.
     *
     * @return the anchor, or null outside AR, while it is not tracking, and where nothing is
     *     under the point
     */
    fun addArAnchor(x: Float, y: Float): ArAnchor? = null
}

/**
 * The view showing a controller's camera: [Camera]'s own controller, or the one a hoisted
 * controller is bound to. Null for one no camera shows, or one the app wrote itself.
 */
internal fun CameraController.shownView(): CameraView? = when (this) {
    is CameraControllerImpl -> getView()
    is HoistedCameraController -> bound.value?.shownView()
    else -> null
}

private class CameraControllerImpl(
    private val viewProvider: () -> CameraView?,
    /** [Camera]'s frameRenderer, put back on the view once a background replacement ends. */
    private val frameEffects: FrameEffectSync,
    /**
     * Called after anything that changes what [CameraState] reports. The queries are pulled from
     * the camera rather than announced by it, so nothing else would notice that a recording has
     * started, or that a lens switch has left another camera's capabilities published.
     */
    private val onCameraStateChanged: () -> Unit,
    /** Counts cameras being plugged in or out, read by [hasCamera] to be recomposed by it. */
    private val camerasChanged: MutableIntState = mutableIntStateOf(0)
) : CameraController {
    /** The view showing this camera, or null while none does. */
    fun getView(): CameraView? {
        return viewProvider()
    }

    override fun takePicture() {
        getView()?.takePicture()
            ?: Log.e(TAG, "View not available for takePicture")
    }

    override fun takePicture(file: File) {
        getView()?.takePicture(file)
            ?: Log.e(TAG, "View not available for takePicture")
    }

    override fun startBurst(
        count: Int,
        onImageSaved: (uri: Uri) -> Unit,
        onFinished: (count: Int) -> Unit
    ) {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for startBurst")
            onFinished(0)
            return
        }
        view.startBurst(count, object : CameraView.OnBurstListener {
            override fun onBurstImageSaved(uri: Uri) {
                onImageSaved(uri)
            }

            override fun onBurstFinished(count: Int) {
                onFinished(count)
            }
        })
    }

    override fun startBurst(
        directory: File,
        count: Int,
        onImageCaptured: (file: File) -> Unit,
        onFinished: (count: Int) -> Unit
    ) {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for startBurst")
            onFinished(0)
            return
        }
        view.startBurst(directory, count, object : CameraView.OnBurstListener {
            override fun onBurstImageCaptured(file: File) {
                onImageCaptured(file)
            }

            override fun onBurstFinished(count: Int) {
                onFinished(count)
            }
        })
    }

    override fun stopBurst() {
        getView()?.stopBurst()
            ?: Log.e(TAG, "View not available for stopBurst")
    }

    override fun takeBracket(
        bracket: Bracket,
        onImageSaved: (uri: Uri, step: Float) -> Unit,
        onFinished: (count: Int) -> Unit
    ) {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for takeBracket")
            onFinished(0)
            return
        }
        view.takeBracket(bracket, object : Bracket.Callback {
            override fun onBracketImageSaved(uri: Uri, step: Float) {
                onImageSaved(uri, step)
            }

            override fun onBracketFinished(count: Int) {
                onFinished(count)
            }
        })
    }

    override fun takeBracket(
        directory: File,
        bracket: Bracket,
        onImageCaptured: (file: File, step: Float) -> Unit,
        onFinished: (count: Int) -> Unit
    ) {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for takeBracket")
            onFinished(0)
            return
        }
        view.takeBracket(directory, bracket, object : Bracket.Callback {
            override fun onBracketImageCaptured(file: File, step: Float) {
                onImageCaptured(file, step)
            }

            override fun onBracketFinished(count: Int) {
                onFinished(count)
            }
        })
    }

    override suspend fun capturePicture(file: File?): CaptureResult {
        val view = getView() ?: return CaptureResult.Failure(
            CameraError.Cancelled("The camera has left the composition"))
        return view.capturePicture(file)
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    override suspend fun recordVideo(file: File?): CaptureResult {
        val view = getView() ?: return CaptureResult.Failure(
            CameraError.Cancelled("The camera has left the composition"))
        return suspendCancellableCoroutine { continuation ->
            val listener =
                CameraView.OnCaptureResultListener { result -> continuation.resume(result) }
            if (file == null) view.startRecording(listener) else view.startRecording(file, listener)
            // As startRecording does: the recording is something CameraState reports. Its end
            // republishes through the video listener.
            onCameraStateChanged()
        }
    }

    override fun cancelCapture() {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for cancelCapture")
            return
        }
        view.cancelCapture()
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    override fun startRecording() {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for startRecording")
            return
        }
        view.startRecording()
        onCameraStateChanged()
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    override fun startRecording(file: File) {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for startRecording")
            return
        }
        view.startRecording(file)
        onCameraStateChanged()
    }

    override fun stopRecording() {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for stopRecording")
            return
        }
        view.stopRecording()
        onCameraStateChanged()
    }

    override fun pauseRecording() {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for pauseRecording")
            return
        }
        view.pauseRecording()
        onCameraStateChanged()
    }

    override fun resumeRecording() {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for resumeRecording")
            return
        }
        view.resumeRecording()
        onCameraStateChanged()
    }

    @RequiresPermission(allOf = [Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO])
    override fun stream(): VideoStream? {
        val view = getView() ?: return null
        if (view.isInAr) {
            Log.w(TAG, "Video cannot be streamed while AR is running")
            return null
        }
        return view.stream()
    }

    @RequiresPermission(allOf = [Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO])
    override fun stream(params: VideoStream.Params): VideoStream? {
        val view = getView() ?: return null
        if (params.isVideoEnabled && view.isInAr) {
            Log.w(TAG, "Video cannot be streamed while AR is running")
            return null
        }
        return view.stream(params)
    }

    override fun toggleCamera() {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for toggleCamera")
            return
        }
        view.toggleCamera()
        onCameraStateChanged()
    }

    override fun hasCamera(lensFacing: LensFacing): Boolean {
        // Read so that a composition asking is recomposed when the cameras change.
        camerasChanged.intValue
        return getView()?.hasCamera(lensFacing.toCameraView()) ?: false
    }

    override fun canStreamWith(other: LensFacing): Boolean {
        return getView()?.canStreamWith(other.toCameraView()) ?: false
    }

    override fun isLensSwitchWhileRecordingSupported(): Boolean {
        return getView()?.isLensSwitchWhileRecordingSupported ?: false
    }

    override fun isRecordingInsetSupported(other: CameraController): Boolean {
        val view = getView() ?: return false
        val otherView = other.shownView() ?: return false
        return view.isRecordingInsetSupported(otherView)
    }

    override fun setRecordingInset(other: CameraController?, bounds: RectF?) {
        val view = getView()
        if (view == null) {
            // Nothing is drawn without a camera, so there is nothing to take off.
            if (other != null) throw IllegalStateException("No camera shows this controller")
            return
        }
        val otherView = other?.let {
            it.shownView() ?: throw IllegalStateException("No camera shows the other controller")
        }
        view.setRecordingInset(otherView, bounds)
    }

    override fun getVideoSize(quality: Quality): Size? {
        return getView()?.getVideoSize(quality.toCameraView())
    }

    override fun confirmPicture() {
        getView()?.confirmPicture()
            ?: Log.e(TAG, "View not available for confirmPicture")
    }

    override fun confirmVideo() {
        getView()?.confirmVideo()
            ?: Log.e(TAG, "View not available for confirmVideo")
    }

    override fun rejectPicture() {
        getView()?.rejectPicture()
            ?: Log.e(TAG, "View not available for rejectPicture")
    }

    override fun rejectVideo() {
        getView()?.rejectVideo()
            ?: Log.e(TAG, "View not available for rejectVideo")
    }

    @Deprecated("Set CameraSettings.detections to Suggestion.BARCODE and take Camera's " +
        "onSuggestions.")
    @Suppress("DEPRECATION")
    @RequiresPermission(Manifest.permission.CAMERA)
    override fun enterBarcodeScanner(listener: (List<Barcode>) -> Unit, @Barcode.Format vararg formats: Int) {
        startBarcodeScanner(CameraView.BarcodeDetectorListener { barcodes -> listener(barcodes) },
            formats)
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    override fun enterBarcodeScanner(
        listener: (List<Barcode>) -> Unit,
        onBarcodeChosen: (Barcode) -> Unit,
        onBarcodeDismissed: (Barcode) -> Unit,
        @Barcode.Format vararg formats: Int,
    ) {
        startBarcodeScanner(object : CameraView.BarcodeDetectorListener {
            override fun onBarcodeFound(barcodes: List<Barcode>) = listener(barcodes)
            override fun onBarcodeChosen(barcode: Barcode) = onBarcodeChosen(barcode)
            override fun onBarcodeDismissed(barcode: Barcode) = onBarcodeDismissed(barcode)
        }, formats)
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    override fun enterBarcodeScanner(
        listener: (List<Barcode>) -> Unit,
        onBarcodeChosen: (Barcode) -> Unit,
        onBarcodeDismissed: (Barcode) -> Unit,
        onCreateBarcodeActions: (Barcode, Menu) -> Unit,
        onBarcodeActionClicked: (Barcode, MenuItem) -> Boolean,
        @Barcode.Format vararg formats: Int,
    ) {
        startBarcodeScanner(object : CameraView.BarcodeDetectorListener {
            override fun onBarcodeFound(barcodes: List<Barcode>) = listener(barcodes)
            override fun onBarcodeChosen(barcode: Barcode) = onBarcodeChosen(barcode)
            override fun onBarcodeDismissed(barcode: Barcode) = onBarcodeDismissed(barcode)
            override fun onCreateBarcodeActions(barcode: Barcode, menu: Menu) =
                onCreateBarcodeActions(barcode, menu)
            override fun onBarcodeActionClicked(barcode: Barcode, item: MenuItem) =
                onBarcodeActionClicked(barcode, item)
        }, formats)
    }

    override fun dismissBarcode() {
        getView()?.dismissBarcode()
            ?: Log.e(TAG, "View not available for dismissBarcode")
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    private fun startBarcodeScanner(listener: CameraView.BarcodeDetectorListener,
            @Barcode.Format formats: IntArray) {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for enterBarcodeScanner")
            return
        }
        // The view takes its first format apart from the rest. The formats are passed on as the
        // caller gave them, so they keep their @Barcode.Format, with QR codes for none.
        val entered = if (formats.isEmpty()) {
            view.enterBarcodeScanner(listener, Barcode.Format.QR_CODE)
        } else {
            view.enterBarcodeScanner(listener, formats[0], *formats.copyOfRange(1, formats.size))
        }
        if (!entered) {
            Log.w(TAG, "Barcode scanning is unavailable on this device")
        }
    }

    override fun exitBarcodeScanner() {
        getView()?.exitBarcodeScanner()
            ?: Log.e(TAG, "View not available for exitBarcodeScanner")
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    override fun enterTextRecognizer(
        @TextRecognizer.Script script: Int,
        listener: (RecognizedText) -> Unit
    ): Boolean {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for enterTextRecognizer")
            return false
        }
        return view.enterTextRecognizer({ text -> listener(text) }, script)
    }

    override fun exitTextRecognizer() {
        getView()?.exitTextRecognizer()
            ?: Log.e(TAG, "View not available for exitTextRecognizer")
    }

    override fun focus(focusArea: Rect, meteringArea: Rect) {
        getView()?.focus(focusArea, meteringArea)
            ?: Log.e(TAG, "View not available for focus")
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    override fun startFrameAnalysis(
        analyzer: (frame: FrameStream.Frame) -> Unit,
        params: FrameStream.Params
    ): Boolean {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for startFrameAnalysis")
            return false
        }
        val started = view.startFrameAnalysis(FrameStream.Analyzer { frame -> analyzer(frame) }, params)
        onCameraStateChanged()
        return started
    }

    override fun stopFrameAnalysis() {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for stopFrameAnalysis")
            return
        }
        view.stopFrameAnalysis()
        onCameraStateChanged()
    }

    override fun startMotionStream(listener: (sample: MotionStream.Sample) -> Unit): Boolean {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for startMotionStream")
            return false
        }
        return view.startMotionStream(MotionStream.Listener { sample -> listener(sample) })
    }

    override fun stopMotionStream() {
        getView()?.stopMotionStream()
            ?: Log.e(TAG, "View not available for stopMotionStream")
    }

    override fun setFaceDetectionListener(
        listener: ((faces: List<Face>, faceToView: Matrix) -> Unit)?
    ): Boolean {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for setFaceDetectionListener")
            return false
        }
        if (listener == null) {
            return view.setFaceDetectionListener(null)
        }
        return view.setFaceDetectionListener { faces, faceToView -> listener(faces, faceToView) }
    }

    override fun setSubjectTrackingListener(
        onTracked: ((bounds: RectF) -> Unit)?,
        onLost: () -> Unit
    ) {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for setSubjectTrackingListener")
            return
        }
        if (onTracked == null) {
            view.setSubjectTrackingListener(null)
            return
        }
        view.setSubjectTrackingListener(object : CameraView.SubjectTrackingListener {
            override fun onSubjectTracked(bounds: RectF) = onTracked(bounds)

            override fun onSubjectLost() = onLost()
        })
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    override fun startPanorama(
        mode: PanoramaMode,
        onProgress: (progress: Float) -> Unit,
        onSaved: (uri: Uri) -> Unit,
        onFailed: () -> Unit
    ): Boolean {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for startPanorama")
            return false
        }
        val started = view.startPanorama(mode.toCameraView(),
            panoramaListener(onProgress, {}, onSaved, onFailed))
        onCameraStateChanged()
        return started
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    override fun startPanorama(
        file: File,
        mode: PanoramaMode,
        onProgress: (progress: Float) -> Unit,
        onCaptured: (file: File) -> Unit,
        onFailed: () -> Unit
    ): Boolean {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for startPanorama")
            return false
        }
        val started = view.startPanorama(file, mode.toCameraView(),
            panoramaListener(onProgress, onCaptured, {}, onFailed))
        onCameraStateChanged()
        return started
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    override fun enterBackgroundReplacement(replacer: BackgroundReplacer): Boolean {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for enterBackgroundReplacement")
            return false
        }
        val started = view.enterBackgroundReplacement(replacer)
        if (!started) {
            // A refusal clears the view's renderer, which was the caller's.
            frameEffects.restore(view)
        }
        onCameraStateChanged()
        return started
    }

    /** Passes a sweep's news on, republishing the state when it ends. */
    private fun panoramaListener(
        onProgress: (progress: Float) -> Unit,
        onCaptured: (file: File) -> Unit,
        onSaved: (uri: Uri) -> Unit,
        onFailed: () -> Unit
    ) = object : CameraView.PanoramaListener {
        override fun onPanoramaProgress(progress: Float) {
            onProgress(progress)
        }

        override fun onPanoramaCaptured(file: File) {
            onCameraStateChanged()
            onCaptured(file)
        }

        override fun onPanoramaSaved(uri: Uri) {
            onCameraStateChanged()
            onSaved(uri)
        }

        override fun onPanoramaFailed() {
            onCameraStateChanged()
            onFailed()
        }
    }

    override fun stopPanorama() {
        getView()?.stopPanorama()
            ?: Log.e(TAG, "View not available for stopPanorama")
    }

    override fun cancelPanorama() {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for cancelPanorama")
            return
        }
        view.cancelPanorama()
        onCameraStateChanged()
    }

    override suspend fun getLogLut(): Uri? {
        val view = getView() ?: return null
        return withContext(Dispatchers.IO) {
            try {
                ColorLut.logLut(view.context)
            } catch (e: IOException) {
                Log.e(TAG, "Unable to write the log LUT", e)
                null
            }
        }
    }

    override fun exitBackgroundReplacement() {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for exitBackgroundReplacement")
            return
        }
        view.exitBackgroundReplacement()
        frameEffects.restore(view)
        onCameraStateChanged()
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    override fun applyFaceMask(mask: FaceMask?): Boolean {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for applyFaceMask")
            return false
        }
        val applied = view.applyFaceMask(mask)
        if (mask == null || !applied) {
            // A cleared mask hands the frames back to the caller's renderer, and a refusal can
            // clear the view's renderer, which was the caller's.
            frameEffects.restore(view)
        }
        onCameraStateChanged()
        return applied
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val view = getView() ?: return false
        // Straight to the view's own handling: a view group only dispatches a key to itself
        // while it holds the focus, and in a composition the focus is the composable's.
        val handled = when (event.action) {
            KeyEvent.ACTION_DOWN -> view.onKeyDown(event.keyCode, event)
            KeyEvent.ACTION_UP -> view.onKeyUp(event.keyCode, event)
            else -> false
        }
        // A held key may have started or ended a recording, which CameraState reports.
        onCameraStateChanged()
        return handled
    }

    override fun setVolumeKeysEnabled(enabled: Boolean) {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for setVolumeKeysEnabled")
            return
        }
        view.isVolumeKeysEnabled = enabled
    }

    override fun setKeyHoldAction(action: KeyHoldAction) {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for setKeyHoldAction")
            return
        }
        view.keyHoldAction = action.toCameraView()
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    override fun enterAr(onTrackingChanged: (CameraView.ArTracking) -> Unit): Boolean {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for enterAr")
            return false
        }
        val started = view.enterAr { tracking ->
            onTrackingChanged(tracking)
            onCameraStateChanged()
        }
        onCameraStateChanged()
        return started
    }

    override fun exitAr() {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for exitAr")
            return
        }
        view.exitAr()
        onCameraStateChanged()
    }

    override fun addArAnchor(x: Float, y: Float): ArAnchor? {
        val view = getView()
        if (view == null) {
            Log.e(TAG, "View not available for addArAnchor")
            return null
        }
        return view.addArAnchor(x, y)
    }
}

/**
 * The members of an enum this camera accepts. CameraView answers for one value at a time, so the
 * set a caller needs in order to offer a choice is built by asking for each of them.
 */
private fun <T : Enum<T>> supported(values: List<T>, isSupported: (T) -> Boolean): Set<T> {
    return values.filterTo(mutableSetOf(), isSupported)
}

/** Reads everything [CameraState] reports off an open camera. */
@Suppress("DEPRECATION")
private fun CameraView.readCameraState(): CameraState {
    return CameraState(
        hasFlash = hasFlash(),
        hasFrontFacingCamera = hasFrontFacingCamera(),
        isUsingFrontFacingCamera = isUsingFrontFacingCamera,
        isZoomSupported = isZoomSupported,
        maxZoomLevel = maxZoomLevel,
        minZoomRatio = minZoomRatio,
        maxZoomRatio = maxZoomRatio,
        zoomPresets = zoomPresets,
        isExposureCompensationSupported = isExposureCompensationSupported,
        minExposureCompensation = minExposureCompensation,
        maxExposureCompensation = maxExposureCompensation,
        exposureCompensationStep = exposureCompensationStep,
        supportedColorSpaces = supported(ColorSpace.entries) {
            isColorSpaceSupported(it.toCameraView())
        },
        supportedPictureFormats = supported(PictureFormat.entries) {
            isPictureFormatSupported(it.toCameraView())
        },
        supportedDynamicRanges = supported(DynamicRange.entries) {
            isDynamicRangeSupported(it.toCameraView())
        },
        supportedExtensions = supported(Extension.entries) {
            isExtensionSupported(it.toCameraView())
        },
        isStabilizationSupported = isStabilizationSupported,
        isLowLightBoostSupported = isLowLightBoostSupported,
        isMotionPhotoSupported = isMotionPhotoSupported,
        isSnapshotWhileRecordingSupported = isSnapshotWhileRecordingSupported,
        isFaceDetectionSupported = isFaceDetectionSupported,
        horizontalFieldOfView = horizontalFieldOfView,
        verticalFieldOfView = verticalFieldOfView,
        isRecording = isRecording,
        isAnalyzingFrames = isAnalyzingFrames,
        isFrameEffectSupported = isFrameEffectSupported,
        isReplacingBackground = isReplacingBackground,
        isCapturingPanorama = isCapturingPanorama,
        supportedSlowMotionFrameRates = supportedSlowMotionFrameRates,
        isSubjectTrackingSupported = isSubjectTrackingSupported,
        supportedWhiteBalances = supported(WhiteBalance.entries) {
            supportedWhiteBalances.contains(it.toCameraView())
        },
        isColorTemperatureSupported = isColorTemperatureSupported,
        minColorTemperature = minColorTemperature,
        maxColorTemperature = maxColorTemperature,
        isManualExposureSupported = isManualExposureSupported,
        minIso = minIso,
        maxIso = maxIso,
        minExposureTime = getMinExposureTime(TimeUnit.NANOSECONDS).nanoseconds,
        maxExposureTime = getMaxExposureTime(TimeUnit.NANOSECONDS).nanoseconds,
        isRecordingPaused = isRecordingPaused,
        isRecordingPauseSupported = isRecordingPauseSupported,
        audioInputs = if (Build.VERSION.SDK_INT >= 23) audioInputs else emptyList(),
        isWindNoiseReductionSupported = isWindNoiseReductionSupported,
        supportedNoiseReductions = supportedNoiseReductions.mapTo(mutableSetOf()) { it.toCompose() },
        supportedSharpenings = supportedSharpenings.mapTo(mutableSetOf()) { it.toCompose() },
        supportedStabilizationModes =
            supportedStabilizationModes.mapTo(mutableSetOf()) { it.toCompose() },
        isExposureLockSupported = isExposureLockSupported,
        isWhiteBalanceLockSupported = isWhiteBalanceLockSupported,
        supportedMetering = supported(Metering.entries) {
            getSupportedMetering().contains(it.toCameraView())
        },
        supportedVideoFrameRates = supportedVideoFrameRates,
        supportedVideoCodecs = supported(VideoCodec.entries) {
            supportedVideoCodecs.contains(it.toCameraView())
        },
        supportedPhotoModes = supported(PhotoMode.entries) {
            isPhotoModeSupported(it.toCameraView())
        },
        isManualFocusSupported = isManualFocusSupported,
        minimumFocusDistance = minimumFocusDistance,
        isFocusDistanceCalibrated = isFocusDistanceCalibrated,
        lenses = lenses,
        isMicrophoneDirectionSupported = isMicrophoneDirectionSupported,
        isArSupported = isArSupported,
        isInAr = isInAr,
        arTracking = arTracking,
        isArDepthSupported = isArDepthSupported
    )
}

private fun WhiteBalance.toCameraView() = when (this) {
    WhiteBalance.AUTO -> CameraView.WhiteBalance.AUTO
    WhiteBalance.DAYLIGHT -> CameraView.WhiteBalance.DAYLIGHT
    WhiteBalance.CLOUDY -> CameraView.WhiteBalance.CLOUDY
    WhiteBalance.SHADE -> CameraView.WhiteBalance.SHADE
    WhiteBalance.TWILIGHT -> CameraView.WhiteBalance.TWILIGHT
    WhiteBalance.TUNGSTEN -> CameraView.WhiteBalance.TUNGSTEN
    WhiteBalance.FLUORESCENT -> CameraView.WhiteBalance.FLUORESCENT
    WhiteBalance.WARM_FLUORESCENT -> CameraView.WhiteBalance.WARM_FLUORESCENT
}

private fun Metering.toCameraView() = when (this) {
    Metering.MATRIX -> CameraView.Metering.MATRIX
    Metering.CENTER_WEIGHTED -> CameraView.Metering.CENTER_WEIGHTED
    Metering.SPOT -> CameraView.Metering.SPOT
}

private fun VideoCodec.toCameraView() = when (this) {
    VideoCodec.AUTO -> CameraView.VideoCodec.AUTO
    VideoCodec.H264 -> CameraView.VideoCodec.H264
    VideoCodec.HEVC -> CameraView.VideoCodec.HEVC
    VideoCodec.AV1 -> CameraView.VideoCodec.AV1
}

private fun Quality.toCameraView() = when (this) {
    Quality.LOW -> CameraView.Quality.LOW
    Quality.MEDIUM -> CameraView.Quality.MEDIUM
    Quality.HIGH -> CameraView.Quality.HIGH
    Quality.MAX -> CameraView.Quality.MAX
}

private fun Flash.toCameraView() = when (this) {
    Flash.AUTO -> CameraView.Flash.AUTO
    Flash.ON -> CameraView.Flash.ON
    Flash.OFF -> CameraView.Flash.OFF
}

private fun LensFacing.toCameraView() = when (this) {
    LensFacing.BACK -> CameraView.LensFacing.BACK
    LensFacing.FRONT -> CameraView.LensFacing.FRONT
    LensFacing.EXTERNAL -> CameraView.LensFacing.EXTERNAL
}

private fun Gesture.toCameraView() = when (this) {
    Gesture.SWIPE_VERTICAL -> CameraView.Gesture.SWIPE_VERTICAL
    Gesture.DOUBLE_TAP -> CameraView.Gesture.DOUBLE_TAP
    Gesture.LONG_PRESS_LOCK -> CameraView.Gesture.LONG_PRESS_LOCK
}

private fun CameraView.Gesture.toCompose() = when (this) {
    CameraView.Gesture.SWIPE_VERTICAL -> Gesture.SWIPE_VERTICAL
    CameraView.Gesture.DOUBLE_TAP -> Gesture.DOUBLE_TAP
    CameraView.Gesture.LONG_PRESS_LOCK -> Gesture.LONG_PRESS_LOCK
}

private fun ColorSpace.toCameraView() = when (this) {
    ColorSpace.SRGB -> CameraView.ColorSpace.SRGB
    ColorSpace.DISPLAY_P3 -> CameraView.ColorSpace.DISPLAY_P3
}

private fun ProcessingLevel.toCameraView() = CameraView.ProcessingLevel.valueOf(name)

private fun CameraView.ProcessingLevel.toCompose() = ProcessingLevel.valueOf(name)

private fun StabilizationMode.toCameraView() = CameraView.StabilizationMode.valueOf(name)

private fun CameraView.StabilizationMode.toCompose() = StabilizationMode.valueOf(name)

private fun AspectRatio.toCameraView() = when (this) {
    AspectRatio.AUTO -> CameraView.AspectRatio.AUTO
    AspectRatio.VIEW -> CameraView.AspectRatio.VIEW
    AspectRatio.RATIO_4_3 -> CameraView.AspectRatio.RATIO_4_3
    AspectRatio.RATIO_16_9 -> CameraView.AspectRatio.RATIO_16_9
    AspectRatio.RATIO_1_1 -> CameraView.AspectRatio.RATIO_1_1
}

private fun PictureFormat.toCameraView() = when (this) {
    PictureFormat.JPEG -> CameraView.PictureFormat.JPEG
    PictureFormat.ULTRA_HDR -> CameraView.PictureFormat.ULTRA_HDR
    PictureFormat.RAW -> CameraView.PictureFormat.RAW
    PictureFormat.RAW_JPEG -> CameraView.PictureFormat.RAW_JPEG
    PictureFormat.HEIF -> CameraView.PictureFormat.HEIF
}

private fun DynamicRange.toCameraView() = when (this) {
    DynamicRange.SDR -> CameraView.DynamicRange.SDR
    DynamicRange.HDR -> CameraView.DynamicRange.HDR
    DynamicRange.LOG -> CameraView.DynamicRange.LOG
}

private fun PanoramaMode.toCameraView() = when (this) {
    PanoramaMode.PANORAMA -> CameraView.PanoramaMode.PANORAMA
    PanoramaMode.PHOTOSPHERE -> CameraView.PanoramaMode.PHOTOSPHERE
}

private fun KeyHoldAction.toCameraView() = when (this) {
    KeyHoldAction.NONE -> CameraView.KeyHoldAction.NONE
    KeyHoldAction.RECORD -> CameraView.KeyHoldAction.RECORD
    KeyHoldAction.BURST -> CameraView.KeyHoldAction.BURST
}

@CameraView.PhotoMode
private fun PhotoMode.toCameraView(): Int = when (this) {
    PhotoMode.NONE -> CameraView.PhotoMode.NONE
    PhotoMode.BACKGROUND_BLUR -> CameraView.PhotoMode.BACKGROUND_BLUR
    PhotoMode.HDR -> CameraView.PhotoMode.HDR
    PhotoMode.NIGHT -> CameraView.PhotoMode.NIGHT
    PhotoMode.FACE_RETOUCH -> CameraView.PhotoMode.FACE_RETOUCH
    PhotoMode.AUTO -> CameraView.PhotoMode.AUTO
}

@Suppress("DEPRECATION")
private fun Extension.toPhotoMode() = when (this) {
    Extension.NONE -> PhotoMode.NONE
    Extension.BOKEH -> PhotoMode.BACKGROUND_BLUR
    Extension.HDR -> PhotoMode.HDR
    Extension.NIGHT -> PhotoMode.NIGHT
    Extension.FACE_RETOUCH -> PhotoMode.FACE_RETOUCH
    Extension.AUTO -> PhotoMode.AUTO
}

/** Asks for an extension the deprecated way, which runs only the camera's own processing. */
@Suppress("DEPRECATION")
private fun CameraView.applyExtension(extension: Extension) {
    setExtension(extension.toCameraView())
}

/** The mode the settings ask for: their photoMode, or else the deprecated extension's. */
@Suppress("DEPRECATION")
private fun CameraSettings.photoModeInUse(): PhotoMode =
    if (photoMode != PhotoMode.NONE) photoMode else extension.toPhotoMode()

/**
 * The deprecated extension the settings ask for, which runs only through the camera's own
 * processing, or null where their photoMode, or no mode at all, is what they ask for.
 */
@Suppress("DEPRECATION")
private fun CameraSettings.extensionInUse(): Extension? =
    if (photoMode == PhotoMode.NONE && extension != Extension.NONE) extension else null

@Suppress("DEPRECATION")
private fun Extension.toCameraView() = when (this) {
    Extension.NONE -> CameraView.Extension.NONE
    Extension.BOKEH -> CameraView.Extension.BOKEH
    Extension.HDR -> CameraView.Extension.HDR
    Extension.NIGHT -> CameraView.Extension.NIGHT
    Extension.FACE_RETOUCH -> CameraView.Extension.FACE_RETOUCH
    Extension.AUTO -> CameraView.Extension.AUTO
}

/**
 * A Composable that displays a preview of the camera, asked what to do by hoisted [settings] and
 * worked through a hoisted [controller].
 *
 * **Important:** This composable requires [Manifest.permission.CAMERA] to be granted *before* it
 * is included in the composition. The underlying view will not be opened or functional otherwise.
 *
 * Every request the camera takes is a property of [settings], which the caller reads and changes
 * as state and which survive a rotation and process death. The camera writes back what it changes
 * itself: a pinch sets [CameraSettings.zoomRatio], and [CameraController.toggleCamera] sets
 * [CameraSettings.lensFacing]. What the camera can do in answer is [CameraController.state].
 *
 * ```
 * val settings = rememberCameraSettings()
 * val controller = rememberCameraController()
 * Camera(settings = settings, controller = controller, modifier = Modifier.fillMaxSize())
 * Button(onClick = { controller.takePicture() }, enabled = controller.state != null) { ... }
 * ```
 *
 * @param settings What the camera is asked to do. See [rememberCameraSettings].
 * @param controller Takes pictures and recordings, and says what the camera can do. See
 *  [rememberCameraController]. Another implementation works the camera only through [settings].
 * @param modifier Modifier for layout.
 * @param frameRenderer Draws every frame on its way to the preview, the recording and the
 *  pictures, or null for the camera's own frames. Objects like this one are not saved, so they are
 *  parameters rather than settings.
 * @param cameraTextureProvider Creates the texture the camera writes its frames into, or null for
 *  the library's own.
 * @param audioProcessor Changes the sound from the camera's microphone on its way to recordings
 *  and streams that start afterwards, after [CameraSettings.voice] and [CameraSettings.pitch]
 *  and before [CameraSettings.audioGain], or null to leave it as it is. See [AudioProcessor].
 * @param onShutter Called as a picture is exposed, before it is saved.
 * @param onImageCaptured Receives a picture from [CameraController.takePicture] given a file.
 * @param onImageSaved Receives where a picture from [CameraController.takePicture] without a file
 *  was filed.
 * @param onVideoCaptured Receives a video from [CameraController.startRecording] given a file.
 * @param onVideoSaved Receives where a video from [CameraController.startRecording] without a
 *  file was filed.
 * @param onPreviewStarted Called as the preview's first frame shows, after the camera opens and
 *  again after each switch of lens.
 * @param onCameraError Called once when the camera fails to open, or fails while open, and the
 *  library has stopped trying, with why. A capture asked for afterwards fails with the same error.
 * @param onGesture Called as one of [CameraSettings.gestures] finishes. The camera does nothing
 *  with it itself: switching cameras on it, say, is [CameraController.toggleCamera].
 * @param onCountdown Called as a capture delayed by [CameraSettings.captureDelayMillis] starts
 *  counting down and then once a second, with how long is left.
 * @param onCountdownCancelled Called when a delayed capture is cancelled before it is taken.
 * @param onReadings Receives what the camera exposes at, where it focuses and the colour
 *  temperature it balances for, for a pro readout: at most four times a second, and only when
 *  something changed. Null, the default, asks the camera for none of it.
 * @param onAudioLevel Receives the level of the sound being recorded, twenty times a second while
 *  a recording runs, in dBFS: its loudest sample, 0 at full scale, and its RMS, where a
 *  full-scale sine wave reads -3; both negative infinity in silence. Null, the default, measures
 *  nothing. Give it before the recording starts.
 * @param onHistogram Receives the preview's histogram, at most ten times a second: how many pixels
 *  of what it shows sit at each level of luma, red, green and blue, for the app to draw. Null, the
 *  default, counts none.
 * @param onWaveform Receives the preview's waveform, at most ten times a second: for each column
 *  of what it shows, how many pixels sit at each level of luma. Null, the default, counts none.
 * @param onSuggestions Called with everything in view that [CameraSettings.detections] notices,
 *  each time it changes, as [CameraView.SuggestionListener] hears it.
 * @param onCreateSuggestionActions Called as a suggestion comes into view, to add an item to the
 *  menu for each action to offer on it. The camera draws them beside it as round buttons with the
 *  items' icons, as [CameraView.setSuggestionActionCallback] describes. Null, as by default, to
 *  draw nothing.
 * @param onSuggestionActionClicked Called as one of those actions is pressed, returning whether
 *  it was handled; if not, the item's intent, if it has one, is started.
 */
@RequiresPermission(Manifest.permission.CAMERA)
@Composable
fun Camera(
    settings: CameraSettings = rememberCameraSettings(),
    controller: CameraController = rememberCameraController(),
    modifier: Modifier = Modifier,
    frameRenderer: FrameRenderer? = null,
    cameraTextureProvider: CameraTextureProvider? = null,
    audioProcessor: AudioProcessor? = null,
    onShutter: () -> Unit = {},
    onImageConfirmation: () -> Unit = {},
    onImageCaptured: (file: File) -> Unit = {},
    onImageSaved: (uri: Uri) -> Unit = {},
    onImageCaptureFailed: () -> Unit = {},
    onVideoConfirmation: () -> Unit = {},
    onVideoCaptured: (file: File) -> Unit = {},
    onVideoSaved: (uri: Uri) -> Unit = {},
    onVideoCaptureFailed: () -> Unit = {},
    onCameraOpened: () -> Unit = {},
    onCameraClosed: () -> Unit = {},
    onPreviewStarted: () -> Unit = {},
    onCameraError: (error: CameraError) -> Unit = {},
    onGesture: (gesture: Gesture) -> Unit = {},
    onCountdown: (remainingMillis: Long) -> Unit = {},
    onCountdownCancelled: () -> Unit = {},
    onReadings: ((readings: CameraReadings) -> Unit)? = null,
    onAudioLevel: ((peakDbfs: Float, rmsDbfs: Float) -> Unit)? = null,
    onHistogram: ((histogram: Histogram) -> Unit)? = null,
    onWaveform: ((waveform: Waveform) -> Unit)? = null,
    onSuggestions: (suggestions: List<Suggestion>) -> Unit = {},
    onCreateSuggestionActions: ((suggestion: Suggestion, menu: Menu) -> Unit)? = null,
    onSuggestionActionClicked: (suggestion: Suggestion, item: MenuItem) -> Boolean =
        { _, _ -> false },
) {
    val zoomSync = remember { ZoomSync() }
    val context = LocalContext.current
    LaunchedEffect(settings) { settings.restoreAudioInput(context) }
    val hoisted = controller as? HoistedCameraController
    // A controller from elsewhere, such as a test's fake, is not bound to anything; the camera
    // still runs from the settings.
    val unbound = remember { mutableStateOf<CameraController?>(null) }
    val unpublished = remember { mutableStateOf<CameraState?>(null) }
    val bound = hoisted?.bound ?: unbound
    val published = hoisted?.published ?: unpublished
    DisposableEffect(hoisted, settings) {
        hoisted?.settings = settings
        onDispose {
            if (hoisted?.settings === settings) {
                hoisted.settings = null
            }
        }
    }
    // Key settings asked of the controller before this camera showed reach it once it binds.
    val boundController = hoisted?.bound?.value
    LaunchedEffect(boundController) {
        if (boundController != null) {
            hoisted?.applyKeySettings(boundController)
        }
    }
    CameraImpl(
        modifier = modifier,
        quality = settings.quality,
        flash = settings.flash,
        lensFacing = settings.lensFacing,
        pinchToZoom = settings.pinchToZoom,
        gestures = settings.gestures,
        maxVideoDuration = settings.maxVideoDuration,
        maxVideoSize = settings.maxVideoSize,
        imageConfirmationEnabled = settings.imageConfirmationEnabled,
        videoConfirmationEnabled = settings.videoConfirmationEnabled,
        matchPreviewAspectRatioEnabled = settings.matchPreviewAspectRatioEnabled,
        applyZoom = { view -> zoomSync.update(view, settings.zoomRatio, settings.animateZoom) },
        frameRenderer = frameRenderer,
        cameraTextureProvider = cameraTextureProvider,
        exposureCompensation = settings.exposureCompensation,
        torchEnabled = settings.torchEnabled,
        colorSpace = settings.colorSpace,
        pictureFormat = settings.pictureFormat,
        dynamicRange = settings.dynamicRange,
        photoMode = settings.photoModeInUse(),
        extension = settings.extensionInUse(),
        pictureQuality = settings.pictureQuality,
        stabilizationEnabled = settings.stabilizationEnabled,
        stabilizationMode = settings.stabilizationMode,
        noiseReduction = settings.noiseReduction,
        sharpening = settings.sharpening,
        lowLightBoostEnabled = settings.lowLightBoostEnabled,
        motionPhotoEnabled = settings.motionPhotoEnabled,
        timeLapseSpeed = settings.timeLapseSpeed,
        slowMotionFrameRate = settings.slowMotionFrameRate,
        shutterSoundEnabled = settings.shutterSoundEnabled,
        shutterSound = settings.shutterSound,
        captureDelayMillis = settings.captureDelayMillis,
        aspectRatio = settings.aspectRatio,
        onCountdown = onCountdown,
        onCountdownCancelled = onCountdownCancelled,
        detections = settings.detections,
        onSuggestions = onSuggestions,
        onCreateSuggestionActions = onCreateSuggestionActions,
        onSuggestionActionClicked = onSuggestionActionClicked,
        gridEnabled = settings.gridEnabled,
        levelEnabled = settings.levelEnabled,
        barcodeHighlightEnabled = settings.barcodeHighlightEnabled,
        whiteBalance = settings.whiteBalance,
        colorTemperature = settings.colorTemperature,
        colorTint = settings.colorTint,
        iso = settings.iso,
        exposureTime = settings.exposureTime,
        audioInput = settings.audioInput,
        audioGain = settings.audioGain,
        audioMuted = settings.audioMuted,
        windNoiseReductionEnabled = settings.windNoiseReductionEnabled,
        voice = settings.voice,
        pitch = settings.pitch,
        audioProcessor = audioProcessor,
        microphoneDirection = settings.microphoneDirection,
        onAudioLevel = onAudioLevel,
        exposureLocked = settings.exposureLocked,
        whiteBalanceLocked = settings.whiteBalanceLocked,
        focusLocked = settings.focusLocked,
        metering = settings.metering,
        zebraEnabled = settings.zebraEnabled,
        zebraThreshold = settings.zebraThreshold,
        zebraColor = settings.zebraColor,
        falseColorEnabled = settings.falseColorEnabled,
        onHistogram = onHistogram,
        onWaveform = onWaveform,
        videoFrameRate = settings.videoFrameRate,
        videoCodec = settings.videoCodec,
        videoBitRate = settings.videoBitRate,
        timecodeEnabled = settings.timecodeEnabled,
        focusDistance = settings.focusDistance,
        focusPeakingEnabled = settings.focusPeakingEnabled,
        focusPeakingColor = settings.focusPeakingColor,
        lens = settings.lens,
        locationTaggingEnabled = settings.locationTaggingEnabled,
        controller = bound,
        state = published,
        onShutter = onShutter,
        onImageConfirmation = onImageConfirmation,
        onImageCaptured = onImageCaptured,
        onImageSaved = onImageSaved,
        onImageCaptureFailed = onImageCaptureFailed,
        onVideoConfirmation = onVideoConfirmation,
        onVideoCaptured = onVideoCaptured,
        onVideoSaved = onVideoSaved,
        onVideoCaptureFailed = onVideoCaptureFailed,
        onCameraOpened = onCameraOpened,
        onCameraClosed = onCameraClosed,
        onPreviewStarted = onPreviewStarted,
        onCameraError = onCameraError,
        onGesture = onGesture,
        onReadings = onReadings,
        onZoomChanged = { ratio ->
            // Written back, so the settings hold the zoom a pinch reached. ZoomSync knows the
            // ratio as the view's own and does not push it back.
            zoomSync.onReported(ratio)
            settings.zoomRatio = ratio
        },
    )
}

@Deprecated(
    "Kept for binary compatibility. The overload with onPreviewStarted and onCameraError " +
        "replaces it.",
    level = DeprecationLevel.HIDDEN,
)
@RequiresPermission(Manifest.permission.CAMERA)
@Composable
fun Camera(
    settings: CameraSettings = rememberCameraSettings(),
    controller: CameraController = rememberCameraController(),
    modifier: Modifier = Modifier,
    frameRenderer: FrameRenderer? = null,
    cameraTextureProvider: CameraTextureProvider? = null,
    audioProcessor: AudioProcessor? = null,
    onShutter: () -> Unit = {},
    onImageConfirmation: () -> Unit = {},
    onImageCaptured: (file: File) -> Unit = {},
    onImageSaved: (uri: Uri) -> Unit = {},
    onImageCaptureFailed: () -> Unit = {},
    onVideoConfirmation: () -> Unit = {},
    onVideoCaptured: (file: File) -> Unit = {},
    onVideoSaved: (uri: Uri) -> Unit = {},
    onVideoCaptureFailed: () -> Unit = {},
    onCameraOpened: () -> Unit = {},
    onCameraClosed: () -> Unit = {},
    onGesture: (gesture: Gesture) -> Unit = {},
    onCountdown: (remainingMillis: Long) -> Unit = {},
    onCountdownCancelled: () -> Unit = {},
    onReadings: ((readings: CameraReadings) -> Unit)? = null,
    onAudioLevel: ((peakDbfs: Float, rmsDbfs: Float) -> Unit)? = null,
    onHistogram: ((histogram: Histogram) -> Unit)? = null,
    onWaveform: ((waveform: Waveform) -> Unit)? = null,
    onSuggestions: (suggestions: List<Suggestion>) -> Unit = {},
    onCreateSuggestionActions: ((suggestion: Suggestion, menu: Menu) -> Unit)? = null,
    onSuggestionActionClicked: (suggestion: Suggestion, item: MenuItem) -> Boolean =
        { _, _ -> false },
) {
    Camera(
        settings = settings,
        controller = controller,
        modifier = modifier,
        frameRenderer = frameRenderer,
        cameraTextureProvider = cameraTextureProvider,
        audioProcessor = audioProcessor,
        onShutter = onShutter,
        onImageConfirmation = onImageConfirmation,
        onImageCaptured = onImageCaptured,
        onImageSaved = onImageSaved,
        onImageCaptureFailed = onImageCaptureFailed,
        onVideoConfirmation = onVideoConfirmation,
        onVideoCaptured = onVideoCaptured,
        onVideoSaved = onVideoSaved,
        onVideoCaptureFailed = onVideoCaptureFailed,
        onCameraOpened = onCameraOpened,
        onCameraClosed = onCameraClosed,
        onGesture = onGesture,
        onCountdown = onCountdown,
        onCountdownCancelled = onCountdownCancelled,
        onReadings = onReadings,
        onAudioLevel = onAudioLevel,
        onHistogram = onHistogram,
        onWaveform = onWaveform,
        onSuggestions = onSuggestions,
        onCreateSuggestionActions = onCreateSuggestionActions,
        onSuggestionActionClicked = onSuggestionActionClicked,
    )
}

/**
 * A Composable that displays a preview of the camera.
 *
 * **Important:** This composable requires [Manifest.permission.CAMERA] to be granted *before* it
 * is included in the composition. The underlying view will not be opened or functional otherwise.
 * Use conditional rendering based on permission status at the call site.
 *
 * Showing a preview and taking pictures need nothing else. The microphone is only required by
 * [CameraController.startRecording] and [CameraController.stream], which ask for it themselves.
 * Outputs are written to the [File] you pass in, or filed where the gallery looks by the
 * controller's takePicture() and startRecording(), which below API 29 needs
 * WRITE_EXTERNAL_STORAGE.
 *
 * Several of the settings below depend on what the camera can do. [CameraState] says which ones
 * the active camera will accept.
 *
 * @param modifier Modifier for layout.
 * @param quality The quality for image and video outputs.
 * @param flash The active flash strategy.
 * @param lensFacing Which camera (front or back) to use.
 * @param pinchToZoom Allows the user to pinch the camera to zoom in/out.
 * @param gestures The gestures on the preview reported to [onGesture], none by default. Each that
 *  is left out leaves the touches it would use to tap-to-focus and [pinchToZoom].
 * @param maxVideoDuration The maximum video duration in milliseconds.
 * @param maxVideoSize The maximum video size in bytes.
 * @param imageConfirmationEnabled Requires images to be confirmed via {@link CameraController#confirmPicture()} before saved. A preview of the image will be displayed.
 * @param videoConfirmationEnabled Requires videos to be confirmed via {@link CameraController#confirmVideo()} before saved. A preview of the video will be displayed.
 * @param matchPreviewAspectRatioEnabled Attempts to match image and video outputs to the preview aspect ratio,
 *  cutting each to the part of the camera's frame the view shows. On the old camera API from API 21
 *  a recording the camera would make in another shape is drawn through GL and cut to the view's.
 *  Below API 21 the camera feeds the recorder directly, so a recording takes the view's shape only
 *  where the camera records a size of that shape at the quality's resolution.
 * @param zoomRatio The zoom in the camera's own terms, where 1 is the main lens, from
 *  [CameraState.minZoomRatio] to [CameraState.maxZoomRatio]. Null leaves the zoom to the camera,
 *  which is what [pinchToZoom] drives. A ratio reaches the camera when it changes, so an
 *  unrelated recomposition does not undo a pinch, and writing the ratios [onZoomChanged] reports
 *  back into it is safe: the camera's own report is not handed back to it.
 * @param animateZoom Eases the camera over to each new zoomRatio, as a tap on a zoom button does
 *  in a phone's camera app, rather than jumping to it.
 * @param exposureCompensation Shifts the camera's automatic exposure brighter (positive) or darker
 *  (negative) than it would choose by itself, in the preview, pictures and recordings. It biases
 *  auto-exposure rather than replacing it. The value is an index, not a number of stops: each
 *  step is worth [CameraState.exposureCompensationStep] EV, so with a step of 1/6, 6 is +1 EV.
 *  0 is no compensation, and an index outside [CameraState.minExposureCompensation] to
 *  [CameraState.maxExposureCompensation] is clamped to that range. A camera without
 *  [CameraState.isExposureCompensationSupported] ignores it.
 * @param torchEnabled Lights the flash as a steady light, rather than for a capture, on a camera
 *  with [CameraState.hasFlash]. It stays lit through pictures and recordings. It cannot be
 *  combined with [lowLightBoostEnabled], which wins when both are asked for.
 * @param colorSpace The range of colours pictures are recorded in.
 * @param pictureFormat The file a picture is written as.
 * @param dynamicRange The dynamic range videos are recorded in.
 * @param extension One of the phone maker's own photo modes, which runs only through the camera's
 *  own processing: a camera without it takes ordinary pictures. [CameraSettings.photoMode] runs a
 *  mode through the library's processing where the camera has none.
 * @param pictureQuality How hard a still capture is compressed, from 1 to 100.
 * @param stabilizationEnabled Steadies the preview and recorded video against hand shake, on a
 *  camera with [CameraState.isStabilizationSupported]. A change reconfigures the camera, and one
 *  made during a recording waits for the recording to end.
 * @param lowLightBoostEnabled Brightens the preview and recordings in a dark scene, on a camera
 *  with [CameraState.isLowLightBoostSupported], for which it may lower the frame rate.
 * @param motionPhotoEnabled Makes each picture a motion photo, with the moments around the shutter
 *  as a short clip in the JPEG, on a camera with [CameraState.isMotionPhotoSupported]. A picture
 *  is then reported about a second and a half after its shutter. Pictures carry no clip while
 *  recording,
 *  in a [pictureFormat] other than [PictureFormat.JPEG], while a [frameRenderer] draws, or with an
 *  [extension].
 * @param timeLapseSpeed How many times faster than real time a recording plays back, where 1
 *  records normally. Above 1, a recording keeps one frame in that many, plays them at the normal
 *  frame rate and has no sound. Read when [CameraController.startRecording] is called. A
 *  recording that is asked for a [slowMotionFrameRate] as well fails.
 * @param slowMotionFrameRate How many frames a second a recording is taken at for slow motion, one
 *  of [CameraState.supportedSlowMotionFrameRates], or 0 to record normally. A slow-motion
 *  recording plays back at 30 frames a second without sound, so 240 plays eight times slower.
 *  Read when [CameraController.startRecording] is called. A recording at a rate the camera does
 *  not take, or while a [frameRenderer] draws, fails, and pictures fail while one runs.
 * @param shutterSoundEnabled Plays the platform's click and recording tones. Where the law
 *  requires them, they play regardless.
 * @param shutterSound A raw resource played in place of the platform's click, or 0 for the click.
 * @param gridEnabled Draws a grid over the preview, two lines each way dividing what the user sees
 *  of it into thirds, in the theme's colorControlNormal.
 * @param levelEnabled Shows a level over the preview: a ring with a line along the horizon and a
 *  pitch ladder while the phone is held nearly upright, in portrait or landscape, and the ring
 *  with a dot marking straight down while it points at the floor or the ceiling. Within a degree
 *  of level, or of pointing level, each part lights up amber.
 * @param barcodeHighlightEnabled Highlights the codes [CameraController.enterBarcodeScanner]
 *  finds, with light on each code's corners, and lifts the chosen one out of the scene above the
 *  dimmed preview until [CameraController.dismissBarcode], or a tap beside it, puts it back. The
 *  overload of [CameraController.enterBarcodeScanner] that takes onBarcodeChosen and
 *  onBarcodeDismissed hears of both.
 * @param frameRenderer Draws every frame on its way to the preview, the recording and the
 *  pictures, or null for the camera's own frames. [CameraState.isFrameEffectSupported] says
 *  whether this camera can.
 * @param cameraTextureProvider Creates the texture the camera writes its frames into, or null for
 *  the library's own. Changing it restarts the camera; changing [frameRenderer] does not.
 * @param controller Exposes the methods {@link CameraController#takePicture(File)},
 *  {@link CameraController#startBurst}, {@link CameraController#startRecording(File)} and
 *  {@link CameraController#stopRecording()}.
 * @param state Receives what the camera can do and what it is doing, or null while it is closed.
 * @param onShutter Called as a picture is exposed, before it is saved: the moment for a shutter
 *  animation, or for a sound of the app's own with [shutterSoundEnabled] off.
 * @param onImageCaptured Receives a picture from [CameraController.takePicture] given a file.
 * @param onImageSaved Receives where a picture from [CameraController.takePicture] without a file
 *  was filed. [PictureFormat.RAW_JPEG] files a JPEG and a DNG, and this receives each, the JPEG
 *  first, once both are filed.
 * @param onVideoCaptured Receives a video from [CameraController.startRecording] given a file.
 * @param onVideoSaved Receives where a video from [CameraController.startRecording] without a
 *  file was filed.
 * @param onGesture Called as one of [gestures] finishes. The camera does nothing with it itself:
 *  switching cameras on it, say, is a change of lensFacing.
 * @param onZoomChanged Called with the zoom ratio whenever it changes, a pinch included, which is
 *  what keeps buttons for [CameraState.zoomPresets] in step with the gesture.
 */
@Deprecated("The controller and the camera's answers come out through MutableState handed in, " +
    "and the settings are not saved. Hoist them: Camera(settings = rememberCameraSettings(), " +
    "controller = rememberCameraController()), with each setting a property of CameraSettings and " +
    "the answers in CameraController.state.")
@Suppress("DEPRECATION")
@RequiresPermission(Manifest.permission.CAMERA)
@Composable
fun Camera(
    modifier: Modifier = Modifier,
    quality: Quality = Quality.HIGH,
    flash: Flash = Flash.AUTO,
    lensFacing: LensFacing = LensFacing.BACK,
    pinchToZoom: Boolean = true,
    gestures: Set<Gesture> = emptySet(),
    maxVideoDuration: Long? = null,
    maxVideoSize: Long? = null,
    imageConfirmationEnabled: Boolean = false,
    videoConfirmationEnabled: Boolean = false,
    matchPreviewAspectRatioEnabled: Boolean = true,
    zoomRatio: Float? = null,
    animateZoom: Boolean = false,
    exposureCompensation: Int = 0,
    torchEnabled: Boolean = false,
    colorSpace: ColorSpace = ColorSpace.SRGB,
    pictureFormat: PictureFormat = PictureFormat.JPEG,
    dynamicRange: DynamicRange = DynamicRange.SDR,
    extension: Extension = Extension.NONE,
    pictureQuality: Int = ICameraModule.DEFAULT_PICTURE_QUALITY,
    stabilizationEnabled: Boolean = false,
    lowLightBoostEnabled: Boolean = false,
    motionPhotoEnabled: Boolean = false,
    timeLapseSpeed: Int = 1,
    slowMotionFrameRate: Int = 0,
    shutterSoundEnabled: Boolean = true,
    @RawRes shutterSound: Int = 0,
    gridEnabled: Boolean = false,
    levelEnabled: Boolean = false,
    barcodeHighlightEnabled: Boolean = false,
    frameRenderer: FrameRenderer? = null,
    cameraTextureProvider: CameraTextureProvider? = null,
    controller: MutableState<CameraController?>,
    state: MutableState<CameraState?> = remember { mutableStateOf(null) },
    onShutter: () -> Unit = {},
    onImageConfirmation: () -> Unit = {},
    onImageCaptured: (file: File) -> Unit = {},
    onImageSaved: (uri: Uri) -> Unit = {},
    onImageCaptureFailed: () -> Unit = {},
    onVideoConfirmation: () -> Unit = {},
    onVideoCaptured: (file: File) -> Unit = {},
    onVideoSaved: (uri: Uri) -> Unit = {},
    onVideoCaptureFailed: () -> Unit = {},
    onCameraOpened: () -> Unit = {},
    onCameraClosed: () -> Unit = {},
    onGesture: (gesture: Gesture) -> Unit = {},
    onZoomChanged: (ratio: Float) -> Unit = {},
) {
    val zoomSync = remember { ZoomSync() }
    CameraImpl(
        modifier = modifier,
        quality = quality,
        flash = flash,
        lensFacing = lensFacing,
        pinchToZoom = pinchToZoom,
        gestures = gestures,
        maxVideoDuration = maxVideoDuration,
        maxVideoSize = maxVideoSize,
        imageConfirmationEnabled = imageConfirmationEnabled,
        videoConfirmationEnabled = videoConfirmationEnabled,
        matchPreviewAspectRatioEnabled = matchPreviewAspectRatioEnabled,
        applyZoom = { view -> zoomSync.update(view, zoomRatio, animateZoom) },
        frameRenderer = frameRenderer,
        cameraTextureProvider = cameraTextureProvider,
        exposureCompensation = exposureCompensation,
        torchEnabled = torchEnabled,
        colorSpace = colorSpace,
        pictureFormat = pictureFormat,
        dynamicRange = dynamicRange,
        photoMode = extension.toPhotoMode(),
        extension = extension,
        pictureQuality = pictureQuality,
        stabilizationEnabled = stabilizationEnabled,
        lowLightBoostEnabled = lowLightBoostEnabled,
        motionPhotoEnabled = motionPhotoEnabled,
        timeLapseSpeed = timeLapseSpeed,
        slowMotionFrameRate = slowMotionFrameRate,
        shutterSoundEnabled = shutterSoundEnabled,
        shutterSound = shutterSound,
        captureDelayMillis = 0,
        onCountdown = {},
        onCountdownCancelled = {},
        detections = 0,
        onSuggestions = {},
        onCreateSuggestionActions = null,
        onSuggestionActionClicked = { _, _ -> false },
        gridEnabled = gridEnabled,
        levelEnabled = levelEnabled,
        barcodeHighlightEnabled = barcodeHighlightEnabled,
        controller = controller,
        state = state,
        onShutter = onShutter,
        onImageConfirmation = onImageConfirmation,
        onImageCaptured = onImageCaptured,
        onImageSaved = onImageSaved,
        onImageCaptureFailed = onImageCaptureFailed,
        onVideoConfirmation = onVideoConfirmation,
        onVideoCaptured = onVideoCaptured,
        onVideoSaved = onVideoSaved,
        onVideoCaptureFailed = onVideoCaptureFailed,
        onCameraOpened = onCameraOpened,
        onCameraClosed = onCameraClosed,
        onGesture = onGesture,
        onZoomChanged = { ratio ->
            zoomSync.onReported(ratio)
            onZoomChanged(ratio)
        },
    )
}

@Deprecated(
    "Kept for binary compatibility. The overload with barcodeHighlightEnabled replaces it.",
    level = DeprecationLevel.HIDDEN,
)
@Suppress("DEPRECATION")
@RequiresPermission(Manifest.permission.CAMERA)
@Composable
fun Camera(
    modifier: Modifier = Modifier,
    quality: Quality = Quality.HIGH,
    flash: Flash = Flash.AUTO,
    lensFacing: LensFacing = LensFacing.BACK,
    pinchToZoom: Boolean = true,
    gestures: Set<Gesture> = emptySet(),
    maxVideoDuration: Long? = null,
    maxVideoSize: Long? = null,
    imageConfirmationEnabled: Boolean = false,
    videoConfirmationEnabled: Boolean = false,
    matchPreviewAspectRatioEnabled: Boolean = true,
    zoomRatio: Float? = null,
    animateZoom: Boolean = false,
    exposureCompensation: Int = 0,
    torchEnabled: Boolean = false,
    colorSpace: ColorSpace = ColorSpace.SRGB,
    pictureFormat: PictureFormat = PictureFormat.JPEG,
    dynamicRange: DynamicRange = DynamicRange.SDR,
    extension: Extension = Extension.NONE,
    pictureQuality: Int = ICameraModule.DEFAULT_PICTURE_QUALITY,
    stabilizationEnabled: Boolean = false,
    lowLightBoostEnabled: Boolean = false,
    motionPhotoEnabled: Boolean = false,
    timeLapseSpeed: Int = 1,
    slowMotionFrameRate: Int = 0,
    shutterSoundEnabled: Boolean = true,
    @RawRes shutterSound: Int = 0,
    gridEnabled: Boolean = false,
    levelEnabled: Boolean = false,
    frameRenderer: FrameRenderer? = null,
    cameraTextureProvider: CameraTextureProvider? = null,
    controller: MutableState<CameraController?>,
    state: MutableState<CameraState?> = remember { mutableStateOf(null) },
    onShutter: () -> Unit = {},
    onImageConfirmation: () -> Unit = {},
    onImageCaptured: (file: File) -> Unit = {},
    onImageSaved: (uri: Uri) -> Unit = {},
    onImageCaptureFailed: () -> Unit = {},
    onVideoConfirmation: () -> Unit = {},
    onVideoCaptured: (file: File) -> Unit = {},
    onVideoSaved: (uri: Uri) -> Unit = {},
    onVideoCaptureFailed: () -> Unit = {},
    onCameraOpened: () -> Unit = {},
    onCameraClosed: () -> Unit = {},
    onGesture: (gesture: Gesture) -> Unit = {},
    onZoomChanged: (ratio: Float) -> Unit = {},
) {
    Camera(
        modifier = modifier,
        quality = quality,
        flash = flash,
        lensFacing = lensFacing,
        pinchToZoom = pinchToZoom,
        gestures = gestures,
        maxVideoDuration = maxVideoDuration,
        maxVideoSize = maxVideoSize,
        imageConfirmationEnabled = imageConfirmationEnabled,
        videoConfirmationEnabled = videoConfirmationEnabled,
        matchPreviewAspectRatioEnabled = matchPreviewAspectRatioEnabled,
        zoomRatio = zoomRatio,
        animateZoom = animateZoom,
        exposureCompensation = exposureCompensation,
        torchEnabled = torchEnabled,
        colorSpace = colorSpace,
        pictureFormat = pictureFormat,
        dynamicRange = dynamicRange,
        extension = extension,
        pictureQuality = pictureQuality,
        stabilizationEnabled = stabilizationEnabled,
        lowLightBoostEnabled = lowLightBoostEnabled,
        motionPhotoEnabled = motionPhotoEnabled,
        timeLapseSpeed = timeLapseSpeed,
        slowMotionFrameRate = slowMotionFrameRate,
        shutterSoundEnabled = shutterSoundEnabled,
        shutterSound = shutterSound,
        gridEnabled = gridEnabled,
        levelEnabled = levelEnabled,
        frameRenderer = frameRenderer,
        cameraTextureProvider = cameraTextureProvider,
        controller = controller,
        state = state,
        onShutter = onShutter,
        onImageConfirmation = onImageConfirmation,
        onImageCaptured = onImageCaptured,
        onImageSaved = onImageSaved,
        onImageCaptureFailed = onImageCaptureFailed,
        onVideoConfirmation = onVideoConfirmation,
        onVideoCaptured = onVideoCaptured,
        onVideoSaved = onVideoSaved,
        onVideoCaptureFailed = onVideoCaptureFailed,
        onCameraOpened = onCameraOpened,
        onCameraClosed = onCameraClosed,
        onGesture = onGesture,
        onZoomChanged = onZoomChanged,
    )
}

@Deprecated(
    "Kept for binary compatibility. The overload with timeLapseSpeed replaces it.",
    level = DeprecationLevel.HIDDEN,
)
@Suppress("DEPRECATION")
@RequiresPermission(Manifest.permission.CAMERA)
@Composable
fun Camera(
    modifier: Modifier = Modifier,
    quality: Quality = Quality.HIGH,
    flash: Flash = Flash.AUTO,
    lensFacing: LensFacing = LensFacing.BACK,
    pinchToZoom: Boolean = true,
    gestures: Set<Gesture> = emptySet(),
    maxVideoDuration: Long? = null,
    maxVideoSize: Long? = null,
    imageConfirmationEnabled: Boolean = false,
    videoConfirmationEnabled: Boolean = false,
    matchPreviewAspectRatioEnabled: Boolean = true,
    zoomRatio: Float? = null,
    animateZoom: Boolean = false,
    exposureCompensation: Int = 0,
    torchEnabled: Boolean = false,
    colorSpace: ColorSpace = ColorSpace.SRGB,
    pictureFormat: PictureFormat = PictureFormat.JPEG,
    dynamicRange: DynamicRange = DynamicRange.SDR,
    extension: Extension = Extension.NONE,
    pictureQuality: Int = ICameraModule.DEFAULT_PICTURE_QUALITY,
    stabilizationEnabled: Boolean = false,
    lowLightBoostEnabled: Boolean = false,
    motionPhotoEnabled: Boolean = false,
    slowMotionFrameRate: Int = 0,
    shutterSoundEnabled: Boolean = true,
    @RawRes shutterSound: Int = 0,
    gridEnabled: Boolean = false,
    levelEnabled: Boolean = false,
    frameRenderer: FrameRenderer? = null,
    cameraTextureProvider: CameraTextureProvider? = null,
    controller: MutableState<CameraController?>,
    state: MutableState<CameraState?> = remember { mutableStateOf(null) },
    onShutter: () -> Unit = {},
    onImageConfirmation: () -> Unit = {},
    onImageCaptured: (file: File) -> Unit = {},
    onImageSaved: (uri: Uri) -> Unit = {},
    onImageCaptureFailed: () -> Unit = {},
    onVideoConfirmation: () -> Unit = {},
    onVideoCaptured: (file: File) -> Unit = {},
    onVideoSaved: (uri: Uri) -> Unit = {},
    onVideoCaptureFailed: () -> Unit = {},
    onCameraOpened: () -> Unit = {},
    onCameraClosed: () -> Unit = {},
    onGesture: (gesture: Gesture) -> Unit = {},
    onZoomChanged: (ratio: Float) -> Unit = {},
) {
    Camera(
        modifier = modifier,
        quality = quality,
        flash = flash,
        lensFacing = lensFacing,
        pinchToZoom = pinchToZoom,
        gestures = gestures,
        maxVideoDuration = maxVideoDuration,
        maxVideoSize = maxVideoSize,
        imageConfirmationEnabled = imageConfirmationEnabled,
        videoConfirmationEnabled = videoConfirmationEnabled,
        matchPreviewAspectRatioEnabled = matchPreviewAspectRatioEnabled,
        zoomRatio = zoomRatio,
        animateZoom = animateZoom,
        exposureCompensation = exposureCompensation,
        torchEnabled = torchEnabled,
        colorSpace = colorSpace,
        pictureFormat = pictureFormat,
        dynamicRange = dynamicRange,
        extension = extension,
        pictureQuality = pictureQuality,
        stabilizationEnabled = stabilizationEnabled,
        lowLightBoostEnabled = lowLightBoostEnabled,
        motionPhotoEnabled = motionPhotoEnabled,
        slowMotionFrameRate = slowMotionFrameRate,
        shutterSoundEnabled = shutterSoundEnabled,
        shutterSound = shutterSound,
        gridEnabled = gridEnabled,
        levelEnabled = levelEnabled,
        frameRenderer = frameRenderer,
        cameraTextureProvider = cameraTextureProvider,
        controller = controller,
        state = state,
        onShutter = onShutter,
        onImageConfirmation = onImageConfirmation,
        onImageCaptured = onImageCaptured,
        onImageSaved = onImageSaved,
        onImageCaptureFailed = onImageCaptureFailed,
        onVideoConfirmation = onVideoConfirmation,
        onVideoCaptured = onVideoCaptured,
        onVideoSaved = onVideoSaved,
        onVideoCaptureFailed = onVideoCaptureFailed,
        onCameraOpened = onCameraOpened,
        onCameraClosed = onCameraClosed,
        onGesture = onGesture,
        onZoomChanged = onZoomChanged,
    )
}

@Deprecated(
    "Kept for binary compatibility. The overload with gestures and onGesture replaces it.",
    level = DeprecationLevel.HIDDEN,
)
@Suppress("DEPRECATION")
@RequiresPermission(Manifest.permission.CAMERA)
@Composable
fun Camera(
    modifier: Modifier = Modifier,
    quality: Quality = Quality.HIGH,
    flash: Flash = Flash.AUTO,
    lensFacing: LensFacing = LensFacing.BACK,
    pinchToZoom: Boolean = true,
    maxVideoDuration: Long? = null,
    maxVideoSize: Long? = null,
    imageConfirmationEnabled: Boolean = false,
    videoConfirmationEnabled: Boolean = false,
    matchPreviewAspectRatioEnabled: Boolean = true,
    zoomRatio: Float? = null,
    animateZoom: Boolean = false,
    exposureCompensation: Int = 0,
    torchEnabled: Boolean = false,
    colorSpace: ColorSpace = ColorSpace.SRGB,
    pictureFormat: PictureFormat = PictureFormat.JPEG,
    dynamicRange: DynamicRange = DynamicRange.SDR,
    extension: Extension = Extension.NONE,
    pictureQuality: Int = ICameraModule.DEFAULT_PICTURE_QUALITY,
    stabilizationEnabled: Boolean = false,
    lowLightBoostEnabled: Boolean = false,
    motionPhotoEnabled: Boolean = false,
    slowMotionFrameRate: Int = 0,
    shutterSoundEnabled: Boolean = true,
    @RawRes shutterSound: Int = 0,
    gridEnabled: Boolean = false,
    levelEnabled: Boolean = false,
    frameRenderer: FrameRenderer? = null,
    cameraTextureProvider: CameraTextureProvider? = null,
    controller: MutableState<CameraController?>,
    state: MutableState<CameraState?> = remember { mutableStateOf(null) },
    onShutter: () -> Unit = {},
    onImageConfirmation: () -> Unit = {},
    onImageCaptured: (file: File) -> Unit = {},
    onImageSaved: (uri: Uri) -> Unit = {},
    onImageCaptureFailed: () -> Unit = {},
    onVideoConfirmation: () -> Unit = {},
    onVideoCaptured: (file: File) -> Unit = {},
    onVideoSaved: (uri: Uri) -> Unit = {},
    onVideoCaptureFailed: () -> Unit = {},
    onCameraOpened: () -> Unit = {},
    onCameraClosed: () -> Unit = {},
    onZoomChanged: (ratio: Float) -> Unit = {},
) {
    Camera(
        modifier = modifier,
        quality = quality,
        flash = flash,
        lensFacing = lensFacing,
        pinchToZoom = pinchToZoom,
        gestures = emptySet(),
        maxVideoDuration = maxVideoDuration,
        maxVideoSize = maxVideoSize,
        imageConfirmationEnabled = imageConfirmationEnabled,
        videoConfirmationEnabled = videoConfirmationEnabled,
        matchPreviewAspectRatioEnabled = matchPreviewAspectRatioEnabled,
        zoomRatio = zoomRatio,
        animateZoom = animateZoom,
        exposureCompensation = exposureCompensation,
        torchEnabled = torchEnabled,
        colorSpace = colorSpace,
        pictureFormat = pictureFormat,
        dynamicRange = dynamicRange,
        extension = extension,
        pictureQuality = pictureQuality,
        stabilizationEnabled = stabilizationEnabled,
        lowLightBoostEnabled = lowLightBoostEnabled,
        motionPhotoEnabled = motionPhotoEnabled,
        slowMotionFrameRate = slowMotionFrameRate,
        shutterSoundEnabled = shutterSoundEnabled,
        shutterSound = shutterSound,
        frameRenderer = frameRenderer,
        cameraTextureProvider = cameraTextureProvider,
        gridEnabled = gridEnabled,
        levelEnabled = levelEnabled,
        controller = controller,
        state = state,
        onShutter = onShutter,
        onImageConfirmation = onImageConfirmation,
        onImageCaptured = onImageCaptured,
        onImageSaved = onImageSaved,
        onImageCaptureFailed = onImageCaptureFailed,
        onVideoConfirmation = onVideoConfirmation,
        onVideoCaptured = onVideoCaptured,
        onVideoSaved = onVideoSaved,
        onVideoCaptureFailed = onVideoCaptureFailed,
        onCameraOpened = onCameraOpened,
        onCameraClosed = onCameraClosed,
        onGesture = {},
        onZoomChanged = onZoomChanged,
    )
}

@Deprecated(
    "Kept for binary compatibility. The overload with gridEnabled and levelEnabled replaces it.",
    level = DeprecationLevel.HIDDEN,
)
@Suppress("DEPRECATION")
@RequiresPermission(Manifest.permission.CAMERA)
@Composable
fun Camera(
    modifier: Modifier = Modifier,
    quality: Quality = Quality.HIGH,
    flash: Flash = Flash.AUTO,
    lensFacing: LensFacing = LensFacing.BACK,
    pinchToZoom: Boolean = true,
    maxVideoDuration: Long? = null,
    maxVideoSize: Long? = null,
    imageConfirmationEnabled: Boolean = false,
    videoConfirmationEnabled: Boolean = false,
    matchPreviewAspectRatioEnabled: Boolean = true,
    zoomRatio: Float? = null,
    animateZoom: Boolean = false,
    exposureCompensation: Int = 0,
    torchEnabled: Boolean = false,
    colorSpace: ColorSpace = ColorSpace.SRGB,
    pictureFormat: PictureFormat = PictureFormat.JPEG,
    dynamicRange: DynamicRange = DynamicRange.SDR,
    extension: Extension = Extension.NONE,
    pictureQuality: Int = ICameraModule.DEFAULT_PICTURE_QUALITY,
    stabilizationEnabled: Boolean = false,
    lowLightBoostEnabled: Boolean = false,
    shutterSoundEnabled: Boolean = true,
    @RawRes shutterSound: Int = 0,
    frameRenderer: FrameRenderer? = null,
    cameraTextureProvider: CameraTextureProvider? = null,
    controller: MutableState<CameraController?>,
    state: MutableState<CameraState?> = remember { mutableStateOf(null) },
    onShutter: () -> Unit = {},
    onImageConfirmation: () -> Unit = {},
    onImageCaptured: (file: File) -> Unit = {},
    onImageSaved: (uri: Uri) -> Unit = {},
    onImageCaptureFailed: () -> Unit = {},
    onVideoConfirmation: () -> Unit = {},
    onVideoCaptured: (file: File) -> Unit = {},
    onVideoSaved: (uri: Uri) -> Unit = {},
    onVideoCaptureFailed: () -> Unit = {},
    onCameraOpened: () -> Unit = {},
    onCameraClosed: () -> Unit = {},
    onZoomChanged: (ratio: Float) -> Unit = {},
) {
    Camera(
        modifier = modifier,
        quality = quality,
        flash = flash,
        lensFacing = lensFacing,
        pinchToZoom = pinchToZoom,
        maxVideoDuration = maxVideoDuration,
        maxVideoSize = maxVideoSize,
        imageConfirmationEnabled = imageConfirmationEnabled,
        videoConfirmationEnabled = videoConfirmationEnabled,
        matchPreviewAspectRatioEnabled = matchPreviewAspectRatioEnabled,
        zoomRatio = zoomRatio,
        animateZoom = animateZoom,
        exposureCompensation = exposureCompensation,
        torchEnabled = torchEnabled,
        colorSpace = colorSpace,
        pictureFormat = pictureFormat,
        dynamicRange = dynamicRange,
        extension = extension,
        pictureQuality = pictureQuality,
        stabilizationEnabled = stabilizationEnabled,
        lowLightBoostEnabled = lowLightBoostEnabled,
        shutterSoundEnabled = shutterSoundEnabled,
        shutterSound = shutterSound,
        frameRenderer = frameRenderer,
        cameraTextureProvider = cameraTextureProvider,
        controller = controller,
        state = state,
        onShutter = onShutter,
        onImageConfirmation = onImageConfirmation,
        onImageCaptured = onImageCaptured,
        onImageSaved = onImageSaved,
        onImageCaptureFailed = onImageCaptureFailed,
        onVideoConfirmation = onVideoConfirmation,
        onVideoCaptured = onVideoCaptured,
        onVideoSaved = onVideoSaved,
        onVideoCaptureFailed = onVideoCaptureFailed,
        onCameraOpened = onCameraOpened,
        onCameraClosed = onCameraClosed,
        onZoomChanged = onZoomChanged,
    )
}

/**
 * The camera, zoomed by level rather than by ratio. Everything else is as for the overload that
 * takes zoomRatio.
 *
 * @param zoomLevel A position in the camera's zoom range, from 0 to 100 on a log scale, asserted
 *  again on every recomposition. Null leaves the zoom to the camera.
 */
@Deprecated("A level cannot land exactly on a lens. Pass zoomRatio, from " +
    "CameraState.minZoomRatio to maxZoomRatio, where each of CameraState.zoomPresets is exact.")
@Suppress("DEPRECATION")
@RequiresPermission(Manifest.permission.CAMERA)
@Composable
fun Camera(
    modifier: Modifier = Modifier,
    quality: Quality = Quality.HIGH,
    flash: Flash = Flash.AUTO,
    lensFacing: LensFacing = LensFacing.BACK,
    pinchToZoom: Boolean = true,
    maxVideoDuration: Long? = null,
    maxVideoSize: Long? = null,
    imageConfirmationEnabled: Boolean = false,
    videoConfirmationEnabled: Boolean = false,
    matchPreviewAspectRatioEnabled: Boolean = true,
    // No default, so that a call leaving the zoom out resolves to the overload above.
    zoomLevel: Int?,
    exposureCompensation: Int = 0,
    torchEnabled: Boolean = false,
    colorSpace: ColorSpace = ColorSpace.SRGB,
    pictureFormat: PictureFormat = PictureFormat.JPEG,
    dynamicRange: DynamicRange = DynamicRange.SDR,
    extension: Extension = Extension.NONE,
    pictureQuality: Int = ICameraModule.DEFAULT_PICTURE_QUALITY,
    stabilizationEnabled: Boolean = false,
    lowLightBoostEnabled: Boolean = false,
    shutterSoundEnabled: Boolean = true,
    @RawRes shutterSound: Int = 0,
    controller: MutableState<CameraController?>,
    state: MutableState<CameraState?> = remember { mutableStateOf(null) },
    onShutter: () -> Unit = {},
    onImageConfirmation: () -> Unit = {},
    onImageCaptured: (file: File) -> Unit = {},
    onImageSaved: (uri: Uri) -> Unit = {},
    onImageCaptureFailed: () -> Unit = {},
    onVideoConfirmation: () -> Unit = {},
    onVideoCaptured: (file: File) -> Unit = {},
    onVideoSaved: (uri: Uri) -> Unit = {},
    onVideoCaptureFailed: () -> Unit = {},
    onCameraOpened: () -> Unit = {},
    onCameraClosed: () -> Unit = {},
) {
    CameraImpl(
        modifier = modifier,
        quality = quality,
        flash = flash,
        lensFacing = lensFacing,
        pinchToZoom = pinchToZoom,
        gestures = emptySet(),
        maxVideoDuration = maxVideoDuration,
        maxVideoSize = maxVideoSize,
        imageConfirmationEnabled = imageConfirmationEnabled,
        videoConfirmationEnabled = videoConfirmationEnabled,
        matchPreviewAspectRatioEnabled = matchPreviewAspectRatioEnabled,
        applyZoom = { view -> if (zoomLevel != null) view.zoomLevel = zoomLevel },
        frameRenderer = null,
        cameraTextureProvider = null,
        exposureCompensation = exposureCompensation,
        torchEnabled = torchEnabled,
        colorSpace = colorSpace,
        pictureFormat = pictureFormat,
        dynamicRange = dynamicRange,
        photoMode = extension.toPhotoMode(),
        extension = extension,
        pictureQuality = pictureQuality,
        stabilizationEnabled = stabilizationEnabled,
        lowLightBoostEnabled = lowLightBoostEnabled,
        motionPhotoEnabled = false,
        timeLapseSpeed = 1,
        slowMotionFrameRate = 0,
        shutterSoundEnabled = shutterSoundEnabled,
        shutterSound = shutterSound,
        captureDelayMillis = 0,
        onCountdown = {},
        onCountdownCancelled = {},
        detections = 0,
        onSuggestions = {},
        onCreateSuggestionActions = null,
        onSuggestionActionClicked = { _, _ -> false },
        gridEnabled = false,
        levelEnabled = false,
        barcodeHighlightEnabled = false,
        controller = controller,
        state = state,
        onShutter = onShutter,
        onImageConfirmation = onImageConfirmation,
        onImageCaptured = onImageCaptured,
        onImageSaved = onImageSaved,
        onImageCaptureFailed = onImageCaptureFailed,
        onVideoConfirmation = onVideoConfirmation,
        onVideoCaptured = onVideoCaptured,
        onVideoSaved = onVideoSaved,
        onVideoCaptureFailed = onVideoCaptureFailed,
        onCameraOpened = onCameraOpened,
        onCameraClosed = onCameraClosed,
        onGesture = {},
        onZoomChanged = {},
    )
}

/**
 * Decides when [Camera]'s zoomRatio is pushed to the view.
 *
 * A caller keeping the zoom in state writes each ratio onZoomChanged reports back into it, so
 * every step of a pinch or an animation comes straight back in as zoomRatio. Pushed to the view,
 * that echo would stop the animation it came from. So a ratio is pushed only when it differs from
 * the one the previous update was given, which keeps an unrelated recomposition from undoing a
 * pinch, and from the one the view last reported, which is the echo.
 *
 * The previous update's ratio rather than the last one pushed: an echo is a change of request
 * too. After a pinch from a 3x preset to 1.5x is written back, tapping 3x again has to be pushed,
 * although 3x was the last ratio pushed.
 */
private class ZoomSync {
    /** The zoomRatio the previous update was given, pushed or not; null before the first. */
    private var lastGiven: Float? = null

    /** The ratio the view last reported. NaN, which equals nothing, until it reports one. */
    private var lastReported = Float.NaN

    /** Hears each ratio the view reports, before the caller does. */
    fun onReported(ratio: Float) {
        lastReported = ratio
    }

    /** Pushes zoomRatio to the view, unless it is no change or only the view's own report. */
    fun update(view: CameraView, zoomRatio: Float?, animate: Boolean) {
        val previous = lastGiven
        lastGiven = zoomRatio
        if (zoomRatio == null || zoomRatio == previous || zoomRatio == lastReported) {
            return
        }
        view.setZoomRatio(zoomRatio, animate)
    }
}

/**
 * Pushes [Camera]'s pictureFormat with no photo mode on where it has to be. A mode writes JPEGs,
 * so a new format is refused while one is on: it is set with the mode off, and the photoMode set
 * after it puts the mode back. Only a format the caller has just changed to, so one the camera
 * cannot write is not asked for again on every recomposition, turning the mode off and on.
 */
private class PictureFormatSync {
    /** The pictureFormat [Camera] was last given, or null before the first update. */
    private var last: PictureFormat? = null

    /** Pushes the format, with the mode off first if it is new and a mode is on. */
    fun update(view: CameraView, format: PictureFormat) {
        val changed = format != last
        last = format
        val wanted = format.toCameraView()
        if (changed && view.pictureFormat != wanted
            && view.photoMode != CameraView.PhotoMode.NONE) {
            view.photoMode = CameraView.PhotoMode.NONE
        }
        view.pictureFormat = wanted
    }
}

/**
 * Pushes [Camera]'s frameRenderer and cameraTextureProvider to the view when they change, rather
 * than on every recomposition. A background replacement or a face mask draws in the renderer's
 * place, and neither an unrelated recomposition nor a new renderer may undo it; once it ends,
 * [restore] puts the latest renderer back.
 */
private class FrameEffectSync {
    /** The frameRenderer [Camera] was last given, which the view starts out matching as null. */
    private var renderer: FrameRenderer? = null

    /** The cameraTextureProvider [Camera] was last given, null to begin with like the view's. */
    private var textureProvider: CameraTextureProvider? = null

    /** Pushes whichever of the two changed since the last update. */
    fun update(view: CameraView, renderer: FrameRenderer?, textureProvider: CameraTextureProvider?) {
        if (textureProvider !== this.textureProvider) {
            this.textureProvider = textureProvider
            view.cameraTextureProvider = textureProvider
        }
        if (renderer !== this.renderer) {
            this.renderer = renderer
            if (!view.isReplacingBackground && !view.isShowingFaceMask) {
                view.frameRenderer = renderer
            }
        }
    }

    /** Puts the last frameRenderer [Camera] was given back on the view. */
    fun restore(view: CameraView) {
        view.frameRenderer = renderer
    }
}

/**
 * The camera both [Camera] overloads show. They differ only in how they name the zoom, so each
 * passes its own [applyZoom], which pushes it onto the view along with the other attributes.
 */
@RequiresPermission(Manifest.permission.CAMERA)
@Composable
private fun CameraImpl(
    modifier: Modifier,
    quality: Quality,
    flash: Flash,
    lensFacing: LensFacing,
    pinchToZoom: Boolean,
    gestures: Set<Gesture>,
    maxVideoDuration: Long?,
    maxVideoSize: Long?,
    imageConfirmationEnabled: Boolean,
    videoConfirmationEnabled: Boolean,
    matchPreviewAspectRatioEnabled: Boolean,
    applyZoom: (CameraView) -> Unit,
    frameRenderer: FrameRenderer?,
    cameraTextureProvider: CameraTextureProvider?,
    exposureCompensation: Int,
    torchEnabled: Boolean,
    colorSpace: ColorSpace,
    pictureFormat: PictureFormat,
    dynamicRange: DynamicRange,
    photoMode: PhotoMode,
    // The deprecated extension the mode was named as, which runs only through the camera's own
    // processing, or null for a photo mode.
    @Suppress("DEPRECATION") extension: Extension?,
    pictureQuality: Int,
    stabilizationEnabled: Boolean,
    stabilizationMode: StabilizationMode? = null,
    noiseReduction: ProcessingLevel = ProcessingLevel.AUTO,
    sharpening: ProcessingLevel = ProcessingLevel.AUTO,
    lowLightBoostEnabled: Boolean,
    motionPhotoEnabled: Boolean,
    timeLapseSpeed: Int,
    slowMotionFrameRate: Int,
    shutterSoundEnabled: Boolean,
    @RawRes shutterSound: Int,
    captureDelayMillis: Long,
    aspectRatio: AspectRatio = AspectRatio.AUTO,
    onCountdown: (remainingMillis: Long) -> Unit,
    onCountdownCancelled: () -> Unit,
    @Suggestion.Kind detections: Int,
    onSuggestions: (suggestions: List<Suggestion>) -> Unit,
    onCreateSuggestionActions: ((suggestion: Suggestion, menu: Menu) -> Unit)?,
    onSuggestionActionClicked: (suggestion: Suggestion, item: MenuItem) -> Boolean,
    gridEnabled: Boolean,
    levelEnabled: Boolean,
    barcodeHighlightEnabled: Boolean,
    whiteBalance: WhiteBalance = WhiteBalance.AUTO,
    colorTemperature: Int? = null,
    colorTint: Int = 0,
    iso: Int = CameraView.ISO_AUTO,
    exposureTime: Duration? = null,
    audioInput: AudioDeviceInfo? = null,
    audioGain: Float = 0f,
    audioMuted: Boolean = false,
    windNoiseReductionEnabled: Boolean = false,
    @CameraView.Voice voice: Int = CameraView.VOICE_NONE,
    pitch: Float = 1f,
    audioProcessor: AudioProcessor? = null,
    @CameraView.MicrophoneDirection microphoneDirection: Int =
        CameraView.MICROPHONE_DIRECTION_CAMERA,
    onAudioLevel: ((peakDbfs: Float, rmsDbfs: Float) -> Unit)? = null,
    exposureLocked: Boolean = false,
    whiteBalanceLocked: Boolean = false,
    focusLocked: Boolean = false,
    metering: Metering = Metering.MATRIX,
    zebraEnabled: Boolean = false,
    zebraThreshold: Float = CameraSettings.DEFAULT_ZEBRA_THRESHOLD,
    zebraColor: Color = Color.Unspecified,
    falseColorEnabled: Boolean = false,
    onHistogram: ((histogram: Histogram) -> Unit)? = null,
    onWaveform: ((waveform: Waveform) -> Unit)? = null,
    videoFrameRate: Int = CameraView.VIDEO_FRAME_RATE_AUTO,
    videoCodec: VideoCodec = VideoCodec.AUTO,
    videoBitRate: Int = CameraView.VIDEO_BIT_RATE_AUTO,
    timecodeEnabled: Boolean = false,
    focusDistance: Float? = null,
    focusPeakingEnabled: Boolean = false,
    focusPeakingColor: Color = Color.Unspecified,
    lens: CameraLens? = null,
    locationTaggingEnabled: Boolean = true,
    controller: MutableState<CameraController?>,
    state: MutableState<CameraState?>,
    onShutter: () -> Unit,
    onImageConfirmation: () -> Unit,
    onImageCaptured: (file: File) -> Unit,
    onImageSaved: (uri: Uri) -> Unit,
    onImageCaptureFailed: () -> Unit,
    onVideoConfirmation: () -> Unit,
    onVideoCaptured: (file: File) -> Unit,
    onVideoSaved: (uri: Uri) -> Unit,
    onVideoCaptureFailed: () -> Unit,
    onCameraOpened: () -> Unit,
    onCameraClosed: () -> Unit,
    onPreviewStarted: () -> Unit = {},
    onCameraError: (error: CameraError) -> Unit = {},
    onGesture: (gesture: Gesture) -> Unit,
    onReadings: ((readings: CameraReadings) -> Unit)? = null,
    onZoomChanged: (ratio: Float) -> Unit,
) {
    // Grab system variables
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // The CameraView below is remembered for the life of the composition, so the listeners
    // installed on it capture whichever lambdas the first composition happened to pass. A caller
    // whose callbacks close over state would then keep being called with the stale ones. Track
    // the latest instead, so the listeners read them at the moment they fire.
    val currentOnShutter by rememberUpdatedState(onShutter)
    val currentOnImageConfirmation by rememberUpdatedState(onImageConfirmation)
    val currentOnImageCaptured by rememberUpdatedState(onImageCaptured)
    val currentOnImageSaved by rememberUpdatedState(onImageSaved)
    val currentOnImageCaptureFailed by rememberUpdatedState(onImageCaptureFailed)
    val currentOnVideoConfirmation by rememberUpdatedState(onVideoConfirmation)
    val currentOnVideoCaptured by rememberUpdatedState(onVideoCaptured)
    val currentOnVideoSaved by rememberUpdatedState(onVideoSaved)
    val currentOnVideoCaptureFailed by rememberUpdatedState(onVideoCaptureFailed)
    val currentOnCameraOpened by rememberUpdatedState(onCameraOpened)
    val currentOnCameraClosed by rememberUpdatedState(onCameraClosed)
    val currentOnPreviewStarted by rememberUpdatedState(onPreviewStarted)
    val currentOnCameraError by rememberUpdatedState(onCameraError)
    val currentOnZoomChanged by rememberUpdatedState(onZoomChanged)
    val currentOnCountdown by rememberUpdatedState(onCountdown)
    val currentOnCountdownCancelled by rememberUpdatedState(onCountdownCancelled)
    val currentOnGesture by rememberUpdatedState(onGesture)
    val currentOnReadings by rememberUpdatedState(onReadings)
    // One listener for the life of the view, so a recomposition doesn't make the camera start
    // and stop reporting.
    val readingsListener = remember {
        CameraView.OnCameraReadingsListener { readings -> currentOnReadings?.invoke(readings) }
    }
    val currentOnAudioLevel by rememberUpdatedState(onAudioLevel)
    val currentOnSuggestions by rememberUpdatedState(onSuggestions)
    val currentOnCreateSuggestionActions by rememberUpdatedState(onCreateSuggestionActions)
    val currentOnSuggestionActionClicked by rememberUpdatedState(onSuggestionActionClicked)
    val currentState by rememberUpdatedState(state)
    // Installed only while a callback is given, since a level listener is what makes a recording
    // measure its sound.
    val audioLevelListener = remember {
        CameraView.OnAudioLevelListener { peak, rms -> currentOnAudioLevel?.invoke(peak, rms) }
    }
    val currentOnHistogram by rememberUpdatedState(onHistogram)
    val currentOnWaveform by rememberUpdatedState(onWaveform)
    // Installed only while a callback is given, since a listener is what starts the counting.
    val histogramListener = remember {
        CameraView.OnHistogramListener { histogram -> currentOnHistogram?.invoke(histogram) }
    }
    val waveformListener = remember {
        CameraView.OnWaveformListener { waveform -> currentOnWaveform?.invoke(waveform) }
    }

    // Takes the camera as an argument rather than closing over it, because it is declared ahead of
    // the view so that the listeners installed on the view can publish through it.
    val publishState = { camera: CameraView ->
        currentState.value = if (camera.isOpen) camera.readCameraState() else null
    }

    // Counts cameras plugged in or out, which the controller's hasCamera reads.
    val camerasChanged = remember { mutableIntStateOf(0) }

    // Initialize and then cache our CameraView.
    val cameraView = remember {
        object : CameraView(context) {
            override fun onClose() {
                onSaveInstanceState()
                super.onClose()
            }
        }.apply {
            this.onFinishInflate()

            this.setOnImageCapturedListener(object : CameraView.OnImageCapturedListener {
                override fun onShutter() {
                    currentOnShutter()
                }

                override fun onImageConfirmation() {
                    currentOnImageConfirmation()
                }

                override fun onImageCaptured(file: File) {
                    currentOnImageCaptured(file)
                }

                override fun onImageSaved(uri: Uri) {
                    currentOnImageSaved(uri)
                }

                override fun onFailure() {
                    currentOnImageCaptureFailed()
                }
            })

            this.setOnCountdownListener(object : CameraView.OnCountdownListener {
                override fun onCountdown(remainingMillis: Long) {
                    currentOnCountdown(remainingMillis)
                }

                override fun onCountdownCancelled() {
                    currentOnCountdownCancelled()
                }
            })

            this.setOnVideoCapturedListener(object : CameraView.OnVideoCapturedListener {
                override fun onVideoConfirmation() {
                    currentOnVideoConfirmation()
                }

                override fun onVideoCaptured(file: File) {
                    // A recording also ends on its own, at the duration or size cap or in
                    // failure, so the state is republished on every way out rather than only
                    // where stopRecording was asked for.
                    publishState(this@apply)
                    currentOnVideoCaptured(file)
                }

                override fun onVideoSaved(uri: Uri) {
                    publishState(this@apply)
                    currentOnVideoSaved(uri)
                }

                override fun onFailure() {
                    publishState(this@apply)
                    currentOnVideoCaptureFailed()
                }
            })

            this.setOnCameraStateChangedListener(object : CameraView.OnCameraStateChangedListener {
                override fun onCameraOpened() {
                    publishState(this@apply)
                    currentOnCameraOpened()
                }

                override fun onCameraClosed() {
                    publishState(this@apply)
                    currentOnCameraClosed()
                }

                override fun onPreviewStarted() {
                    currentOnPreviewStarted()
                }

                override fun onCameraError(error: CameraError) {
                    publishState(this@apply)
                    currentOnCameraError(error)
                }

                override fun onCamerasChanged() {
                    // The view may have moved off a lens that went away.
                    publishState(this@apply)
                    camerasChanged.intValue++
                }
            })

            this.setOnZoomChangedListener { ratio -> currentOnZoomChanged(ratio) }
            this.setOnGestureListener { gesture -> currentOnGesture(gesture.toCompose()) }
        }
    }

    val frameEffects = remember { FrameEffectSync() }
    val pictureFormats = remember { PictureFormatSync() }

    // What detections notice goes to the latest onSuggestions, for as long as the view is shown.
    LaunchedEffect(cameraView) {
        cameraView.suggestionFlow().collect { suggestions -> currentOnSuggestions(suggestions) }
    }

    // The view draws actions for suggestions while there's a callback to offer them, which reads
    // the latest lambdas as each suggestion comes.
    val offersSuggestionActions = onCreateSuggestionActions != null
    DisposableEffect(cameraView, offersSuggestionActions) {
        cameraView.setSuggestionActionCallback(if (!offersSuggestionActions) null else
            object : CameraView.SuggestionActionCallback {
                override fun onCreateSuggestionActions(suggestion: Suggestion, menu: Menu) {
                    currentOnCreateSuggestionActions?.invoke(suggestion, menu)
                }

                override fun onSuggestionActionClicked(suggestion: Suggestion, item: MenuItem) =
                    currentOnSuggestionActionClicked(suggestion, item)
            })
        onDispose { cameraView.setSuggestionActionCallback(null) }
    }

    // Cache our camera controller.
    val cameraController = remember(cameraView) {
        CameraControllerImpl({ cameraView }, frameEffects, { publishState(cameraView) },
            camerasChanged)
    }
    DisposableEffect(cameraController) {
        controller.value = cameraController
        onDispose {}
    }

    // Monitor lifecycle states.
    DisposableEffect(lifecycleOwner) {
        // Listen to onStart/onStop
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    cameraView.open()
                }
                Lifecycle.Event.ON_STOP -> {
                    cameraView.close()
                }
                Lifecycle.Event.ON_DESTROY -> {
                    cameraView.close()
                }
                else -> { /* Do nothing for other events */ }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)

        // A rotation is the view's own to follow: it turns the preview without closing the camera,
        // and a recreated activity brings a new view with the same settings.

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)

            val sparseArray = SparseArray<Parcelable>()
            cameraView.saveHierarchyState(sparseArray)
            cameraView.close()
            if (controller.value === cameraController) {
                controller.value = null
            }
            currentState.value = null
            cameraView.setOnImageCapturedListener(null)
            cameraView.setOnVideoCapturedListener(null)
            cameraView.setOnCameraStateChangedListener(null)
            cameraView.setOnZoomChangedListener(null)
            cameraView.setOnGestureListener(null)
            cameraView.setOnAudioLevelListener(null)
            cameraView.setOnHistogramListener(null)
            cameraView.setOnWaveformListener(null)
        }
    }

    // Whether the last update handed the view a stabilization mode, which the switch then has to
    // clear when the mode goes back to null. A plain holder, so writing it recomposes nothing.
    val stabilizationModeHanded = remember { BooleanArray(1) }

    // Wrap our View in a Composable, and then keep it up to date on updates.
    AndroidView(factory = { _ -> cameraView }, update = { view ->
        // This runs again on every recomposition, every step of a pinch included, and some
        // backends rebuild the session for these even when given the value they hold. So each
        // reaches the view only when it differs from what the view has.
        if (view.quality != quality.toCameraView()) {
            view.quality = quality.toCameraView()
        }
        view.flash = flash.toCameraView()
        view.lensFacing = lensFacing.toCameraView()
        view.isPinchToZoomEnabled = pinchToZoom
        for (gesture in Gesture.entries) {
            view.setGestureEnabled(gesture.toCameraView(), gesture in gestures)
        }
        if (maxVideoDuration != null) {
            view.maxVideoDuration = maxVideoDuration
        } else {
            view.maxVideoDuration = CameraView.INDEFINITE_VIDEO_DURATION.toLong()
        }
        if (maxVideoSize != null) {
            view.maxVideoSize = maxVideoSize
        } else {
            view.maxVideoSize = CameraView.INDEFINITE_VIDEO_SIZE.toLong()
        }
        view.isImageConfirmationEnabled = imageConfirmationEnabled
        view.isVideoConfirmationEnabled = videoConfirmationEnabled
        if (view.isMatchPreviewAspectRatioEnabled != matchPreviewAspectRatioEnabled) {
            view.setMatchPreviewAspectRatio(matchPreviewAspectRatioEnabled)
        }
        applyZoom(view)
        view.exposureCompensation = exposureCompensation
        view.isTorchEnabled = torchEnabled
        view.colorSpace = colorSpace.toCameraView()
        pictureFormats.update(view, pictureFormat)
        if (view.dynamicRange != dynamicRange.toCameraView()) {
            view.dynamicRange = dynamicRange.toCameraView()
        }
        // The view leaves a mode it already has alone, so neither rebuilds the session for it.
        if (extension != null) {
            view.applyExtension(extension)
        } else {
            view.photoMode = photoMode.toCameraView()
        }
        view.pictureQuality = pictureQuality
        if (stabilizationMode != null) {
            // A mode picked wins over the switch, and turns it on or off itself.
            if (view.stabilizationMode != stabilizationMode.toCameraView()) {
                view.stabilizationMode = stabilizationMode.toCameraView()
            }
            stabilizationModeHanded[0] = true
        } else if (view.isStabilizationEnabled != stabilizationEnabled
            || stabilizationModeHanded[0]) {
            // The switch goes back to the best available, dropping a mode handed before.
            view.isStabilizationEnabled = stabilizationEnabled
            stabilizationModeHanded[0] = false
        }
        if (view.noiseReduction != noiseReduction.toCameraView()) {
            view.noiseReduction = noiseReduction.toCameraView()
        }
        if (view.sharpening != sharpening.toCameraView()) {
            view.sharpening = sharpening.toCameraView()
        }
        view.isLowLightBoostEnabled = lowLightBoostEnabled
        view.isMotionPhotoEnabled = motionPhotoEnabled
        view.timeLapseSpeed = timeLapseSpeed
        view.slowMotionFrameRate = slowMotionFrameRate
        view.isShutterSoundEnabled = shutterSoundEnabled
        view.shutterSound = shutterSound
        view.captureDelay = captureDelayMillis
        if (view.detections != detections) {
            view.setDetections(detections)
        }
        if (view.aspectRatio != aspectRatio.toCameraView()) {
            view.aspectRatio = aspectRatio.toCameraView()
        }
        view.isGridEnabled = gridEnabled
        view.isLevelEnabled = levelEnabled
        view.isBarcodeHighlightEnabled = barcodeHighlightEnabled
        if (view.whiteBalance != whiteBalance.toCameraView()) {
            view.whiteBalance = whiteBalance.toCameraView()
        }
        val kelvin = colorTemperature ?: CameraView.COLOR_TEMPERATURE_AUTO
        if (view.colorTemperature != kelvin) {
            view.colorTemperature = kelvin
        }
        if (view.colorTint != colorTint) {
            view.colorTint = colorTint
        }
        if (view.iso != iso) {
            view.iso = iso
        }
        val exposureNanos = exposureTime?.inWholeNanoseconds ?: CameraView.EXPOSURE_TIME_AUTO
        if (view.getExposureTime(TimeUnit.NANOSECONDS) != exposureNanos) {
            view.setExposureTime(exposureNanos, TimeUnit.NANOSECONDS)
        }
        view.setOnCameraReadingsListener(if (onReadings != null) readingsListener else null)
        if (Build.VERSION.SDK_INT >= 23) {
            view.audioInput = audioInput
        }
        view.audioGain = audioGain
        view.isAudioMuted = audioMuted
        view.isWindNoiseReductionEnabled = windNoiseReductionEnabled
        view.voice = voice
        view.pitch = pitch
        view.audioProcessor = audioProcessor
        view.microphoneDirection = microphoneDirection
        view.setOnAudioLevelListener(if (onAudioLevel != null) audioLevelListener else null)
        if (view.isExposureLocked != exposureLocked) {
            view.isExposureLocked = exposureLocked
        }
        if (view.isWhiteBalanceLocked != whiteBalanceLocked) {
            view.isWhiteBalanceLocked = whiteBalanceLocked
        }
        if (view.isFocusLocked != focusLocked) {
            view.isFocusLocked = focusLocked
        }
        if (view.metering != metering.toCameraView()) {
            view.metering = metering.toCameraView()
        }
        view.isZebraEnabled = zebraEnabled
        view.applyZebraThreshold(zebraThreshold)
        view.applyZebraColor(if (zebraColor.isSpecified) zebraColor.toArgb() else null)
        view.isFalseColorEnabled = falseColorEnabled
        view.setOnHistogramListener(if (onHistogram != null) histogramListener else null)
        view.setOnWaveformListener(if (onWaveform != null) waveformListener else null)
        view.videoFrameRate = videoFrameRate
        view.videoCodec = videoCodec.toCameraView()
        view.videoBitRate = videoBitRate
        view.isTimecodeEnabled = timecodeEnabled
        view.isLocationTaggingEnabled = locationTaggingEnabled
        val diopters = focusDistance ?: CameraView.FOCUS_DISTANCE_AUTO
        if (view.focusDistance != diopters) {
            view.focusDistance = diopters
        }
        view.isFocusPeakingEnabled = focusPeakingEnabled
        view.applyFocusPeakingColor(
            if (focusPeakingColor.isSpecified) focusPeakingColor.toArgb() else null)
        // Picking one reconfigures the camera, so only a change reaches the view.
        if (view.lens != lens) {
            view.lens = lens
        }
        frameEffects.update(view, frameRenderer, cameraTextureProvider)
        // What the camera can do depends on what it has just been asked for - a lens, a photo
        // mode and a zoom each change the answers - so the snapshot is taken after the settings
        // land.
        publishState(view)
    }, modifier = modifier)
}
