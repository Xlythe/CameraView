package com.xlythe.camera.compose.desktop

import androidx.compose.ui.geometry.Offset
import com.xlythe.camera.compose.CameraCapabilities
import com.xlythe.camera.compose.CameraControl
import com.xlythe.camera.compose.CameraLens
import com.xlythe.camera.compose.Capability
import com.xlythe.camera.compose.ControlException
import com.xlythe.camera.compose.ControlFailure
import com.xlythe.camera.compose.FocusDistances
import com.xlythe.camera.compose.ManualExposure
import com.xlythe.camera.compose.SupportedRange
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

/** One V4L2 control as the driver describes it. */
internal data class V4l2Control(
    /** Its lowest value. */
    val minimum: Int,
    /** Its highest value. */
    val maximum: Int,
    /** The step between its values, 1 where any whole value between is taken. */
    val step: Int,
    /** For a menu, the items the driver offers, which can skip some of those in range. */
    val menu: Set<Int> = emptySet(),
)

/**
 * A V4L2 camera's controls, by the IDs videodev2.h gives them: the device node's
 * VIDIOC_QUERYCTRL, VIDIOC_G_CTRL and VIDIOC_S_CTRL. The tests stand a fake in its place.
 */
internal interface V4l2Controls {
    /** The control [id], or null where the camera hasn't it or has it disabled. */
    fun query(id: Int): V4l2Control?

    /** The value control [id] holds. */
    fun get(id: Int): Int

    /** Sets control [id] to [value]. */
    fun set(id: Int, value: Int)
}

/**
 * A V4L2 camera's controls on the shared scale. A zoom ratio is UVC's: the focal length over the
 * shortest, which a V4L2 zoom gives in the camera's own units from that shortest up. An exposure
 * compensation is V4L2's exposure bias, which counts thousandths of an EV.
 *
 * Holds use the camera's 3A lock where it has one, and otherwise turn its automatic focus or
 * exposure off at the value it has reached. V4L2 has no point of interest for a UVC camera, so
 * a focus or metering point is unsupported, and a V4L2 device is one lens.
 *
 * A V4L2 camera keeps its controls between opens, so [reset] returns them to the defaults a
 * camera opens at.
 */
internal class V4l2CameraControl(
    /** The camera's controls. */
    private val controls: V4l2Controls,
) : CameraControl {
    /** The automatic exposure mode a hold replaced, which letting go of the hold restores. */
    private var heldFromMode: Int? = null

    /**
     * Starts an exposure bracket from what the camera meters now: stepping its exposure bias
     * where it has one, and otherwise its exposure time, by hand, as [MeteredSteps] does.
     *
     * @throws ControlException where the camera has neither, as its capabilities say.
     */
    fun exposureSteps(): ExposureSteps {
        val bias = controls.query(V4L2_CID_AUTO_EXPOSURE_BIAS)
        if (bias != null && bias.maximum > bias.minimum) {
            return object : ExposureSteps {
                override suspend fun step(ev: Float) = setExposureCompensation(ev)

                override suspend fun finish(compensation: Float) =
                    setExposureCompensation(compensation)
            }
        }
        if (!controls.holdsExposureByHand()) throw ControlException(ControlFailure.Unsupported)
        return MeteredSteps(controls)
    }

    override suspend fun setZoomRatio(ratio: Float): Float {
        val zoom = controls.query(V4L2_CID_ZOOM_ABSOLUTE)?.takeIf { it.minimum > 0 }
            ?: throw ControlException(ControlFailure.Unsupported)
        val value = zoom.fit(ratio * zoom.minimum)
        controls.set(V4L2_CID_ZOOM_ABSOLUTE, value)
        return value.toFloat() / zoom.minimum
    }

    override suspend fun setExposureCompensation(ev: Float) {
        val bias = controls.query(V4L2_CID_AUTO_EXPOSURE_BIAS)
            ?: throw ControlException(ControlFailure.Unsupported)
        controls.set(V4L2_CID_AUTO_EXPOSURE_BIAS, bias.fit(ev * MILLI_EV))
    }

    override suspend fun focusAt(framePoint: Offset): Boolean =
        throw ControlException(ControlFailure.Unsupported)

    override suspend fun setTorchEnabled(enabled: Boolean) {
        if (controls.torch() == null) throw ControlException(ControlFailure.Unsupported)
        controls.set(
            V4L2_CID_FLASH_LED_MODE,
            if (enabled) V4L2_FLASH_LED_MODE_TORCH else V4L2_FLASH_LED_MODE_NONE)
    }

    override suspend fun setFocusLocked(locked: Boolean) = when {
        controls.locks(V4L2_LOCK_FOCUS) -> controls.lock(V4L2_LOCK_FOCUS, locked)
        controls.query(V4L2_CID_FOCUS_AUTO) != null ->
            controls.set(V4L2_CID_FOCUS_AUTO, if (locked) 0 else 1)
        else -> throw ControlException(ControlFailure.Unsupported)
    }

    override suspend fun setExposureLocked(locked: Boolean) {
        when {
            controls.locks(V4L2_LOCK_EXPOSURE) -> controls.lock(V4L2_LOCK_EXPOSURE, locked)
            controls.holdsExposureByHand() -> if (locked) holdExposure() else releaseExposure()
            else -> throw ControlException(ControlFailure.Unsupported)
        }
    }

    override suspend fun setLens(lens: CameraLens?) =
        throw ControlException(ControlFailure.Unsupported)

    override suspend fun setManualExposure(iso: Float?, exposureTime: Float?): ManualExposure {
        // No V4L2 camera here takes an ISO, as the capabilities say.
        if (iso != null) throw ControlException(ControlFailure.Unsupported)
        if (exposureTime == null) {
            if (controls.exposesByHand()) {
                controls.set(V4L2_CID_EXPOSURE_AUTO, controls.automaticExposureMode())
            }
            heldFromMode = null
            return ManualExposure(null, null)
        }
        val time = controls.query(V4L2_CID_EXPOSURE_ABSOLUTE)
            ?: throw ControlException(ControlFailure.Unsupported)
        val modes = controls.query(V4L2_CID_EXPOSURE_AUTO)?.menu.orEmpty()
        // Shutter priority leaves the gain to the camera, as the shared API leaves ISO to it.
        controls.set(
            V4L2_CID_EXPOSURE_AUTO,
            if (V4L2_EXPOSURE_SHUTTER_PRIORITY in modes) V4L2_EXPOSURE_SHUTTER_PRIORITY
            else V4L2_EXPOSURE_MANUAL)
        controls.set(V4L2_CID_EXPOSURE_ABSOLUTE, time.fit(exposureTime * TENTHS_OF_MILLIS))
        heldFromMode = null
        return ManualExposure(null, controls.get(V4L2_CID_EXPOSURE_ABSOLUTE) / TENTHS_OF_MILLIS)
    }

    override suspend fun setFocusDistance(distance: Float?): Float? {
        val hasAuto = controls.query(V4L2_CID_FOCUS_AUTO) != null
        if (distance == null) {
            if (hasAuto) controls.set(V4L2_CID_FOCUS_AUTO, 1)
            return null
        }
        val focus = controls.query(V4L2_CID_FOCUS_ABSOLUTE)
            ?: throw ControlException(ControlFailure.Unsupported)
        if (hasAuto) controls.set(V4L2_CID_FOCUS_AUTO, 0)
        controls.set(
            V4L2_CID_FOCUS_ABSOLUTE,
            focus.fit(focus.minimum + distance * (focus.maximum - focus.minimum)))
        return focus.share(controls.get(V4L2_CID_FOCUS_ABSOLUTE))
    }

    override suspend fun setColorTemperature(kelvin: Float?): Float? {
        val hasAuto = controls.query(V4L2_CID_AUTO_WHITE_BALANCE) != null
        if (kelvin == null) {
            if (hasAuto) controls.set(V4L2_CID_AUTO_WHITE_BALANCE, 1)
            return null
        }
        val temperature = controls.query(V4L2_CID_WHITE_BALANCE_TEMPERATURE)
            ?: throw ControlException(ControlFailure.Unsupported)
        if (hasAuto) controls.set(V4L2_CID_AUTO_WHITE_BALANCE, 0)
        controls.set(V4L2_CID_WHITE_BALANCE_TEMPERATURE, temperature.fit(kelvin))
        return controls.get(V4L2_CID_WHITE_BALANCE_TEMPERATURE).toFloat()
    }

    /**
     * Returns the controls to the defaults a camera opens at: the widest zoom, no exposure bias,
     * nothing held and the torch out. A control the camera refuses to reset is left as it is,
     * rather than failing the open, and the rest are still reset.
     */
    fun reset() {
        resetting {
            controls.query(V4L2_CID_ZOOM_ABSOLUTE)?.let {
                controls.set(V4L2_CID_ZOOM_ABSOLUTE, it.minimum)
            }
        }
        resetting {
            if (controls.query(V4L2_CID_AUTO_EXPOSURE_BIAS) != null) {
                controls.set(V4L2_CID_AUTO_EXPOSURE_BIAS, 0)
            }
        }
        resetting {
            if (controls.query(V4L2_CID_3A_LOCK) != null) controls.set(V4L2_CID_3A_LOCK, 0)
        }
        resetting {
            if (controls.query(V4L2_CID_FOCUS_AUTO) != null) controls.set(V4L2_CID_FOCUS_AUTO, 1)
        }
        resetting {
            if (controls.exposesByHand()) {
                controls.set(V4L2_CID_EXPOSURE_AUTO, controls.automaticExposureMode())
            }
        }
        resetting {
            if (controls.query(V4L2_CID_AUTO_WHITE_BALANCE) != null) {
                controls.set(V4L2_CID_AUTO_WHITE_BALANCE, 1)
            }
        }
        heldFromMode = null
        resetting {
            if (controls.torch() != null) {
                controls.set(V4L2_CID_FLASH_LED_MODE, V4L2_FLASH_LED_MODE_NONE)
            }
        }
    }

    /** Runs one step of [reset], going on past a control the camera refuses. */
    private inline fun resetting(step: () -> Unit) {
        try {
            step()
        } catch (_: ControlException) {
            // The camera keeps that control as it was; the others are still reset.
        }
    }

    /** Turns automatic exposure off at the exposure time it has reached. */
    private fun holdExposure() {
        val mode = controls.get(V4L2_CID_EXPOSURE_AUTO)
        if (mode == V4L2_EXPOSURE_MANUAL) {
            // Already held, or set by hand with setManualExposure, which releasing keeps.
            if (heldFromMode == null) heldFromMode = V4L2_EXPOSURE_MANUAL
            return
        }
        // A camera reports the time its automatic exposure chose, and puts back the last time
        // set by hand when it switches to manual, so the chosen time is written back.
        val time = controls.get(V4L2_CID_EXPOSURE_ABSOLUTE)
        controls.set(V4L2_CID_EXPOSURE_AUTO, V4L2_EXPOSURE_MANUAL)
        controls.set(V4L2_CID_EXPOSURE_ABSOLUTE, time)
        heldFromMode = mode
    }

    /** Lets the exposure follow the scene again, in the automatic mode it was in. */
    private fun releaseExposure() {
        if (controls.get(V4L2_CID_EXPOSURE_AUTO) != V4L2_EXPOSURE_MANUAL) return
        controls.set(V4L2_CID_EXPOSURE_AUTO, heldFromMode ?: controls.automaticExposureMode())
        heldFromMode = null
    }
}

/**
 * These capabilities with the controls a V4L2 camera has: a zoom from 1 up to its longest, an
 * exposure bias in its steps, holds where it has them, and a torch where its LED has a torch
 * mode. A focus or metering point and lens selection are unsupported, as [V4l2CameraControl]
 * says.
 */
internal fun CameraCapabilities.withV4l2Controls(controls: V4l2Controls): CameraCapabilities {
    val zoom = controls.query(V4L2_CID_ZOOM_ABSOLUTE)
        ?.takeIf { it.minimum > 0 && it.maximum > it.minimum }
    val bias = controls.query(V4L2_CID_AUTO_EXPOSURE_BIAS)?.takeIf { it.maximum > it.minimum }
    val compensation = bias?.let {
        Capability.Supported(
            SupportedRange(it.minimum / MILLI_EV..it.maximum / MILLI_EV, it.step / MILLI_EV))
    } ?: Capability.Unsupported
    // Without a bias, the exposure time is stepped by hand from the metered time, as far either
    // way as its range spans; the gain takes a step on past the time's limit.
    val steps = when {
        compensation is Capability.Supported -> compensation
        controls.holdsExposureByHand() -> controls.query(V4L2_CID_EXPOSURE_ABSOLUTE)
            ?.takeIf { it.maximum > it.minimum }
            ?.let {
                val span = log2(it.maximum.toFloat() / it.minimum.coerceAtLeast(1))
                Capability.Supported(SupportedRange(-span..span, 0f))
            } ?: Capability.Unsupported
        else -> Capability.Unsupported
    }
    return copy(
        zoomRatio = zoom?.let {
            Capability.Supported(
                SupportedRange(
                    1f..it.maximum.toFloat() / it.minimum, it.step.toFloat() / it.minimum))
        } ?: Capability.Unsupported,
        exposureCompensation = compensation,
        // Stepped by the pictures the desktop takes.
        exposureBracket = if (photo is Capability.Supported) steps else Capability.NotImplemented,
        focusPoint = Capability.Unsupported,
        meteringPoint = Capability.Unsupported,
        focusLock = supportedIf(
            controls.locks(V4L2_LOCK_FOCUS) || controls.query(V4L2_CID_FOCUS_AUTO) != null),
        exposureLock = supportedIf(
            controls.locks(V4L2_LOCK_EXPOSURE) || controls.holdsExposureByHand()),
        torch = supportedIf(controls.torch() != null),
        lensSelection = Capability.Unsupported,
        // V4L2's ISO is a menu of a sensor driver's own; no UVC camera has one.
        iso = if (controls.query(V4L2_CID_ISO_SENSITIVITY) != null) Capability.NotImplemented
        else Capability.Unsupported,
        exposureTime = controls.exposureTimes(),
        focusDistance = controls.query(V4L2_CID_FOCUS_ABSOLUTE)
            ?.takeIf { it.maximum > it.minimum }
            ?.let {
                // V4L2 counts focus up toward the closest, in positions of the camera's own.
                Capability.Supported(
                    FocusDistances(
                        SupportedRange(0f..1f, it.step.toFloat() / (it.maximum - it.minimum)),
                        calibrated = false))
            } ?: Capability.Unsupported,
        colorTemperature = controls.query(V4L2_CID_WHITE_BALANCE_TEMPERATURE)
            ?.takeIf { it.maximum > it.minimum }
            ?.let {
                Capability.Supported(
                    SupportedRange(
                        it.minimum.toFloat()..it.maximum.toFloat(), it.step.toFloat()))
            } ?: Capability.Unsupported,
    )
}

/**
 * These capabilities on a camera whose exposure, focus and white balance no app may set, as
 * [isMacCameraWithoutUsb] says of a Mac's own cameras.
 */
internal fun CameraCapabilities.withoutManualControls(): CameraCapabilities = copy(
    // Nothing can step an exposure the camera never lets go of.
    exposureBracket =
        if (photo is Capability.Supported) Capability.Unsupported else Capability.NotImplemented,
    iso = Capability.Unsupported,
    exposureTime = Capability.Unsupported,
    focusDistance = Capability.Unsupported,
    colorTemperature = Capability.Unsupported,
)

/**
 * The exposure times a camera exposes for as told, in seconds: its absolute exposure, in 100 µs
 * steps, where it has a mode that keeps to it.
 */
private fun V4l2Controls.exposureTimes(): Capability<SupportedRange> {
    val time = query(V4L2_CID_EXPOSURE_ABSOLUTE)?.takeIf { it.maximum > it.minimum }
        ?: return Capability.Unsupported
    val modes = query(V4L2_CID_EXPOSURE_AUTO)?.menu.orEmpty()
    if (V4L2_EXPOSURE_MANUAL !in modes && V4L2_EXPOSURE_SHUTTER_PRIORITY !in modes) {
        return Capability.Unsupported
    }
    return Capability.Supported(
        SupportedRange(
            time.minimum.coerceAtLeast(1) / TENTHS_OF_MILLIS..time.maximum / TENTHS_OF_MILLIS,
            time.step.coerceAtLeast(1) / TENTHS_OF_MILLIS))
}

/** Where [value] lies in this control's range, from 0 at its minimum to 1 at its maximum. */
private fun V4l2Control.share(value: Int): Float =
    (value - minimum).toFloat() / (maximum - minimum)

/** Whether the camera keeps to an exposure time set by hand now, in manual or shutter priority. */
private fun V4l2Controls.exposesByHand(): Boolean =
    query(V4L2_CID_EXPOSURE_AUTO) != null &&
        get(V4L2_CID_EXPOSURE_AUTO).let {
            it == V4L2_EXPOSURE_MANUAL || it == V4L2_EXPOSURE_SHUTTER_PRIORITY
        } && query(V4L2_CID_EXPOSURE_AUTO)?.menu.orEmpty().any {
            it != V4L2_EXPOSURE_MANUAL && it != V4L2_EXPOSURE_SHUTTER_PRIORITY
        }

/** Supported where [supported], and otherwise unsupported. */
private fun supportedIf(supported: Boolean): Capability<Unit> =
    if (supported) Capability.Supported(Unit) else Capability.Unsupported

/** [value] held to this control's range and steps, from its minimum. */
private fun V4l2Control.fit(value: Float): Int {
    val steps = ((value - minimum) / step.coerceAtLeast(1)).roundToInt()
    return (minimum + steps * step.coerceAtLeast(1)).coerceIn(minimum, maximum)
}

/** Whether the 3A lock holds [bit], which its maximum says. */
private fun V4l2Controls.locks(bit: Int): Boolean =
    query(V4L2_CID_3A_LOCK)?.let { it.maximum and bit != 0 } ?: false

/** Holds or lets go of [bit] of the 3A lock, leaving the others as they are. */
private fun V4l2Controls.lock(bit: Int, locked: Boolean) {
    val held = get(V4L2_CID_3A_LOCK)
    set(V4L2_CID_3A_LOCK, if (locked) held or bit else held and bit.inv())
}

/**
 * An exposure bracket's steps on a camera without an exposure bias: the exposure held by hand at
 * the time the camera metered as it began, times 2 to the power of each step, and where that's
 * past the time's range, the gain the camera metered scaled by what the time couldn't reach. The
 * gain is taken as linear, which UVC doesn't promise but webcams come close to. The camera's own
 * exposure mode, time and gain come back once it ends.
 */
private class MeteredSteps(
    /** The camera's controls. */
    private val controls: V4l2Controls,
) : ExposureSteps {
    /** The exposure mode the bracket began in, which it goes back to. */
    private val mode = controls.get(V4L2_CID_EXPOSURE_AUTO)

    /** The exposure time the camera metered, in 100 µs. */
    private val metered = controls.get(V4L2_CID_EXPOSURE_ABSOLUTE)

    /** The camera's gain, where it can be set. */
    private val gain = controls.query(V4L2_CID_GAIN)?.takeIf { it.maximum > it.minimum }

    /** The gain the camera metered, where it can be set. */
    private val meteredGain = gain?.let { controls.get(V4L2_CID_GAIN) }

    /** Whether the camera set its gain by itself, where it says. */
    private val autoGain =
        controls.query(V4L2_CID_AUTOGAIN)?.let { controls.get(V4L2_CID_AUTOGAIN) != 0 }

    /** Whether a step has set the gain, which then goes back. */
    private var gainSet = false

    init {
        controls.set(V4L2_CID_EXPOSURE_AUTO, V4L2_EXPOSURE_MANUAL)
        controls.set(V4L2_CID_EXPOSURE_ABSOLUTE, metered)
    }

    override suspend fun step(ev: Float) {
        val time = controls.query(V4L2_CID_EXPOSURE_ABSOLUTE)
            ?: throw ControlException(ControlFailure.Unsupported)
        val wanted = metered.coerceAtLeast(1) * 2.0.pow(ev.toDouble())
        controls.set(V4L2_CID_EXPOSURE_ABSOLUTE, time.fit(wanted.toFloat()))
        val gain = gain ?: return
        val meteredGain = meteredGain ?: return
        // The camera may hold the time to steps of its own, as Windows' powers of two.
        val rest = wanted / controls.get(V4L2_CID_EXPOSURE_ABSOLUTE).coerceAtLeast(1)
        val short = abs(log2(rest)) >= GAIN_THRESHOLD_STOPS
        if (!short && !gainSet) return
        if (autoGain == true) controls.set(V4L2_CID_AUTOGAIN, 0)
        controls.set(
            V4L2_CID_GAIN,
            if (short) gain.fit((meteredGain.coerceAtLeast(1) * rest).toFloat()) else meteredGain)
        gainSet = true
    }

    override suspend fun finish(compensation: Float) {
        if (gainSet) {
            meteredGain?.let { controls.set(V4L2_CID_GAIN, it) }
            if (autoGain == true) controls.set(V4L2_CID_AUTOGAIN, 1)
        }
        controls.set(V4L2_CID_EXPOSURE_ABSOLUTE, metered)
        if (mode != V4L2_EXPOSURE_MANUAL) controls.set(V4L2_CID_EXPOSURE_AUTO, mode)
    }

    private companion object {
        /** How far from a step, in stops, the time may fall before the gain makes it up. */
        const val GAIN_THRESHOLD_STOPS = 0.25
    }
}

/** Whether the camera's exposure can be set by hand and back to automatic. */
private fun V4l2Controls.holdsExposureByHand(): Boolean {
    val modes = query(V4L2_CID_EXPOSURE_AUTO)?.menu ?: return false
    return V4L2_EXPOSURE_MANUAL in modes && modes.any { it != V4L2_EXPOSURE_MANUAL } &&
        query(V4L2_CID_EXPOSURE_ABSOLUTE) != null
}

/** The automatic exposure mode the camera has: fully automatic, or else the one UVC cameras use. */
private fun V4l2Controls.automaticExposureMode(): Int {
    val modes = query(V4L2_CID_EXPOSURE_AUTO)?.menu.orEmpty()
    return listOf(V4L2_EXPOSURE_AUTO, V4L2_EXPOSURE_APERTURE_PRIORITY).firstOrNull { it in modes }
        ?: modes.first { it != V4L2_EXPOSURE_MANUAL && it != V4L2_EXPOSURE_SHUTTER_PRIORITY }
}

/** The LED's mode control, where it has a torch mode. */
private fun V4l2Controls.torch(): V4l2Control? = query(V4L2_CID_FLASH_LED_MODE)
    ?.takeIf { V4L2_FLASH_LED_MODE_TORCH in it.minimum..it.maximum }

/** Thousandths of an EV, V4L2's unit of exposure bias. */
private const val MILLI_EV = 1000f

/** 100 µs steps in a second, V4L2's and UVC's unit of exposure time against the shared one. */
private const val TENTHS_OF_MILLIS = 10_000f

/** The user class's first control ID, in videodev2.h. */
private const val V4L2_CID_BASE = 0x00980900

/** Whether the camera balances white by itself. */
internal const val V4L2_CID_AUTO_WHITE_BALANCE = V4L2_CID_BASE + 12

/** Whether the camera sets its gain by itself. */
internal const val V4L2_CID_AUTOGAIN = V4L2_CID_BASE + 18

/** The sensor's gain, in the camera's own units, which the camera keeps to in manual exposure. */
internal const val V4L2_CID_GAIN = V4L2_CID_BASE + 19

/** The colour temperature white is balanced for, in kelvin, while the camera doesn't itself. */
internal const val V4L2_CID_WHITE_BALANCE_TEMPERATURE = V4L2_CID_BASE + 26

/** The camera class's first control ID, in videodev2.h. */
private const val V4L2_CID_CAMERA_CLASS_BASE = 0x009a0900

/** Automatic exposure's mode, a menu. */
internal const val V4L2_CID_EXPOSURE_AUTO = V4L2_CID_CAMERA_CLASS_BASE + 1

/** The exposure time, in 100 µs units, which the camera keeps to in manual exposure. */
internal const val V4L2_CID_EXPOSURE_ABSOLUTE = V4L2_CID_CAMERA_CLASS_BASE + 2

/** Where the lens focuses, in positions of the camera's own that count up toward the closest. */
internal const val V4L2_CID_FOCUS_ABSOLUTE = V4L2_CID_CAMERA_CLASS_BASE + 10

/** Whether the camera focuses by itself. */
internal const val V4L2_CID_FOCUS_AUTO = V4L2_CID_CAMERA_CLASS_BASE + 12

/** The zoom, as a focal length in the camera's own units. */
internal const val V4L2_CID_ZOOM_ABSOLUTE = V4L2_CID_CAMERA_CLASS_BASE + 13

/** The exposure bias, in thousandths of an EV. */
internal const val V4L2_CID_AUTO_EXPOSURE_BIAS = V4L2_CID_CAMERA_CLASS_BASE + 19

/** A sensor driver's ISO, a menu of its own values. */
internal const val V4L2_CID_ISO_SENSITIVITY = V4L2_CID_CAMERA_CLASS_BASE + 23

/** Which of exposure, white balance and focus the camera holds, a bitmask. */
internal const val V4L2_CID_3A_LOCK = V4L2_CID_CAMERA_CLASS_BASE + 27

/** The flash LED's mode, a menu. */
internal const val V4L2_CID_FLASH_LED_MODE = 0x009c0901

/** The exposure mode in which the camera chooses both time and aperture. */
internal const val V4L2_EXPOSURE_AUTO = 0

/** The exposure mode in which both are set by hand. */
internal const val V4L2_EXPOSURE_MANUAL = 1

/** Shutter priority: the exposure time is the app's, and the camera sets the gain for it. */
internal const val V4L2_EXPOSURE_SHUTTER_PRIORITY = 2

/** The exposure mode in which the camera chooses the time, the one UVC cameras offer. */
internal const val V4L2_EXPOSURE_APERTURE_PRIORITY = 3

/** The 3A lock's exposure bit. */
internal const val V4L2_LOCK_EXPOSURE = 1 shl 0

/** The 3A lock's focus bit. */
internal const val V4L2_LOCK_FOCUS = 1 shl 2

/** The LED out. */
internal const val V4L2_FLASH_LED_MODE_NONE = 0

/** The LED lit as a torch. */
internal const val V4L2_FLASH_LED_MODE_TORCH = 2
