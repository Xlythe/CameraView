package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.ControlException
import com.xlythe.camera.compose.ControlFailure

/**
 * A USB video class camera's control interface as the OS hands it over: its configuration
 * descriptor, and class requests on its default pipe. [IokitUvcDevice] is macOS's; the tests
 * stand a fake in its place.
 */
internal interface UvcDevice {
    /** The device's active configuration descriptor, with every interface's descriptors. */
    val configuration: ByteArray

    /**
     * Sends a class request to the interface and unit [index] names, as the USB video class
     * spec's section 4.2 lays them out, and returns how many bytes of [data] went either way.
     *
     * @throws ControlException where the device refuses it or is gone.
     */
    fun request(requestType: Int, request: Int, value: Int, index: Int, data: ByteArray): Int
}

/** Where a camera's controls are, from its VideoControl interface's descriptors. */
internal class UvcLayout(
    /** The VideoControl interface's number. */
    val interfaceNumber: Int,
    /** The camera terminal's ID, or null where it has none. */
    val cameraTerminal: Int?,
    /** Which camera terminal controls it has, a bit for each as the spec orders them. */
    val terminalControls: Long,
    /** The processing unit's ID, or null where it has none. */
    val processingUnit: Int?,
    /** Which processing unit controls it has, as [terminalControls] says. */
    val unitControls: Long,
) {
    companion object {
        /**
         * The layout [configuration] gives, a configuration descriptor, or null where it has no
         * VideoControl interface: a USB device that isn't a camera.
         */
        fun of(configuration: ByteArray): UvcLayout? {
            var interfaceNumber: Int? = null
            var inVideoControl = false
            var terminal: Int? = null
            var terminalControls = 0L
            var unit: Int? = null
            var unitControls = 0L
            var at = 0
            while (at + 2 <= configuration.size) {
                val length = configuration.byte(at)
                if (length < 2 || at + length > configuration.size) break
                when (configuration.byte(at + 1)) {
                    INTERFACE -> {
                        // The first VideoControl interface is the camera's; any other ends it.
                        if (interfaceNumber != null) inVideoControl = false
                        if (interfaceNumber == null && length >= 7 &&
                            configuration.byte(at + 5) == VIDEO_CLASS &&
                            configuration.byte(at + 6) == VIDEO_CONTROL) {
                            interfaceNumber = configuration.byte(at + 2)
                            inVideoControl = true
                        }
                    }
                    CS_INTERFACE -> if (inVideoControl) {
                        when (configuration.byte(at + 2)) {
                            VC_INPUT_TERMINAL -> if (terminal == null && length >= 15 &&
                                configuration.short(at + 4) == ITT_CAMERA) {
                                terminal = configuration.byte(at + 3)
                                terminalControls = configuration.bits(
                                    at + 15, minOf(configuration.byte(at + 14), length - 15))
                            }
                            VC_PROCESSING_UNIT -> if (unit == null && length >= 8) {
                                unit = configuration.byte(at + 3)
                                unitControls = configuration.bits(
                                    at + 8, minOf(configuration.byte(at + 7), length - 8))
                            }
                        }
                    }
                }
                at += length
            }
            return interfaceNumber?.let {
                UvcLayout(it, terminal, terminalControls, unit, unitControls)
            }
        }

        /** The unsigned byte at [at]. */
        private fun ByteArray.byte(at: Int): Int = this[at].toInt() and 0xFF

        /** The little-endian unsigned 16 bits at [at]. */
        private fun ByteArray.short(at: Int): Int = byte(at) or (byte(at + 1) shl 8)

        /** [count] little-endian bytes from [at], as a bitmap. */
        private fun ByteArray.bits(at: Int, count: Int): Long {
            var bits = 0L
            for (i in 0 until minOf(count, 8)) bits = bits or (byte(at + i).toLong() shl (8 * i))
            return bits
        }
    }
}

/**
 * A UVC camera's controls behind V4L2's IDs, as Linux's uvcvideo driver maps them, so
 * [V4l2CameraControl] drives a camera on macOS as it does on Linux. The units are UVC's, which
 * are V4L2's for these: exposure time in 100 µs steps, white balance in kelvin, and zoom and focus
 * in positions of the camera's own.
 *
 * UVC's automatic exposure mode is a bit per mode, which this turns into V4L2's menu: manual,
 * fully automatic, shutter priority and aperture priority.
 */
internal class UvcV4l2Controls(
    /** The camera. */
    private val device: UvcDevice,
    /** Where its controls are. */
    private val layout: UvcLayout,
) : V4l2Controls, AutoCloseable {
    /** Lets go of the camera's interface, where it holds one. */
    override fun close() {
        (device as? AutoCloseable)?.close()
    }

    override fun query(id: Int): V4l2Control? = try {
        queried(id)
    } catch (_: ControlException) {
        // A camera that lists a control but won't say its range is taken not to have it.
        null
    }

    /** [query]'s answer, which throws where the camera refuses a request. */
    private fun queried(id: Int): V4l2Control? {
        val control = control(id) ?: return null
        if (id == V4L2_CID_EXPOSURE_AUTO) {
            // GET_RES of the mode is the bitmap of the modes the camera has.
            val modes = read(control, GET_RES)
            val menu = AE_MODES.filterKeys { modes and it != 0 }.values.toSet()
            return if (menu.isEmpty()) null else V4l2Control(menu.min(), menu.max(), 1, menu)
        }
        if (control.size == 1 && control.boolean) return V4l2Control(0, 1, 1)
        val minimum = read(control, GET_MIN)
        val maximum = read(control, GET_MAX)
        val step = read(control, GET_RES).coerceAtLeast(1)
        return V4l2Control(minimum, maximum, step)
    }

    override fun get(id: Int): Int {
        val control = control(id) ?: throw ControlException(ControlFailure.Unsupported)
        val value = read(control, GET_CUR)
        return if (id == V4L2_CID_EXPOSURE_AUTO) AE_MODES[value] ?: V4L2_EXPOSURE_MANUAL else value
    }

    override fun set(id: Int, value: Int) {
        val control = control(id) ?: throw ControlException(ControlFailure.Unsupported)
        val raw = if (id == V4L2_CID_EXPOSURE_AUTO) {
            AE_MODES.entries.firstOrNull { it.value == value }?.key
                ?: throw ControlException(ControlFailure.Unsupported)
        } else {
            value
        }
        val data = ByteArray(control.size) { (raw ushr (8 * it)).toByte() }
        device.request(SET, SET_CUR, control.selector shl 8, index(control), data)
    }

    /** The UVC control behind V4L2's [id], where the camera has it. */
    private fun control(id: Int): UvcControl? {
        val control = CONTROLS[id] ?: return null
        val has = if (control.inTerminal) layout.terminalControls else layout.unitControls
        val unit = if (control.inTerminal) layout.cameraTerminal else layout.processingUnit
        return control.takeIf { unit != null && has and (1L shl control.bit) != 0L }
    }

    /** What [request] reads of [control]. */
    private fun read(control: UvcControl, request: Int): Int {
        val data = ByteArray(control.size)
        device.request(GET, request, control.selector shl 8, index(control), data)
        var value = 0
        for (i in data.indices) value = value or ((data[i].toInt() and 0xFF) shl (8 * i))
        return value
    }

    /** The request's wIndex: the control's unit, and the VideoControl interface. */
    private fun index(control: UvcControl): Int {
        val unit = if (control.inTerminal) layout.cameraTerminal else layout.processingUnit
        return (checkNotNull(unit) shl 8) or layout.interfaceNumber
    }

    /** One UVC control. */
    private class UvcControl(
        /** Whether it's the camera terminal's, rather than the processing unit's. */
        val inTerminal: Boolean,
        /** Its selector, as the spec's appendix A.9 numbers them. */
        val selector: Int,
        /** Its bit in its unit's bmControls. */
        val bit: Int,
        /** How many bytes its value takes, unsigned. */
        val size: Int,
        /** Whether it's on or off, with no range to ask for. */
        val boolean: Boolean = false,
    )

    private companion object {
        /** A class request to an interface that reads, bmRequestType 0xA1. */
        const val GET = 0xA1

        /** A class request to an interface that writes, bmRequestType 0x21. */
        const val SET = 0x21

        /** UVC's SET_CUR. */
        const val SET_CUR = 0x01

        /** UVC's GET_CUR. */
        const val GET_CUR = 0x81

        /** UVC's GET_MIN. */
        const val GET_MIN = 0x82

        /** UVC's GET_MAX. */
        const val GET_MAX = 0x83

        /** UVC's GET_RES: a control's step, or for the exposure mode, the modes it has. */
        const val GET_RES = 0x84

        /** The UVC controls behind the V4L2 IDs [V4l2CameraControl] uses, as uvcvideo maps them. */
        val CONTROLS = mapOf(
            V4L2_CID_EXPOSURE_AUTO to UvcControl(true, 0x02, 1, 1),
            V4L2_CID_EXPOSURE_ABSOLUTE to UvcControl(true, 0x04, 3, 4),
            V4L2_CID_FOCUS_ABSOLUTE to UvcControl(true, 0x06, 5, 2),
            V4L2_CID_ZOOM_ABSOLUTE to UvcControl(true, 0x0B, 9, 2),
            V4L2_CID_FOCUS_AUTO to UvcControl(true, 0x08, 17, 1, boolean = true),
            V4L2_CID_WHITE_BALANCE_TEMPERATURE to UvcControl(false, 0x0A, 6, 2),
            V4L2_CID_AUTO_WHITE_BALANCE to UvcControl(false, 0x0B, 12, 1, boolean = true),
            V4L2_CID_GAIN to UvcControl(false, 0x04, 9, 2),
        )

        /** UVC's exposure mode bits, and V4L2's menu item for each. */
        val AE_MODES = mapOf(
            1 to V4L2_EXPOSURE_MANUAL,
            2 to V4L2_EXPOSURE_AUTO,
            4 to V4L2_EXPOSURE_SHUTTER_PRIORITY,
            8 to V4L2_EXPOSURE_APERTURE_PRIORITY,
        )
    }
}

/** A configuration descriptor's interface descriptor type. */
private const val INTERFACE = 0x04

/** A class-specific interface descriptor's type. */
private const val CS_INTERFACE = 0x24

/** The video class's interface class. */
private const val VIDEO_CLASS = 0x0E

/** The VideoControl interface's subclass. */
private const val VIDEO_CONTROL = 0x01

/** An input terminal's descriptor subtype. */
private const val VC_INPUT_TERMINAL = 0x02

/** A processing unit's descriptor subtype. */
private const val VC_PROCESSING_UNIT = 0x05

/** A camera's input terminal type. */
private const val ITT_CAMERA = 0x0201
