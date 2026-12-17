package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset

/**
 * The settings of one AVFoundation camera that the shared controls use, in plain values:
 * [AvfDeviceSettings] is the camera's AVCaptureDevice, and the tests stand a fake in its place,
 * since the simulator has no camera.
 */
internal interface DeviceSettings {
    /** The lowest and highest zoom factors the camera takes, where 1 is its widest lens. */
    val zoomFactors: ClosedFloatingPointRange<Double>

    /**
     * The zoom factor at which the camera's main, wide-angle lens takes over: 1 for a single lens,
     * and the wide lens's switch-over factor for a group whose widest lens is an ultra-wide.
     */
    val mainLensFactor: Double

    /** The lowest and highest exposure target biases the camera takes, in EV. */
    val exposureBiases: ClosedFloatingPointRange<Float>

    /** Whether it focuses on a point of interest. */
    val focusPointSupported: Boolean

    /** Whether it meters at a point of interest. */
    val exposurePointSupported: Boolean

    /** Whether it holds its focus where it is. */
    val focusLockSupported: Boolean

    /** Whether it holds its exposure where it is. */
    val exposureLockSupported: Boolean

    /** Whether it has a torch. */
    val hasTorch: Boolean

    /** Sets the zoom factor, within [zoomFactors], and returns the one the camera took. */
    fun setZoomFactor(factor: Double): Double

    /** Sets the exposure target bias, within [exposureBiases], and returns once the camera has. */
    suspend fun setExposureBias(ev: Float)

    /**
     * Focuses at the point of interest ([x], [y]) where [focus] says, and meters there where
     * [meter] says. Each then follows the scene at that point, or where [holdFocus] or
     * [holdExposure] says, adjusts to it once and holds there. Returns whether the focus settled
     * in time, AVFoundation saying no more than that it stopped adjusting.
     */
    suspend fun focusAt(
        x: Double,
        y: Double,
        focus: Boolean,
        meter: Boolean,
        holdFocus: Boolean,
        holdExposure: Boolean,
    ): Boolean

    /**
     * Lights the torch or puts it out, throwing [ControlException] where the camera can't light
     * it now, as when it's too hot.
     */
    fun setTorch(on: Boolean)

    /** Holds the focus where it is, or lets it follow the scene. */
    fun setFocusLocked(locked: Boolean)

    /** Holds the exposure where it is, or lets it follow the scene. */
    fun setExposureLocked(locked: Boolean)

    /** The lowest and highest ISO it exposes at as told, or null where it can't expose as told. */
    val isos: ClosedFloatingPointRange<Float>?

    /**
     * The shortest and longest it exposes a frame for as told, in seconds, or null where it can't
     * expose as told.
     */
    val exposureDurations: ClosedFloatingPointRange<Double>?

    /** Whether it focuses at a lens position it's told. */
    val lensPositionSupported: Boolean

    /** Whether it balances white with gains it's told. */
    val whiteBalanceGainsSupported: Boolean

    /** The ISO it exposes at now, which its automatic exposure chose where that's on. */
    val currentIso: Float

    /** How long it exposes a frame for now, in seconds, as [currentIso] says. */
    val currentExposureDuration: Double

    /**
     * The kinds of stabilization the camera's format takes, [Stabilization.OFF] among them
     * wherever there's another.
     */
    val stabilizations: Set<Stabilization>
        get() = emptySet()

    /** Steadies the session's video as [mode] does, or with null as AVFoundation does by default. */
    fun setStabilization(mode: Stabilization?) {}

    /** The dynamic ranges the camera's format records in, [DynamicRange.SDR] always among them. */
    val dynamicRanges: Set<DynamicRange>
        get() = setOf(DynamicRange.SDR)

    /** Has the camera stream in [range]'s colour space. */
    fun setDynamicRange(range: DynamicRange) {}

    /** Holds the camera to [framesPerSecond], or with null lets it run at its format's own rates. */
    fun setFrameRate(framesPerSecond: Int?) {}

    /** Exposes at [iso] for [seconds], each within its range, until [setAutoExposure]. */
    fun setCustomExposure(iso: Float, seconds: Double)

    /** Exposes by itself again, following the scene. */
    fun setAutoExposure()

    /**
     * Focuses at the lens position [position], from 0, the closest, to 1, the farthest, as
     * AVFoundation has them, or with null focuses by itself again.
     */
    fun setLensPosition(position: Float?)

    /** Balances white for light of [kelvin], or with null balances it by itself again. */
    fun setWhiteBalanceTemperature(kelvin: Float?)

    /**
     * Has the camera expose, focus and balance white by itself again where an earlier session set
     * any of them by hand, since AVFoundation keeps them from one session to the next.
     */
    fun resetManualSettings()
}

/**
 * An AVFoundation camera's controls on the shared scale: a zoom ratio of 1 is the main lens,
 * where AVFoundation's zoom factor of 1 is a group's widest, and an exposure compensation is
 * AVFoundation's exposure target bias, in EV.
 *
 * A frame point is a point of interest as it is: both run from (0, 0) at the top left of the
 * frame as the sensor reads it, before it's turned upright or mirrored, to (1, 1) at its bottom
 * right. Holding one lens of a group isn't done here yet, so it's [Capability.NotImplemented].
 */
internal class IosCameraControl(
    /** The camera's settings. */
    private val settings: DeviceSettings,
    /**
     * Turns the camera's motion photos on or off, as [CameraControl.setMotionPhoto] does: through
     * its photo pipeline's Live Photos, where it has one.
     */
    private val motionPhotos: suspend (Boolean) -> Unit = { enabled ->
        if (enabled) throw ControlException(ControlFailure.NotImplemented)
    },
) : CameraControl {
    /** Whether the app holds the focus, so a new point is focused on once and held. */
    private var focusHeld = false

    /** Whether the app holds the exposure, so a new point is metered once and held. */
    private var exposureHeld = false

    override suspend fun setZoomRatio(ratio: Float): Float {
        val factor = (ratio * settings.mainLensFactor).coerceIn(settings.zoomFactors)
        return (settings.setZoomFactor(factor) / settings.mainLensFactor).toFloat()
    }

    override suspend fun setExposureCompensation(ev: Float) {
        settings.setExposureBias(ev.coerceIn(settings.exposureBiases))
    }

    override suspend fun focusAt(framePoint: Offset): Boolean = settings.focusAt(
        framePoint.x.toDouble(), framePoint.y.toDouble(),
        focus = settings.focusPointSupported, meter = settings.exposurePointSupported,
        holdFocus = focusHeld, holdExposure = exposureHeld,
    ) && settings.focusPointSupported

    override suspend fun setTorchEnabled(enabled: Boolean) = settings.setTorch(enabled)

    override suspend fun setFocusLocked(locked: Boolean) {
        settings.setFocusLocked(locked)
        focusHeld = locked
    }

    override suspend fun setExposureLocked(locked: Boolean) {
        settings.setExposureLocked(locked)
        exposureHeld = locked
    }

    override suspend fun setLens(lens: CameraLens?) =
        throw ControlException(ControlFailure.NotImplemented)

    override suspend fun setManualExposure(iso: Float?, exposureTime: Float?): ManualExposure {
        if (iso == null && exposureTime == null) {
            settings.setAutoExposure()
            return ManualExposure(null, null)
        }
        val isos = settings.isos ?: throw ControlException(ControlFailure.Unsupported)
        val durations =
            settings.exposureDurations ?: throw ControlException(ControlFailure.Unsupported)
        // The one left to the camera keeps the exposure it last chose: the product of the two.
        val metered = settings.currentIso * settings.currentExposureDuration
        val seconds = exposureTime?.toDouble() ?: (metered / checkNotNull(iso))
        val sensitivity = iso ?: (metered / seconds).toFloat()
        settings.setCustomExposure(
            sensitivity.coerceIn(isos), seconds.coerceIn(durations))
        return ManualExposure(iso, exposureTime)
    }

    override suspend fun setFocusDistance(distance: Float?): Float? {
        // AVFoundation's lens positions run from the closest, 0, to the farthest, 1.
        settings.setLensPosition(distance?.let { 1f - it.coerceIn(0f, 1f) })
        return distance
    }

    override suspend fun setColorTemperature(kelvin: Float?): Float? {
        settings.setWhiteBalanceTemperature(kelvin)
        return kelvin
    }

    override suspend fun setMotionPhoto(enabled: Boolean) = motionPhotos(enabled)

    override suspend fun setStabilization(mode: Stabilization?) = settings.setStabilization(mode)

    override suspend fun setDynamicRange(range: DynamicRange) = settings.setDynamicRange(range)

    // The recorder stamps the frames itself; the camera runs at the rate so they're all there.
    override suspend fun setFrameRates(steady: Int?, slowMotion: Int?) =
        settings.setFrameRate(slowMotion ?: steady)

    /** Puts the camera's manual settings back to automatic, as every camera opens. */
    fun reset() = settings.resetManualSettings()
}

/**
 * These capabilities with the controls [settings] has: the zoom on the shared scale, from the
 * group's widest lens to its longest reach, the exposure biases, which take any value in their
 * range, and the rest as the camera says.
 */
internal fun CameraCapabilities.withControlsOf(settings: DeviceSettings): CameraCapabilities {
    val zoom = settings.zoomFactors
    val main = settings.mainLensFactor
    val biases = settings.exposureBiases
    return copy(
        zoomRatio = if (zoom.endInclusive > zoom.start) {
            Capability.Supported(
                SupportedRange(
                    (zoom.start / main).toFloat()..(zoom.endInclusive / main).toFloat(), 0f))
        } else {
            Capability.Unsupported
        },
        exposureCompensation = if (biases.endInclusive > biases.start) {
            Capability.Supported(SupportedRange(biases, 0f))
        } else {
            Capability.Unsupported
        },
        focusPoint = supportedIf(settings.focusPointSupported),
        meteringPoint = supportedIf(settings.exposurePointSupported),
        focusLock = supportedIf(settings.focusLockSupported),
        exposureLock = supportedIf(settings.exposureLockSupported),
        torch = supportedIf(settings.hasTorch),
        lensSelection = Capability.NotImplemented,
        iso = settings.isos?.takeIf { it.endInclusive > it.start }
            ?.let { Capability.Supported(SupportedRange(it, 0f)) }
            ?: Capability.Unsupported,
        exposureTime = settings.exposureDurations?.takeIf { it.endInclusive > it.start }
            ?.let {
                Capability.Supported(
                    SupportedRange(it.start.toFloat()..it.endInclusive.toFloat(), 0f))
            }
            ?: Capability.Unsupported,
        // AVFoundation's lens positions are ordered, not distances.
        focusDistance = if (settings.lensPositionSupported) {
            Capability.Supported(FocusDistances(SupportedRange(0f..1f, 0f), calibrated = false))
        } else {
            Capability.Unsupported
        },
        colorTemperature = if (settings.whiteBalanceGainsSupported) {
            Capability.Supported(SupportedRange(MIN_KELVIN..MAX_KELVIN, 0f))
        } else {
            Capability.Unsupported
        },
        stabilization = Stabilization.entries.associateWith {
            supportedIf(it in settings.stabilizations)
        },
        dynamicRanges = DynamicRange.entries.associateWith {
            supportedIf(it in settings.dynamicRanges)
        },
    )
}

/**
 * The lowest colour temperature an iPhone balances white for, as Apple's AVCamManual sample
 * offers: AVFoundation turns any temperature into gains, and these are the ones its cameras reach.
 */
private const val MIN_KELVIN = 3000f

/** The highest colour temperature an iPhone balances white for, as [MIN_KELVIN] says. */
private const val MAX_KELVIN = 8000f

/** Supported where [supported], and otherwise unsupported. */
private fun supportedIf(supported: Boolean): Capability<Unit> =
    if (supported) Capability.Supported(Unit) else Capability.Unsupported
