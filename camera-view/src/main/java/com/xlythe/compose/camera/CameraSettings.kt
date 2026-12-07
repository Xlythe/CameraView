package com.xlythe.compose.camera

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.annotation.FloatRange
import androidx.annotation.IntRange
import androidx.annotation.RawRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.toArgb
import com.xlythe.view.camera.CameraLens
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.ICameraModule
import com.xlythe.view.camera.Suggestion
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * What [Camera] is asked to do, hoisted so the caller reads and changes it as state and it
 * survives a rotation and process death. A property that the older [Camera] overloads took as a
 * parameter has that parameter's meaning and default.
 *
 * The camera writes back what it changes itself: a pinch sets [zoomRatio], and
 * [CameraController.toggleCamera] sets [lensFacing]. So these stay the one source of truth, and a
 * recomposition never undoes a pinch or a lens switch.
 *
 * What the camera can do in answer is [CameraController.state], which is not saved: it comes from
 * the camera each time it opens.
 *
 * ```
 * val settings = rememberCameraSettings { lensFacing = LensFacing.FRONT }
 * Camera(settings = settings, controller = rememberCameraController())
 * IconButton(onClick = { settings.flash = Flash.ON }) { ... }
 * ```
 */
@Stable
class CameraSettings {
    /** The quality for image and video outputs. */
    var quality by mutableStateOf(Quality.HIGH)

    /** The active flash strategy. */
    var flash by mutableStateOf(Flash.AUTO)

    /**
     * Which camera, front, back or one plugged in, to use. [CameraController.toggleCamera]
     * switches between front and back.
     */
    var lensFacing by mutableStateOf(LensFacing.BACK)

    /** Whether the user can pinch the preview to zoom, which writes [zoomRatio]. */
    var pinchToZoom by mutableStateOf(true)

    /**
     * The gestures on the preview reported to [Camera]'s onGesture, none by default. Each that is
     * left out leaves the touches it would use to tap-to-focus and [pinchToZoom].
     */
    var gestures by mutableStateOf<Set<Gesture>>(emptySet())

    /** The longest a recording may run, in milliseconds, or null for no limit. */
    var maxVideoDuration by mutableStateOf<Long?>(null)

    /** The largest a recording may grow, in bytes, or null for no limit. */
    var maxVideoSize by mutableStateOf<Long?>(null)

    /** Whether a picture shows for confirmation before it is saved. */
    var imageConfirmationEnabled by mutableStateOf(false)

    /** Whether a video shows for confirmation before it is saved. */
    var videoConfirmationEnabled by mutableStateOf(false)

    /** Whether pictures and videos try to match the preview's aspect ratio. */
    var matchPreviewAspectRatioEnabled by mutableStateOf(true)

    /**
     * The shape pictures and recordings are taken in, apart from the preview's. [AspectRatio.AUTO]
     * leaves it to [matchPreviewAspectRatioEnabled]. See [CameraView.AspectRatio].
     */
    var aspectRatio by mutableStateOf(AspectRatio.AUTO)

    /**
     * The zoom in the camera's own terms, where 1 is the main lens, from
     * [CameraState.minZoomRatio] to [CameraState.maxZoomRatio], or null to leave it to the camera.
     * A pinch writes the ratio it reaches here.
     */
    var zoomRatio by mutableStateOf<Float?>(null)

    /** Whether a new [zoomRatio] eases over rather than jumping, as a zoom button's tap does. */
    var animateZoom by mutableStateOf(false)

    /**
     * How far auto-exposure is biased, as an index of [CameraState.exposureCompensationStep] EV,
     * from [CameraState.minExposureCompensation] to [CameraState.maxExposureCompensation].
     */
    var exposureCompensation by mutableIntStateOf(0)

    /** Whether the flash is lit as a steady light, on a camera with [CameraState.hasFlash]. */
    var torchEnabled by mutableStateOf(false)

    /** The range of colours pictures are recorded in. */
    var colorSpace by mutableStateOf(ColorSpace.SRGB)

    /** The file a picture is written as. */
    var pictureFormat by mutableStateOf(PictureFormat.JPEG)

    /** The dynamic range videos are recorded in. */
    var dynamicRange by mutableStateOf(DynamicRange.SDR)

    /**
     * A photo mode, such as night, on a camera that lists it in [CameraState.supportedPhotoModes]:
     * through the phone maker's own processing where the camera has it, and the library's where
     * it does not, as CameraView.setPhotoMode describes. While one is on, the camera shows a
     * preview and takes pictures and does nothing else: a recording fails, frame analysis,
     * barcode scanning, background replacement, face masks and sweeps are refused, a stream
     * throws, a burst takes nothing, the flash never fires, the torch, low-light boost and
     * stabilization stay off, [Camera]'s frameRenderer and cameraTextureProvider are kept but not
     * called, and pictures are JPEGs, but for the camera's own HDR with [PictureFormat.ULTRA_HDR]
     * where it writes it. A mode set while one of those is running is refused. A mode can take a
     * second or more to capture.
     */
    var photoMode by mutableStateOf(PhotoMode.NONE)

    /**
     * One of the phone maker's own photo modes, which runs only through the camera's own
     * processing: a camera without it takes ordinary pictures. A [photoMode] other than
     * [PhotoMode.NONE] takes its place.
     */
    @Deprecated("Use photoMode, where Extension.BOKEH is PhotoMode.BACKGROUND_BLUR and each " +
        "other value keeps its name, and which runs through the library's processing where the " +
        "camera has none.")
    @Suppress("DEPRECATION")
    var extension by mutableStateOf(Extension.NONE)

    /** How hard a still is compressed, from 1 to 100. */
    var pictureQuality by mutableIntStateOf(ICameraModule.DEFAULT_PICTURE_QUALITY)

    /** Whether the preview and video are steadied, on a camera that can. */
    var stabilizationEnabled by mutableStateOf(false)

    /**
     * One kind of stabilization picked over the best available, or null to follow
     * [stabilizationEnabled]. See [StabilizationMode] and
     * [CameraState.supportedStabilizationModes].
     */
    var stabilizationMode by mutableStateOf<StabilizationMode?>(null)

    /**
     * How much the camera reduces noise. See [ProcessingLevel] and
     * [CameraState.supportedNoiseReductions].
     */
    var noiseReduction by mutableStateOf(ProcessingLevel.AUTO)

    /**
     * How much the camera sharpens edges. See [ProcessingLevel] and
     * [CameraState.supportedSharpenings].
     */
    var sharpening by mutableStateOf(ProcessingLevel.AUTO)

    /** Whether the preview and recordings are brightened in the dark, on a camera that can. */
    var lowLightBoostEnabled by mutableStateOf(false)

    /** Whether each picture is a motion photo, on a camera that can take one. */
    var motionPhotoEnabled by mutableStateOf(false)

    /**
     * How many times faster than real time a recording plays back, where 1 records normally. Above
     * 1, a recording keeps one frame in that many and has no sound. A recording that is asked for a
     * [slowMotionFrameRate] as well fails.
     */
    @get:IntRange(from = 1)
    @setparam:IntRange(from = 1)
    var timeLapseSpeed by mutableIntStateOf(1)

    /**
     * How many frames a second a recording is taken at for slow motion, one of
     * [CameraState.supportedSlowMotionFrameRates], or 0 to record at normal speed.
     */
    @get:IntRange(from = 0)
    @setparam:IntRange(from = 0)
    var slowMotionFrameRate by mutableIntStateOf(0)

    /** Whether the platform's click and recording tones play, where the law does not require them. */
    var shutterSoundEnabled by mutableStateOf(true)

    /** A raw resource played in place of the platform's click, or 0 for the click. */
    @get:RawRes
    @setparam:RawRes
    var shutterSound by mutableIntStateOf(0)

    /**
     * How long every picture and recording waits, in milliseconds, counting down on screen as a
     * self-timer does, or 0 to take them at once. A tap on the preview,
     * [CameraController.cancelCapture], or the camera closing cancels the count.
     */
    @get:IntRange(from = 0)
    @setparam:IntRange(from = 0)
    var captureDelayMillis by mutableLongStateOf(0L)

    /** Whether a grid over the preview divides what the user sees of it into thirds. */
    var gridEnabled by mutableStateOf(false)

    /** Whether a level shows over the preview, for the horizon and for pointing straight down. */
    var levelEnabled by mutableStateOf(false)

    /**
     * Whether the codes [CameraController.enterBarcodeScanner] finds are highlighted, and the
     * chosen one lifted out of the scene until [CameraController.dismissBarcode] puts it back.
     */
    var barcodeHighlightEnabled by mutableStateOf(false)

    /**
     * The kind of light white is balanced for, one of [CameraState.supportedWhiteBalances], or
     * [WhiteBalance.AUTO] to leave it to the camera. [colorTemperature] takes its place while set.
     */
    var whiteBalance by mutableStateOf(WhiteBalance.AUTO)

    /**
     * The colour temperature of the light, in kelvin, from [CameraState.minColorTemperature] to
     * [CameraState.maxColorTemperature], or null to balance by [whiteBalance]. A camera without
     * [CameraState.isColorTemperatureSupported] ignores it.
     */
    var colorTemperature by mutableStateOf<Int?>(null)

    /**
     * How far [colorTemperature] is tinted, from -50, the greenest, to 50, the most magenta. 0 is
     * none.
     */
    @get:IntRange(from = -50, to = 50)
    @setparam:IntRange(from = -50, to = 50)
    var colorTint by mutableIntStateOf(0)

    /**
     * The ISO to expose at, from [CameraState.minIso] to [CameraState.maxIso], or 0 to leave it to
     * the camera. With only one of this and [exposureTime] set, the other is worked out to keep
     * the light the camera last metered. A camera without [CameraState.isManualExposureSupported]
     * ignores it.
     */
    @get:IntRange(from = 0)
    @setparam:IntRange(from = 0)
    var iso by mutableIntStateOf(CameraView.ISO_AUTO)

    /**
     * How long each frame is exposed, from [CameraState.minExposureTime] to
     * [CameraState.maxExposureTime], or null to leave it to the camera. The preview and
     * recordings hold their frames to a fraction of a second, and a picture takes all of it.
     */
    var exposureTime by mutableStateOf<Duration?>(null)

    /**
     * The sound input recordings and streams are made from, one of [CameraState.audioInputs], or
     * null for the microphone the camera chooses. Read as each recording and stream starts. It is
     * saved by its id, which finds it again after a rotation while it stays connected.
     */
    var audioInput by mutableStateOf<AudioDeviceInfo?>(null)

    /**
     * The level recordings and streams are made at, in dB from -60 to 30; 0 records the sound as
     * the microphone gives it. Gain, [audioMuted], [windNoiseReductionEnabled] and an onAudioLevel
     * callback each reach a stream already running, and a recording if one of them was in use as
     * it started.
     */
    @get:FloatRange(from = -60.0, to = 30.0)
    @setparam:FloatRange(from = -60.0, to = 30.0)
    var audioGain by mutableFloatStateOf(0f)

    /** Whether recordings and streams are silenced, keeping their sound. */
    var audioMuted by mutableStateOf(false)

    /**
     * Whether the rumble wind makes on the microphone is cut, on a camera with
     * [CameraState.isWindNoiseReductionSupported].
     */
    var windNoiseReductionEnabled by mutableStateOf(false)

    /**
     * The voice the camera's microphone feeds: [CameraView.VOICE_NONE] for the voice as spoken,
     * or a robot, an echo or a phone line, the same voices a video export gives. Read as each
     * recording and each stream from [CameraController.stream] starts.
     */
    @get:CameraView.Voice
    @setparam:CameraView.Voice
    var voice by mutableIntStateOf(CameraView.VOICE_NONE)

    /**
     * The pitch of the voice the camera's microphone feeds, from [CameraView.MIN_PITCH] to
     * [CameraView.MAX_PITCH]: 2 is an octave up, 0.5 an octave down, 1 the voice as spoken.
     * [voice] is applied to the pitched sound. Read as each recording and each stream starts.
     */
    @get:FloatRange(from = 0.5, to = 2.0)
    @setparam:FloatRange(from = 0.5, to = 2.0)
    var pitch by mutableFloatStateOf(1f)

    /**
     * Which way the microphone listens for recordings and streams:
     * [CameraView.MICROPHONE_DIRECTION_CAMERA] the way the camera faces, or towards or away from
     * the user, on a camera with [CameraState.isMicrophoneDirectionSupported]. Read as each
     * recording and stream starts.
     */
    @get:CameraView.MicrophoneDirection
    @setparam:CameraView.MicrophoneDirection
    var microphoneDirection by mutableIntStateOf(CameraView.MICROPHONE_DIRECTION_CAMERA)

    /** The id of the input saved with the settings, found again once a camera shows them. */
    private var restoredAudioInputId: Int? = null

    /** Finds the input the settings were saved with among those connected, once. */
    internal fun restoreAudioInput(context: Context) {
        val id = restoredAudioInputId ?: return
        if (Build.VERSION.SDK_INT < 23) {
            return
        }
        restoredAudioInputId = null
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        audioInput = audio.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == id }
    }

    /**
     * Whether auto-exposure holds where it has settled, on a camera with
     * [CameraState.isExposureLockSupported]. Exposure compensation still shifts a held exposure.
     */
    var exposureLocked by mutableStateOf(false)

    /**
     * Whether auto white balance holds where it has settled, on a camera with
     * [CameraState.isWhiteBalanceLockSupported].
     */
    var whiteBalanceLocked by mutableStateOf(false)

    /** Whether focus holds where it is, or on the last place focused on. */
    var focusLocked by mutableStateOf(false)

    /** How the scene is metered for exposure, one of [CameraState.supportedMetering]. */
    var metering by mutableStateOf(Metering.MATRIX)

    /**
     * Whether zebra stripes mark the parts of the preview at or above [zebraThreshold]. They
     * never reach a picture or a recording.
     */
    var zebraEnabled by mutableStateOf(false)

    /**
     * Where zebra stripes start, as a fraction of white from 0 to 1: 0.95, the default, marks
     * highlights about to clip, and 0.7 marks where skin sits.
     */
    @get:FloatRange(from = 0.0, to = 1.0)
    @setparam:FloatRange(from = 0.0, to = 1.0)
    var zebraThreshold by mutableFloatStateOf(DEFAULT_ZEBRA_THRESHOLD)

    /**
     * The colour of the zebra stripes, or [Color.Unspecified] for the theme's `colorAccent`, or
     * the `zebraColor` the view's style names.
     */
    var zebraColor by mutableStateOf(Color.Unspecified)

    /**
     * Whether the preview shows in false colour: grey, with the levels pros expose by in the
     * usual scale's colours. It never reaches a picture or a recording.
     */
    var falseColorEnabled by mutableStateOf(false)

    /**
     * The steady frame rate recordings are taken at, one of
     * [CameraState.supportedVideoFrameRates], or [CameraView.VIDEO_FRAME_RATE_AUTO] for the
     * camera's own. A slow-motion recording takes its own rate instead.
     */
    @get:IntRange(from = 0)
    @setparam:IntRange(from = 0)
    var videoFrameRate by mutableIntStateOf(CameraView.VIDEO_FRAME_RATE_AUTO)

    /** The codec recordings are encoded with, one of [CameraState.supportedVideoCodecs]. */
    var videoCodec by mutableStateOf(VideoCodec.AUTO)

    /**
     * The bit rate recordings are encoded at, in bits a second, held to the encoder's range, or
     * [CameraView.VIDEO_BIT_RATE_AUTO] for the camera's own.
     */
    @get:IntRange(from = 0)
    @setparam:IntRange(from = 0)
    var videoBitRate by mutableIntStateOf(CameraView.VIDEO_BIT_RATE_AUTO)

    /**
     * Whether each recording carries a timecode, the time of day of its first frame, which
     * editors show as the clip's start.
     */
    var timecodeEnabled by mutableStateOf(false)

    /**
     * Where the lens focuses, in diopters (one over the distance in metres), from 0, infinity, to
     * [CameraState.minimumFocusDistance], the closest; or null to leave focus to autofocus. A
     * camera without [CameraState.isManualFocusSupported] ignores it.
     */
    var focusDistance by mutableStateOf<Float?>(null)

    /** Whether the edges in focus are marked over the preview, on any camera. */
    var focusPeakingEnabled by mutableStateOf(false)

    /**
     * The colour focus peaking marks edges in, or [Color.Unspecified] for the theme's
     * `colorAccent`, or the `focusPeakingColor` the view's style names.
     */
    var focusPeakingColor by mutableStateOf(Color.Unspecified)

    /**
     * The lens every stream comes from, one of [CameraState.lenses], or null for the camera to
     * switch lenses as it zooms. See [CameraView.setLens].
     */
    var lens by mutableStateOf<CameraLens?>(null)

    /**
     * What the camera notices while a shot is framed, for [Camera]'s onSuggestions: any of
     * [Suggestion.BARCODE], [Suggestion.DOCUMENT] and [Suggestion.TEXT], or 0 for nothing. See
     * [CameraView.setDetections].
     */
    @get:Suggestion.Kind
    @setparam:Suggestion.Kind
    var detections by mutableIntStateOf(0)

    /**
     * Whether pictures and recordings are tagged with where they were taken, which the camera
     * does only while the app holds a location permission. See
     * [CameraView.setLocationTaggingEnabled].
     */
    var locationTaggingEnabled by mutableStateOf(true)

    companion object {
        /** Where zebra stripes start unless [zebraThreshold] says otherwise. */
        const val DEFAULT_ZEBRA_THRESHOLD = 0.95f

        /**
         * Saves every setting, so [rememberCameraSettings] brings them back after a rotation or
         * process death. Enums are saved by name, which outlasts a change in their order.
         */
        @Suppress("DEPRECATION")
        val Saver: Saver<CameraSettings, *> = listSaver(
            save = {
                listOf(
                    it.quality.name, it.flash.name, it.lensFacing.name, it.pinchToZoom,
                    it.maxVideoDuration, it.maxVideoSize, it.imageConfirmationEnabled,
                    it.videoConfirmationEnabled, it.matchPreviewAspectRatioEnabled, it.zoomRatio,
                    it.animateZoom, it.exposureCompensation, it.torchEnabled, it.colorSpace.name,
                    it.pictureFormat.name, it.dynamicRange.name, it.extension.name,
                    it.pictureQuality, it.stabilizationEnabled, it.lowLightBoostEnabled,
                    it.motionPhotoEnabled, it.shutterSoundEnabled, it.shutterSound,
                    it.slowMotionFrameRate, it.gridEnabled, it.levelEnabled,
                    ArrayList(it.gestures.map { gesture -> gesture.name }),
                    it.captureDelayMillis,
                    it.timeLapseSpeed,
                    it.barcodeHighlightEnabled,
                    it.whiteBalance.name, it.colorTemperature, it.colorTint,
                    it.iso, it.exposureTime?.inWholeNanoseconds,
                    if (Build.VERSION.SDK_INT >= 23) it.audioInput?.id else null, it.audioGain,
                    it.audioMuted, it.windNoiseReductionEnabled,
                    it.stabilizationMode?.name,
                    it.noiseReduction.name,
                    it.sharpening.name,
                    it.exposureLocked, it.whiteBalanceLocked, it.focusLocked, it.metering.name,
                    it.zebraEnabled, it.zebraThreshold,
                    if (it.zebraColor.isSpecified) it.zebraColor.toArgb() else null,
                    it.falseColorEnabled,
                    it.videoFrameRate, it.videoCodec.name, it.videoBitRate, it.timecodeEnabled,
                    it.aspectRatio.name,
                    it.photoMode.name,
                    it.focusDistance, it.focusPeakingEnabled,
                    if (it.focusPeakingColor.isSpecified) it.focusPeakingColor.toArgb() else null,
                    it.voice, it.pitch,
                    it.lens,
                    it.detections,
                    it.microphoneDirection,
                    it.locationTaggingEnabled,
                )
            },
            restore = { saved ->
                CameraSettings().apply {
                    quality = Quality.valueOf(saved[0] as String)
                    flash = Flash.valueOf(saved[1] as String)
                    lensFacing = LensFacing.valueOf(saved[2] as String)
                    pinchToZoom = saved[3] as Boolean
                    maxVideoDuration = saved[4] as Long?
                    maxVideoSize = saved[5] as Long?
                    imageConfirmationEnabled = saved[6] as Boolean
                    videoConfirmationEnabled = saved[7] as Boolean
                    matchPreviewAspectRatioEnabled = saved[8] as Boolean
                    zoomRatio = saved[9] as Float?
                    animateZoom = saved[10] as Boolean
                    exposureCompensation = saved[11] as Int
                    torchEnabled = saved[12] as Boolean
                    colorSpace = ColorSpace.valueOf(saved[13] as String)
                    pictureFormat = PictureFormat.valueOf(saved[14] as String)
                    dynamicRange = DynamicRange.valueOf(saved[15] as String)
                    extension = Extension.valueOf(saved[16] as String)
                    pictureQuality = saved[17] as Int
                    stabilizationEnabled = saved[18] as Boolean
                    lowLightBoostEnabled = saved[19] as Boolean
                    motionPhotoEnabled = saved[20] as Boolean
                    shutterSoundEnabled = saved[21] as Boolean
                    shutterSound = saved[22] as Int
                    slowMotionFrameRate = saved[23] as Int
                    gridEnabled = saved[24] as Boolean
                    levelEnabled = saved[25] as Boolean
                    gestures = (saved[26] as List<*>)
                        .mapTo(mutableSetOf()) { name -> Gesture.valueOf(name as String) }
                    captureDelayMillis = saved[27] as Long
                    timeLapseSpeed = saved[28] as Int
                    barcodeHighlightEnabled = saved[29] as Boolean
                    whiteBalance = WhiteBalance.valueOf(saved[30] as String)
                    colorTemperature = saved[31] as Int?
                    colorTint = saved[32] as Int
                    iso = saved[33] as Int
                    exposureTime = (saved[34] as Long?)?.nanoseconds
                    restoredAudioInputId = saved[35] as Int?
                    audioGain = saved[36] as Float
                    audioMuted = saved[37] as Boolean
                    windNoiseReductionEnabled = saved[38] as Boolean
                    stabilizationMode = (saved[39] as String?)?.let { StabilizationMode.valueOf(it) }
                    noiseReduction = ProcessingLevel.valueOf(saved[40] as String)
                    sharpening = ProcessingLevel.valueOf(saved[41] as String)
                    exposureLocked = saved[42] as Boolean
                    whiteBalanceLocked = saved[43] as Boolean
                    focusLocked = saved[44] as Boolean
                    metering = Metering.valueOf(saved[45] as String)
                    zebraEnabled = saved[46] as Boolean
                    zebraThreshold = saved[47] as Float
                    zebraColor = (saved[48] as Int?)?.let { Color(it) } ?: Color.Unspecified
                    falseColorEnabled = saved[49] as Boolean
                    videoFrameRate = saved[50] as Int
                    videoCodec = VideoCodec.valueOf(saved[51] as String)
                    videoBitRate = saved[52] as Int
                    timecodeEnabled = saved[53] as Boolean
                    aspectRatio = AspectRatio.valueOf(saved[54] as String)
                    photoMode = PhotoMode.valueOf(saved[55] as String)
                    focusDistance = saved[56] as Float?
                    focusPeakingEnabled = saved[57] as Boolean
                    focusPeakingColor = (saved[58] as Int?)?.let { Color(it) } ?: Color.Unspecified
                    voice = saved[59] as Int
                    pitch = saved[60] as Float
                    lens = saved[61] as CameraLens?
                    detections = saved[62] as Int
                    microphoneDirection = saved[63] as Int
                    locationTaggingEnabled = saved[64] as Boolean
                }
            },
        )
    }
}

/**
 * Remembers [CameraSettings] across recompositions, rotations and process death. [init] sets the
 * first values, and runs only when the settings are made, not when they are restored.
 */
@Composable
fun rememberCameraSettings(init: CameraSettings.() -> Unit = {}): CameraSettings =
    rememberSaveable(saver = CameraSettings.Saver) { CameraSettings().apply(init) }
