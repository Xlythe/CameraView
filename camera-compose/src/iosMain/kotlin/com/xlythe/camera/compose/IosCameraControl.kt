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
    )
}

/** Supported where [supported], and otherwise unsupported. */
private fun supportedIf(supported: Boolean): Capability<Unit> =
    if (supported) Capability.Supported(Unit) else Capability.Unsupported
