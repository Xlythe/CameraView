package com.xlythe.camera.compose.desktop

import androidx.compose.ui.geometry.Offset
import com.xlythe.camera.compose.CameraCapabilities
import com.xlythe.camera.compose.CameraControl
import com.xlythe.camera.compose.CameraLens
import com.xlythe.camera.compose.Capability
import com.xlythe.camera.compose.ControlException
import com.xlythe.camera.compose.ControlFailure
import com.xlythe.camera.compose.SupportedRange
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
            if (controls.holdsExposureByHand() &&
                controls.get(V4L2_CID_EXPOSURE_AUTO) == V4L2_EXPOSURE_MANUAL) {
                controls.set(V4L2_CID_EXPOSURE_AUTO, controls.automaticExposureMode())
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
        if (mode == V4L2_EXPOSURE_MANUAL) return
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
    return copy(
        zoomRatio = zoom?.let {
            Capability.Supported(
                SupportedRange(
                    1f..it.maximum.toFloat() / it.minimum, it.step.toFloat() / it.minimum))
        } ?: Capability.Unsupported,
        exposureCompensation = bias?.let {
            Capability.Supported(
                SupportedRange(it.minimum / MILLI_EV..it.maximum / MILLI_EV, it.step / MILLI_EV))
        } ?: Capability.Unsupported,
        focusPoint = Capability.Unsupported,
        meteringPoint = Capability.Unsupported,
        focusLock = supportedIf(
            controls.locks(V4L2_LOCK_FOCUS) || controls.query(V4L2_CID_FOCUS_AUTO) != null),
        exposureLock = supportedIf(
            controls.locks(V4L2_LOCK_EXPOSURE) || controls.holdsExposureByHand()),
        torch = supportedIf(controls.torch() != null),
        lensSelection = Capability.Unsupported,
    )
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
        ?: modes.first { it != V4L2_EXPOSURE_MANUAL }
}

/** The LED's mode control, where it has a torch mode. */
private fun V4l2Controls.torch(): V4l2Control? = query(V4L2_CID_FLASH_LED_MODE)
    ?.takeIf { V4L2_FLASH_LED_MODE_TORCH in it.minimum..it.maximum }

/** Thousandths of an EV, V4L2's unit of exposure bias. */
private const val MILLI_EV = 1000f

/** The camera class's first control ID, in videodev2.h. */
private const val V4L2_CID_CAMERA_CLASS_BASE = 0x009a0900

/** Automatic exposure's mode, a menu. */
internal const val V4L2_CID_EXPOSURE_AUTO = V4L2_CID_CAMERA_CLASS_BASE + 1

/** The exposure time, in 100 µs units, which the camera keeps to in manual exposure. */
internal const val V4L2_CID_EXPOSURE_ABSOLUTE = V4L2_CID_CAMERA_CLASS_BASE + 2

/** Whether the camera focuses by itself. */
internal const val V4L2_CID_FOCUS_AUTO = V4L2_CID_CAMERA_CLASS_BASE + 12

/** The zoom, as a focal length in the camera's own units. */
internal const val V4L2_CID_ZOOM_ABSOLUTE = V4L2_CID_CAMERA_CLASS_BASE + 13

/** The exposure bias, in thousandths of an EV. */
internal const val V4L2_CID_AUTO_EXPOSURE_BIAS = V4L2_CID_CAMERA_CLASS_BASE + 19

/** Which of exposure, white balance and focus the camera holds, a bitmask. */
internal const val V4L2_CID_3A_LOCK = V4L2_CID_CAMERA_CLASS_BASE + 27

/** The flash LED's mode, a menu. */
internal const val V4L2_CID_FLASH_LED_MODE = 0x009c0901

/** The exposure mode in which the camera chooses both time and aperture. */
internal const val V4L2_EXPOSURE_AUTO = 0

/** The exposure mode in which both are set by hand. */
internal const val V4L2_EXPOSURE_MANUAL = 1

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
