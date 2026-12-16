package com.xlythe.camera.compose.desktop

import com.sun.jna.LastErrorException
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import com.xlythe.camera.compose.ControlException
import com.xlythe.camera.compose.ControlFailure
import com.xlythe.camera.compose.InterruptionReason
import com.xlythe.camera.compose.UnavailableReason

/** The calls of the C library the V4L2 controls make. */
internal interface LinuxLibC : Library {
    @Throws(LastErrorException::class)
    fun open(path: String, flags: Int): Int

    @Throws(LastErrorException::class)
    fun ioctl(fd: Int, request: NativeLong, argument: Pointer): Int

    fun close(fd: Int): Int
}

/**
 * A V4L2 camera's controls through its device node, opened apart from the stream: V4L2 lets
 * several opens of one node share its controls, so this works beside GStreamer's v4l2src.
 *
 * A control may be set on the session's thread while the provider closes the camera on its own,
 * so the node is used and closed under one lock: once closed, its number may name another file.
 */
internal class LinuxV4l2Controls private constructor(
    /** The device node, open until [close]. */
    private val fd: Int,
) : V4l2Controls, AutoCloseable {
    /** Whether [fd] is closed. Guarded by this object. */
    private var closed = false

    override fun query(id: Int): V4l2Control? {
        val query = Memory(QUERYCTRL_SIZE.toLong()).apply { clear() }
        query.setInt(0, id)
        if (!call(VIDIOC_QUERYCTRL, query, missing = true)) return null
        if (query.getInt(QUERYCTRL_FLAGS) and V4L2_CTRL_FLAG_DISABLED != 0) return null
        val minimum = query.getInt(QUERYCTRL_MINIMUM)
        val maximum = query.getInt(QUERYCTRL_MAXIMUM)
        val menu = when (query.getInt(QUERYCTRL_TYPE)) {
            V4L2_CTRL_TYPE_MENU, V4L2_CTRL_TYPE_INTEGER_MENU ->
                (minimum..maximum).filter { menuHas(id, it) }.toSet()
            else -> emptySet()
        }
        return V4l2Control(minimum, maximum, query.getInt(QUERYCTRL_STEP), menu)
    }

    override fun get(id: Int): Int {
        val control = Memory(CONTROL_SIZE.toLong()).apply { clear() }
        control.setInt(0, id)
        call(VIDIOC_G_CTRL, control)
        return control.getInt(4)
    }

    override fun set(id: Int, value: Int) {
        val control = Memory(CONTROL_SIZE.toLong()).apply { clear() }
        control.setInt(0, id)
        control.setInt(4, value)
        call(VIDIOC_S_CTRL, control)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        libc.close(fd)
    }

    /** Whether menu control [id] offers item [index], which a menu can skip. */
    private fun menuHas(id: Int, index: Int): Boolean {
        val item = Memory(QUERYMENU_SIZE.toLong()).apply { clear() }
        item.setInt(0, id)
        item.setInt(4, index)
        return call(VIDIOC_QUERYMENU, item, missing = true)
    }

    /**
     * Makes [request] with [argument], and returns whether the driver took it. Where [missing],
     * the driver's EINVAL means there's no such control or item, and gives false; any other
     * refusal throws [ControlException].
     */
    @Synchronized
    private fun call(request: Long, argument: Pointer, missing: Boolean = false): Boolean {
        if (closed) throw ControlException(ControlFailure.CameraClosed)
        return try {
            libc.ioctl(fd, NativeLong(request), argument)
            true
        } catch (error: LastErrorException) {
            if (missing && error.errorCode == EINVAL) false else throw failureOf(error)
        }
    }

    companion object {
        /** The C library, loaded the first time a camera's controls are opened. */
        private val libc: LinuxLibC by lazy { Native.load("c", LinuxLibC::class.java) }

        /**
         * The controls of the V4L2 device at [path], or null where it can't be opened or isn't a
         * V4L2 device.
         */
        fun open(path: String): LinuxV4l2Controls? {
            val fd = try {
                libc.open(path, O_RDWR or O_CLOEXEC)
            } catch (_: LastErrorException) {
                return null
            }
            val capability = Memory(CAPABILITY_SIZE.toLong()).apply { clear() }
            return try {
                libc.ioctl(fd, NativeLong(VIDIOC_QUERYCAP), capability)
                LinuxV4l2Controls(fd)
            } catch (_: LastErrorException) {
                libc.close(fd)
                null
            }
        }

        /** What the driver's refusal [error] means for the control asked for. */
        private fun failureOf(error: LastErrorException) = ControlException(
            when (error.errorCode) {
                // The node is gone with its camera.
                ENODEV, ENXIO -> ControlFailure.CameraClosed
                // Another app is using the camera in a way that holds the control.
                EBUSY -> ControlFailure.Unavailable(
                    UnavailableReason.Interrupted(InterruptionReason.IN_USE_BY_ANOTHER_APP))
                // Inactive in the camera's present mode, such as an exposure time while the
                // exposure is automatic.
                EACCES -> ControlFailure.Unavailable(UnavailableReason.Combination)
                else -> ControlFailure.Unsupported
            },
            error,
        )
    }
}

/**
 * The controls of the camera [record] lists, behind V4L2's IDs: a Linux device node's own, from
 * v4l2src's listing or PipeWire's of a node that wraps one; a USB camera's UVC controls through
 * IOKit on macOS; and a camera's DirectShow properties through Media Foundation on Windows. Null
 * where the camera has none of these, or they won't open.
 */
internal fun v4l2ControlsOf(record: DeviceRecord): V4l2Controls? = try {
    when (SourceApi.of(record)) {
        SourceApi.V4L2 -> record.properties["device.path"]?.let(LinuxV4l2Controls::open)
        SourceApi.PIPEWIRE -> record.properties["api.v4l2.path"]?.let(LinuxV4l2Controls::open)
        SourceApi.AVFOUNDATION -> record.properties["avf.unique_id"]?.let(::macUvcControls)
        SourceApi.MEDIA_FOUNDATION, SourceApi.KERNEL_STREAMING ->
            record.properties["device.path"]?.let(MediaFoundationProperties::open)
                ?.let(::KsV4l2Controls)
        else -> null
    }
} catch (_: LinkageError) {
    // An OS library that isn't there, as on a machine the camera's API doesn't run on.
    null
}

/** The UVC controls of the USB camera AVFoundation names [uniqueId], through IOKit. */
private fun macUvcControls(uniqueId: String): V4l2Controls? {
    val device = IokitUvcDevice.open(uniqueId) ?: return null
    val layout = UvcLayout.of(device.configuration)
    if (layout == null) {
        device.close()
        return null
    }
    return UvcV4l2Controls(device, layout)
}

/**
 * Whether [record] is a Mac camera that isn't a USB one, such as a Mac's own FaceTime camera or
 * an iPhone's as a Continuity Camera: macOS lets no app set such a camera's exposure, focus or
 * white balance, which AVFoundation offers only on iOS and IOKit only for USB cameras.
 */
internal fun isMacCameraWithoutUsb(record: DeviceRecord): Boolean =
    SourceApi.of(record) == SourceApi.AVFOUNDATION &&
        record.properties["avf.unique_id"]?.startsWith("0x") != true

/** A V4L2 request number, as linux/ioctl.h's _IOC builds it on x86-64 and arm64. */
internal fun ioc(direction: Int, number: Int, size: Int): Long =
    (direction.toLong() shl 30) or (size.toLong() shl 16) or ('V'.code.toLong() shl 8) or
        number.toLong()

/** _IOC_READ, a request the driver writes into. */
private const val IOC_READ = 2

/** _IOC_READ | _IOC_WRITE, a request both sides write into. */
private const val IOC_READ_WRITE = 3

/** The size of struct v4l2_capability. */
internal const val CAPABILITY_SIZE = 104

/** The size of struct v4l2_queryctrl. */
internal const val QUERYCTRL_SIZE = 68

/** The size of struct v4l2_control. */
internal const val CONTROL_SIZE = 8

/** The size of struct v4l2_querymenu, which is packed. */
internal const val QUERYMENU_SIZE = 44

/** Says what a device node is. */
internal val VIDIOC_QUERYCAP = ioc(IOC_READ, 0, CAPABILITY_SIZE)

/** Reads a control's value. */
internal val VIDIOC_G_CTRL = ioc(IOC_READ_WRITE, 27, CONTROL_SIZE)

/** Sets a control's value. */
internal val VIDIOC_S_CTRL = ioc(IOC_READ_WRITE, 28, CONTROL_SIZE)

/** Describes a control. */
internal val VIDIOC_QUERYCTRL = ioc(IOC_READ_WRITE, 36, QUERYCTRL_SIZE)

/** Describes one item of a menu control. */
internal val VIDIOC_QUERYMENU = ioc(IOC_READ_WRITE, 37, QUERYMENU_SIZE)

/** Where struct v4l2_queryctrl keeps the control's type. */
private const val QUERYCTRL_TYPE = 4L

/** Where it keeps the lowest value, after the 32-byte name. */
private const val QUERYCTRL_MINIMUM = 40L

/** Where it keeps the highest value. */
private const val QUERYCTRL_MAXIMUM = 44L

/** Where it keeps the step. */
private const val QUERYCTRL_STEP = 48L

/** Where it keeps the flags, after the default. */
private const val QUERYCTRL_FLAGS = 56L

/** A control the driver lists but has turned off. */
private const val V4L2_CTRL_FLAG_DISABLED = 0x0001

/** A menu of named items. */
private const val V4L2_CTRL_TYPE_MENU = 3

/** A menu of numbers. */
private const val V4L2_CTRL_TYPE_INTEGER_MENU = 9

/** open's read and write access. */
private const val O_RDWR = 2

/** open's flag keeping the node out of processes the app starts. */
private const val O_CLOEXEC = 0x80000

/** No such device or address. */
private const val ENXIO = 6

/** Permission denied, which V4L2 gives for an inactive control. */
private const val EACCES = 13

/** Device or resource busy. */
private const val EBUSY = 16

/** No such device. */
private const val ENODEV = 19

/** Invalid argument, which V4L2 gives for a control or item that isn't there. */
private const val EINVAL = 22
