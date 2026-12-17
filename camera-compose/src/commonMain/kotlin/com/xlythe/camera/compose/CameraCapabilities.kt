package com.xlythe.camera.compose

/**
 * What an open camera can do in its active combination: the camera, the format it streams and
 * what else runs beside it. Opening another camera or format gives new capabilities, and so do
 * a permission changing and the system interrupting the camera.
 */
@ConsistentCopyVisibility
public data class CameraCapabilities internal constructor(
    /** Taking a picture. */
    public val photo: Capability<Unit>,
    /** Recording a video. */
    public val video: Capability<Unit>,
    /** Recording sound with a video, which needs a microphone and permission to use it. */
    public val audio: Capability<Unit>,
    /**
     * The zoom ratios the camera takes, on the scale its lenses' ratios are on: 1 is the main
     * lens, so a camera with an ultra-wide reaches below 1.
     */
    public val zoomRatio: Capability<SupportedRange>,
    /** The exposure compensation the camera takes, in EV: below 0 darkens, above 0 brightens. */
    public val exposureCompensation: Capability<SupportedRange>,
    /** Taking a picture while a recording runs, without stopping it. */
    public val snapshot: Capability<Unit> = Capability.NotImplemented,
    /** Pausing a recording and resuming it into the same file. */
    public val pause: Capability<Unit> = Capability.NotImplemented,
    /** Taking pictures in quick succession, as [CameraSession.takeBurst] does. */
    public val burst: Capability<Unit> = Capability.NotImplemented,
    /** Firing a flash for a picture, which [FlashMode.ON] and [FlashMode.AUTO] ask for. */
    public val flash: Capability<Unit> = Capability.NotImplemented,
    /** Focusing on a point of the frame, as [CameraSession.focusAt] asks. */
    public val focusPoint: Capability<Unit> = Capability.NotImplemented,
    /**
     * Setting the exposure for a point of the frame, which [CameraSession.focusAt] asks for too.
     * A fixed-focus camera can often meter where it can't focus.
     */
    public val meteringPoint: Capability<Unit> = Capability.NotImplemented,
    /** Holding the focus, as [CameraSession.setFocusLocked] does. */
    public val focusLock: Capability<Unit> = Capability.NotImplemented,
    /** Holding the exposure, as [CameraSession.setExposureLocked] does. */
    public val exposureLock: Capability<Unit> = Capability.NotImplemented,
    /** Lighting the flash as a torch, as [CameraSession.setTorchEnabled] does. */
    public val torch: Capability<Unit> = Capability.NotImplemented,
    /** Holding to one of the camera's [CameraInfo.lenses], as [CameraSession.setLens] does. */
    public val lensSelection: Capability<Unit> = Capability.NotImplemented,
    /**
     * Taking pictures in each [PhotoMode], as [CameraSession.setPhotoMode] turns one on. Every
     * mode is listed. While a mode is on, the camera takes pictures and nothing else, so
     * [video], [snapshot], [pause], [burst], [exposureBracket], [panorama], [flash], [torch],
     * [look], [overlays], [background], [motionPhoto], [iso], [exposureTime], [focusDistance],
     * [colorTemperature], [exposureCompensation] and [ar] are [Capability.Unavailable] for
     * [UnavailableReason.Combination].
     */
    public val photoModes: Map<PhotoMode, Capability<Unit>> = NO_PHOTO_MODES,
    /**
     * Grading the preview and the captures with a [Look], as [CameraSession.setLook] asks. Where
     * it's anything but supported, the camera's own colours show and are captured.
     */
    public val look: Capability<Unit> = Capability.NotImplemented,
    /**
     * Drawing [CameraOverlay]s over the preview and into the captures, as
     * [CameraSession.setOverlays] asks. Where it's anything but supported, neither shows them.
     */
    public val overlays: Capability<Unit> = Capability.NotImplemented,
    /**
     * Writing pictures in each [PictureFormat], as [CameraSession.setPictureFormat] picks one.
     * Every format is listed. While a look, overlays or a background are set, [PictureFormat.RAW]
     * and [PictureFormat.ULTRA_HDR] are [Capability.Unavailable] for
     * [UnavailableReason.Combination];
     * while the format is one of those two, so are [burst] and [snapshot]. While a photo mode is
     * on, pictures are JPEGs, and every other format is unavailable for the same reason.
     */
    public val pictureFormats: Map<PictureFormat, Capability<Unit>> = JPEG_ONLY,
    /**
     * The ISO sensitivities the camera exposes at, as [CameraSession.setIso] sets them. A UVC
     * webcam has no ISO, only a gain on no scale, so it's [Capability.Unsupported] there.
     */
    public val iso: Capability<SupportedRange> = Capability.NotImplemented,
    /**
     * How long the camera can expose each frame for, in seconds, as
     * [CameraSession.setExposureTime] sets it.
     */
    public val exposureTime: Capability<SupportedRange> = Capability.NotImplemented,
    /** Where the lens can be told to focus, as [CameraSession.setFocusDistance] sets it. */
    public val focusDistance: Capability<FocusDistances> = Capability.NotImplemented,
    /**
     * The colour temperatures of light, in kelvin, the camera can balance white for, as
     * [CameraSession.setColorTemperature] sets them.
     */
    public val colorTemperature: Capability<SupportedRange> = Capability.NotImplemented,
    /**
     * Taking an exposure bracket, as [CameraSession.takeExposureBracket] does: the steps it takes,
     * in EV from the exposure the camera meters, each held to this range. Unavailable for
     * [UnavailableReason.Combination] while a photo mode or motion photos are on.
     */
    public val exposureBracket: Capability<SupportedRange> = Capability.NotImplemented,
    /**
     * Taking each picture as a motion photo, as [CameraSession.setMotionPhoto] turns it on: a
     * JPEG with a short silent clip of the moments around it, in the shape Google's motion photos
     * take, which galleries play. While a look, overlays or a background are set, a photo mode
     * is on, or the format is anything but [PictureFormat.JPEG], it's [Capability.Unavailable] for
     * [UnavailableReason.Combination]; while motion photos are on, so are [burst],
     * [exposureBracket], [snapshot] and every format but JPEG.
     */
    public val motionPhoto: Capability<Unit> = Capability.NotImplemented,
    /**
     * Taking a panorama, as [CameraSession.startPanorama] does, from the frames the camera
     * streams. It's [Capability.Unavailable] for [UnavailableReason.Combination] while a photo
     * mode is on, and while a look, overlays or a background are set, which a panorama of the
     * camera's own frames wouldn't show.
     */
    public val panorama: Capability<Unit> = Capability.NotImplemented,
    /**
     * Drawing a [CameraBackground] behind the people the camera sees, as
     * [CameraSession.setBackground] asks. Where it's anything but supported, neither the preview
     * nor the captures show it. It's [Capability.Unsupported] where the platform can't tell
     * people from their background or can't draw frames, and [Capability.Unavailable] for
     * [UnavailableReason.ModelMissing] where the app hasn't the segmenter [PersonSegmenter]
     * names. On Android, the camera's frames go to the background or to analysis, not both, so
     * while [analyzeFrames] or a panorama runs there it's unavailable for
     * [UnavailableReason.Combination]; and while a photo mode is on, everywhere.
     */
    public val background: Capability<Unit> = Capability.NotImplemented,
    /**
     * Steadying the camera's frames in each [Stabilization], as [CameraSession.setStabilization]
     * picks one. Every kind is listed; [Stabilization.OFF] is supported wherever the camera can
     * steady at all.
     */
    public val stabilization: Map<Stabilization, Capability<Unit>> = NO_STABILIZATION,
    /**
     * Recording in each [DynamicRange], as [CameraSession.setDynamicRange] picks one. Every range
     * is listed; [DynamicRange.SDR] is supported wherever the camera records.
     */
    public val dynamicRanges: Map<DynamicRange, Capability<Unit>> = NO_DYNAMIC_RANGES,
    /**
     * The steady frame rates the camera records at, slowest first, such as 24, 30 and 60, as
     * [CameraSession.setVideoFrameRate] picks one.
     */
    public val videoFrameRates: Capability<List<Int>> = Capability.NotImplemented,
    /**
     * The frame rates the camera records slow motion at, slowest first, such as 120 and 240, as
     * [CameraSession.setSlowMotionFrameRate] picks one. Unavailable for
     * [UnavailableReason.Combination] where only another of the camera's formats runs them, and
     * on a platform that can't draw onto frames that fast, while a look, overlays or a background
     * are set.
     */
    public val slowMotionFrameRates: Capability<List<Int>> = Capability.NotImplemented,
    /**
     * Following the device through the room with the platform's AR, as [CameraSession.runAr]
     * does: [Capability.Unsupported] where the device can't, as on a camera that doesn't face
     * away from the user, a phone the AR runtime doesn't support, the desktop and the browser;
     * [Capability.Unavailable] for [UnavailableReason.RuntimeMissing] where the runtime isn't
     * installed, for [UnavailableReason.Pending] while the platform is still checking the device,
     * and for [UnavailableReason.Combination] while a photo mode is on. While AR runs, everything
     * else the camera can do is unavailable for [UnavailableReason.Combination].
     */
    public val ar: Capability<Unit> = Capability.NotImplemented,
    /**
     * Measuring how far away the scene is while AR runs, which [ArFrame.depth] then carries:
     * unsupported where the device can't, and otherwise as [ar] is.
     */
    public val arDepth: Capability<Unit> = Capability.NotImplemented,
    /**
     * The cameras that can stream beside this one, to be drawn into its frames as a
     * [RecordingInset], as [CameraSession.setRecordingInset] asks: those the device can run at
     * the same time as this one while it records. Unsupported where there's none, as on a device
     * that runs one camera at a time.
     */
    public val recordingInset: Capability<List<CameraId>> = Capability.NotImplemented,
)

/** The distances a lens can be told to focus at, from the farthest to the closest. */
@ConsistentCopyVisibility
public data class FocusDistances internal constructor(
    /**
     * The distances, from 0, the farthest, up to the closest. Where [calibrated], they're in
     * diopters, one over the distance in metres, so 0 is infinity and 10 is 10 cm; otherwise
     * they run from 0 to 1 in the lens's own positions, ordered but not in metres.
     */
    public val distances: SupportedRange,
    /** Whether [distances] are in diopters. */
    public val calibrated: Boolean,
)

/** Every photo mode, none of them implemented. */
internal val NO_PHOTO_MODES: Map<PhotoMode, Capability<Unit>> =
    PhotoMode.entries.associateWith { Capability.NotImplemented }

/**
 * Whether a camera can do something now, and if it can't, why not. Unsupported means the device
 * can't; a feature this platform's implementation doesn't have yet is [NotImplemented] instead,
 * so an app can tell a camera's limits from the library's.
 */
public sealed interface Capability<out T> {
    /** The camera can, within [value]. */
    @ConsistentCopyVisibility
    public data class Supported<out T> internal constructor(
        /** The values it can, such as a range, or [Unit] for a feature with none. */
        public val value: T,
    ) : Capability<T>

    /** The device can't, in any combination. */
    public data object Unsupported : Capability<Nothing>

    /**
     * The library doesn't do this on this platform yet. The device may well be able to; the
     * platform's issue in the capability matrix says when it will.
     */
    public data object NotImplemented : Capability<Nothing>

    /** The device can, but not now, for [reason]. */
    @ConsistentCopyVisibility
    public data class Unavailable internal constructor(
        /** What stands in the way, which says whether the app can do anything about it. */
        public val reason: UnavailableReason,
    ) : Capability<Nothing>
}

/** Why something the device can do isn't available now. */
public sealed interface UnavailableReason {
    /** It needs [permission], which stands at [status]. */
    @ConsistentCopyVisibility
    public data class PermissionRequired internal constructor(
        /** The permission it needs. */
        public val permission: Permission,
        /** Where that permission stands, which says whether asking for it can help. */
        public val status: PermissionStatus,
    ) : UnavailableReason

    /** The system has interrupted the camera, for [reason], and gives it back when that ends. */
    @ConsistentCopyVisibility
    public data class Interrupted internal constructor(
        /** Why the system took the camera. */
        public val reason: InterruptionReason,
    ) : UnavailableReason

    /**
     * Something else in the active combination rules it out, such as the format or a second
     * camera. Another combination may allow it.
     */
    public data object Combination : UnavailableReason

    /**
     * The camera hasn't said yet, as a phone can take a moment to say which photo modes its
     * maker's processing runs. The capability changes once it has.
     */
    public data object Pending : UnavailableReason

    /**
     * A detector's model, or a runtime that runs it on this machine, isn't in the app. The
     * detector's own documentation names what the app adds on each platform.
     */
    public data object ModelMissing : UnavailableReason

    /**
     * The platform's AR runtime isn't installed on a device it supports, as Google Play Services
     * for AR can be missing from an Android phone; installing it from the store makes AR
     * available.
     */
    public data object RuntimeMissing : UnavailableReason
}

/** A range of values a setting takes. */
@ConsistentCopyVisibility
public data class SupportedRange internal constructor(
    /** The lowest and highest values, both included. */
    public val range: ClosedFloatingPointRange<Float>,
    /** The step between the values taken, or 0 where any value in [range] is. */
    public val step: Float,
)

/** What [this] is while [reason] stands: unavailable where the device could do it, else as is. */
internal fun <T> Capability<T>.unavailableFor(reason: UnavailableReason): Capability<T> =
    if (this is Capability.Supported) Capability.Unavailable(reason) else this

/** These capabilities while [reason] stands, with everything the device could do unavailable. */
internal fun CameraCapabilities.unavailableFor(reason: UnavailableReason): CameraCapabilities =
    CameraCapabilities(
        photo = photo.unavailableFor(reason),
        video = video.unavailableFor(reason),
        audio = audio.unavailableFor(reason),
        zoomRatio = zoomRatio.unavailableFor(reason),
        exposureCompensation = exposureCompensation.unavailableFor(reason),
        snapshot = snapshot.unavailableFor(reason),
        pause = pause.unavailableFor(reason),
        burst = burst.unavailableFor(reason),
        flash = flash.unavailableFor(reason),
        focusPoint = focusPoint.unavailableFor(reason),
        meteringPoint = meteringPoint.unavailableFor(reason),
        focusLock = focusLock.unavailableFor(reason),
        exposureLock = exposureLock.unavailableFor(reason),
        torch = torch.unavailableFor(reason),
        lensSelection = lensSelection.unavailableFor(reason),
        photoModes = photoModes.mapValues { it.value.unavailableFor(reason) },
        look = look.unavailableFor(reason),
        overlays = overlays.unavailableFor(reason),
        pictureFormats = pictureFormats.mapValues { it.value.unavailableFor(reason) },
        iso = iso.unavailableFor(reason),
        exposureTime = exposureTime.unavailableFor(reason),
        focusDistance = focusDistance.unavailableFor(reason),
        colorTemperature = colorTemperature.unavailableFor(reason),
        exposureBracket = exposureBracket.unavailableFor(reason),
        motionPhoto = motionPhoto.unavailableFor(reason),
        panorama = panorama.unavailableFor(reason),
        background = background.unavailableFor(reason),
        stabilization = stabilization.mapValues { it.value.unavailableFor(reason) },
        dynamicRanges = dynamicRanges.mapValues { it.value.unavailableFor(reason) },
        videoFrameRates = videoFrameRates.unavailableFor(reason),
        slowMotionFrameRates = slowMotionFrameRates.unavailableFor(reason),
        ar = ar.unavailableFor(reason),
        arDepth = arDepth.unavailableFor(reason),
        recordingInset = recordingInset.unavailableFor(reason),
    )

/** These capabilities while AR runs, which rules out everything else the camera does. */
internal fun CameraCapabilities.inAr(): CameraCapabilities =
    unavailableFor(UnavailableReason.Combination).copy(ar = ar, arDepth = arDepth)

/**
 * These capabilities while a photo mode is on, which takes JPEGs and nothing else: video,
 * snapshot, pause, burst, exposure brackets, panoramas, flash, torch, the look, the overlays,
 * the background, motion photos, AR, the recording inset, every picture format but JPEG, and the
 * exposure, focus and white balance the app would set become unavailable for
 * [UnavailableReason.Combination].
 */
internal fun CameraCapabilities.inPhotoMode(): CameraCapabilities = copy(
    video = video.unavailableFor(UnavailableReason.Combination),
    panorama = panorama.unavailableFor(UnavailableReason.Combination),
    snapshot = snapshot.unavailableFor(UnavailableReason.Combination),
    pause = pause.unavailableFor(UnavailableReason.Combination),
    burst = burst.unavailableFor(UnavailableReason.Combination),
    flash = flash.unavailableFor(UnavailableReason.Combination),
    torch = torch.unavailableFor(UnavailableReason.Combination),
    look = look.unavailableFor(UnavailableReason.Combination),
    overlays = overlays.unavailableFor(UnavailableReason.Combination),
    background = background.unavailableFor(UnavailableReason.Combination),
    iso = iso.unavailableFor(UnavailableReason.Combination),
    exposureTime = exposureTime.unavailableFor(UnavailableReason.Combination),
    focusDistance = focusDistance.unavailableFor(UnavailableReason.Combination),
    colorTemperature = colorTemperature.unavailableFor(UnavailableReason.Combination),
    exposureCompensation = exposureCompensation.unavailableFor(UnavailableReason.Combination),
    exposureBracket = exposureBracket.unavailableFor(UnavailableReason.Combination),
    motionPhoto = motionPhoto.unavailableFor(UnavailableReason.Combination),
    ar = ar.unavailableFor(UnavailableReason.Combination),
    arDepth = arDepth.unavailableFor(UnavailableReason.Combination),
    recordingInset = recordingInset.unavailableFor(UnavailableReason.Combination),
    pictureFormats = pictureFormats.mapValues { (format, capability) ->
        if (format == PictureFormat.JPEG) {
            capability
        } else {
            capability.unavailableFor(UnavailableReason.Combination)
        }
    },
)

/**
 * Why [what], a detector, can't read where [availability] isn't [Capability.Supported]: the
 * message of the [IllegalStateException] its read throws.
 */
internal fun cantRunMessage(what: String, availability: Capability<*>): String =
    when (availability) {
        Capability.Unsupported -> "$what can't run on this device"
        Capability.NotImplemented -> "$what isn't implemented on this platform yet"
        else -> "$what can't run here: its model is missing"
    }
