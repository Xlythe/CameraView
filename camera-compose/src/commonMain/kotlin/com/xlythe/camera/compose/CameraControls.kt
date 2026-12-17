package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset

/**
 * What the open camera's controls are set to, as [CameraSession.controls] reports them. A camera
 * opens at these defaults, and each changes only through the session's own setters.
 */
@ConsistentCopyVisibility
public data class CameraControls internal constructor(
    /**
     * The zoom ratio, on the scale [CameraCapabilities.zoomRatio] is on: 1 is the main lens. Held
     * at [lens]'s ratio while one is held.
     */
    public val zoomRatio: Float = 1f,
    /** The exposure compensation, in EV: below 0 darkens, above 0 brightens. */
    public val exposureCompensation: Float = 0f,
    /** Whether the flash is lit as a torch. */
    public val torchEnabled: Boolean = false,
    /** Whether the focus is held where it is, as [CameraSession.setFocusLocked] holds it. */
    public val focusLocked: Boolean = false,
    /** Whether the exposure is held where it is, as [CameraSession.setExposureLocked] holds it. */
    public val exposureLocked: Boolean = false,
    /**
     * The lens the camera holds to, one of its [CameraInfo.lenses], or null where it switches
     * between them as it zooms.
     */
    public val lens: CameraLens? = null,
    /** What pictures are written as. */
    public val pictureFormat: PictureFormat = PictureFormat.JPEG,
    /** The ISO the camera exposes at, or null where it chooses its own. */
    public val iso: Float? = null,
    /** How long the camera exposes each frame for, in seconds, or null where it chooses. */
    public val exposureTime: Float? = null,
    /**
     * Where the lens focuses, on the scale of [CameraCapabilities.focusDistance], or null where
     * the camera focuses itself.
     */
    public val focusDistance: Float? = null,
    /**
     * The colour temperature, in kelvin, of the light white is balanced for, or null where the
     * camera balances white itself.
     */
    public val colorTemperature: Float? = null,
    /** The photo mode pictures are taken in, or null for the camera's ordinary pictures. */
    public val photoMode: PhotoMode? = null,
    /** Whether each picture is a motion photo, with a clip of the moments around it. */
    public val motionPhoto: Boolean = false,
    /** How the camera steadies its frames, or null where it does as it does by default. */
    public val stabilization: Stabilization? = null,
    /** The dynamic range recordings are taken in. */
    public val dynamicRange: DynamicRange = DynamicRange.SDR,
    /** The steady frame rate recordings are taken at, or null for the camera's own. */
    public val videoFrameRate: Int? = null,
    /**
     * The frame rate recordings are taken at to play back in slow motion, or null for recordings
     * that play back as they happened.
     */
    public val slowMotionFrameRate: Int? = null,
)

/** A control that failed, for [failure]. */
public class ControlException internal constructor(
    /** What went wrong. */
    public val failure: ControlFailure,
    cause: Throwable? = null,
) : Exception(failure.toString(), cause)

/**
 * Why a control failed. The first three say why the camera can't do it, as its [Capability]
 * does: an app that checks [CameraSessionState.Open.capabilities] first sees them only where
 * something changed in between.
 */
public sealed interface ControlFailure {
    /** The camera can't, in any combination. */
    public data object Unsupported : ControlFailure

    /** The library doesn't do this on this platform yet, though the camera may well be able to. */
    public data object NotImplemented : ControlFailure

    /**
     * The camera can, but not now, for [reason]: the system interrupting it, or something else
     * in its combination, as a held lens rules out zooming.
     */
    @ConsistentCopyVisibility
    public data class Unavailable internal constructor(
        /** What stands in the way, which says whether the app can do anything about it. */
        public val reason: UnavailableReason,
    ) : ControlFailure

    /**
     * No camera was open, or it closed while the control was being set, taking whatever it was
     * set to with it.
     */
    public data object CameraClosed : ControlFailure
}

/** Why [key] can't be set, as this map of a capability for each says, or null where it can. */
internal fun <K> Map<K, Capability<Unit>>.failureFor(key: K): ControlFailure? =
    (this[key] ?: Capability.NotImplemented).controlFailure()

/** Why [value] can't be set, as this capability's list of values says, or null where it can. */
internal fun <T> Capability<List<T>>.failureFor(value: T): ControlFailure? =
    controlFailure() ?: if (value in (this as Capability.Supported).value) {
        null
    } else {
        ControlFailure.Unsupported
    }

/** What a capability that isn't [Capability.Supported] means for a control that needs it. */
internal fun Capability<*>.controlFailure(): ControlFailure? = when (this) {
    is Capability.Supported -> null
    Capability.Unsupported -> ControlFailure.Unsupported
    Capability.NotImplemented -> ControlFailure.NotImplemented
    is Capability.Unavailable -> ControlFailure.Unavailable(reason)
}

/**
 * The open camera's controls, which each platform implements and [CameraSession] drives. The
 * session checks the camera's [CameraCapabilities] first and keeps every value within them, and
 * reports what each is set to; the platform only sets them.
 *
 * Each returns once the platform has the setting, which the camera applies within a frame or
 * two, and throws [ControlException] where it can't, such as [ControlFailure.CameraClosed] for a
 * camera that closed meanwhile. A camera opens at the defaults [CameraControls] lists, whatever
 * an earlier camera was set to.
 */
internal interface CameraControl {
    /**
     * Zooms to [ratio], within [CameraCapabilities.zoomRatio]'s range, and returns the ratio the
     * camera zoomed to: the nearest it has, where it zooms in steps of its own.
     */
    suspend fun setZoomRatio(ratio: Float): Float

    /** Shifts the exposure by [ev], within [CameraCapabilities.exposureCompensation]. */
    suspend fun setExposureCompensation(ev: Float)

    /**
     * Focuses on [framePoint], in the frame coordinates [ViewfinderScope] uses, where the camera
     * can focus on a point, and meters there where it can meter at one. Returns whether the
     * camera reported that its focus converged there: false where it finished without, where
     * a later call replaced it first, or where it only meters.
     */
    suspend fun focusAt(framePoint: Offset): Boolean

    /** Lights the flash as a torch, or puts it out. */
    suspend fun setTorchEnabled(enabled: Boolean)

    /** Holds the focus where it is, or lets it follow the scene again. */
    suspend fun setFocusLocked(locked: Boolean)

    /** Holds the exposure where it is, or lets it follow the scene again. */
    suspend fun setExposureLocked(locked: Boolean)

    /**
     * Holds to [lens], one of the camera's [CameraInfo.lenses], at its zoom ratio, or with null
     * lets the camera switch lenses as it zooms again.
     */
    suspend fun setLens(lens: CameraLens?)

    /**
     * Exposes at [iso] and for [exposureTime] seconds, each within its capability, or with null
     * for the camera to choose. With one of them null, the camera works it out once, to keep the
     * exposure its metering last chose, and holds it; with both null, it exposes by itself again.
     * Returns the ISO and time the camera took, null for one it chooses.
     */
    suspend fun setManualExposure(iso: Float?, exposureTime: Float?): ManualExposure =
        throw ControlException(ControlFailure.NotImplemented)

    /**
     * Focuses the lens at [distance], on the scale of [CameraCapabilities.focusDistance], or with
     * null lets it focus itself again, and returns where it focused.
     */
    suspend fun setFocusDistance(distance: Float?): Float? =
        throw ControlException(ControlFailure.NotImplemented)

    /**
     * Balances white for light of [kelvin], within [CameraCapabilities.colorTemperature], or with
     * null lets the camera balance it again, and returns the temperature it took.
     */
    suspend fun setColorTemperature(kelvin: Float?): Float? =
        throw ControlException(ControlFailure.NotImplemented)

    /**
     * Takes pictures in [mode], one [CameraCapabilities.photoModes] supports, or with null takes
     * ordinary ones again. A platform whose own processing runs a mode, as Android's does, turns
     * it on in the camera; the rest leave it to the session, which processes pictures itself
     * with the camera's [PictureProcessing]. Never called with a mode while a recording or burst
     * runs, nor while the torch is lit.
     */
    suspend fun setPhotoMode(mode: PhotoMode?) {}

    /**
     * Makes each picture from now on a motion photo, or with false a still alone, as
     * [CameraCapabilities.motionPhoto] allows. The camera keeps the moments before each shutter
     * while it's on, so it may reconfigure.
     */
    suspend fun setMotionPhoto(enabled: Boolean) {
        if (enabled) throw ControlException(ControlFailure.NotImplemented)
    }

    /**
     * Steadies the frames as [mode] does, one [CameraCapabilities.stabilization] supports, or with
     * null as the camera does by default. Never called while a recording runs. A platform whose
     * cameras can't steady takes null and [Stabilization.OFF] as they are.
     */
    suspend fun setStabilization(mode: Stabilization?) {
        if (mode != null && mode != Stabilization.OFF) {
            throw ControlException(ControlFailure.NotImplemented)
        }
    }

    /**
     * Records in [range] from the next recording on, one [CameraCapabilities.dynamicRanges]
     * supports, which may reconfigure the camera so its preview shows it. Never called while a
     * recording runs. A platform that records SDR alone takes [DynamicRange.SDR] as it is.
     */
    suspend fun setDynamicRange(range: DynamicRange) {
        if (range != DynamicRange.SDR) throw ControlException(ControlFailure.NotImplemented)
    }

    /**
     * Runs the camera at [steady] frames a second, or with null at its own, and at [slowMotion]
     * for slow motion, which takes over from [steady], or with null as it ran: each one the
     * camera's capabilities list. The session passes both to each recording as it starts too, so
     * a platform that picks a recording's frames itself has nothing to set here.
     */
    suspend fun setFrameRates(steady: Int?, slowMotion: Int?) {}
}

/**
 * The controls of a camera whose platform sets none, for the settings the session keeps or sees
 * to itself there: the picture format, and a photo mode its own processing runs. Every control
 * the camera would set is not implemented.
 */
internal object NoControls : CameraControl {
    override suspend fun setZoomRatio(ratio: Float): Float = notImplemented()

    override suspend fun setExposureCompensation(ev: Float) = notImplemented()

    override suspend fun focusAt(framePoint: Offset): Boolean = notImplemented()

    override suspend fun setTorchEnabled(enabled: Boolean) = notImplemented()

    override suspend fun setFocusLocked(locked: Boolean) = notImplemented()

    override suspend fun setExposureLocked(locked: Boolean) = notImplemented()

    override suspend fun setLens(lens: CameraLens?) = notImplemented()

    /** Fails as a platform without the control does. */
    private fun notImplemented(): Nothing = throw ControlException(ControlFailure.NotImplemented)
}

/** An exposure set by hand: what [CameraControl.setManualExposure] took. */
internal data class ManualExposure(
    /** The ISO, or null where the camera chooses it. */
    val iso: Float?,
    /** The exposure time in seconds, or null where the camera chooses it. */
    val exposureTime: Float?,
)
