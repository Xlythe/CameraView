package com.xlythe.camera.compose.desktop

import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.xlythe.camera.compose.ControlException
import com.xlythe.camera.compose.ControlFailure
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

/** One of a Windows camera's DirectShow properties: its range, as GetRange gives it. */
internal data class KsRange(
    /** The lowest value. */
    val minimum: Int,
    /** The highest value. */
    val maximum: Int,
    /** The step between values. */
    val step: Int,
    /** Whether the camera can set it by itself, CameraControl_Flags_Auto. */
    val auto: Boolean,
    /** Whether it can be set by hand, CameraControl_Flags_Manual. */
    val manual: Boolean,
)

/**
 * A Windows camera's IAMCameraControl and IAMVideoProcAmp, which its Media Foundation source
 * hands over: [MediaFoundationProperties] is the real one, and the tests stand a fake in its
 * place. A property is named by which of the two it's in and its number there, as strmif.h
 * numbers them.
 */
internal interface KsProperties {
    /** [property]'s range, or null where the camera hasn't it. */
    fun range(procAmp: Boolean, property: Int): KsRange?

    /** [property]'s value, and whether the camera sets it by itself now. */
    fun get(procAmp: Boolean, property: Int): Pair<Int, Boolean>

    /** Sets [property] to [value] by hand, or with [auto], has the camera set it by itself. */
    fun set(procAmp: Boolean, property: Int, value: Int, auto: Boolean)
}

/**
 * A Windows camera's DirectShow properties behind V4L2's IDs, so [V4l2CameraControl] drives it
 * as it does a camera on Linux. Windows hands a UVC camera's controls through as they are, so
 * zoom, focus and white balance keep their UVC values; its exposure is a power of two seconds,
 * which this turns into V4L2's 100 µs steps, the nearest power for a value set.
 *
 * Each property is automatic or set by hand by a flag, which this turns into V4L2's automatic
 * controls: the exposure's menu of automatic and manual, focus's and white balance's switches.
 */
internal class KsV4l2Controls(
    /** The camera's properties. */
    private val properties: KsProperties,
) : V4l2Controls, AutoCloseable {
    /** Releases the camera's properties, where they hold anything. */
    override fun close() {
        (properties as? AutoCloseable)?.close()
    }

    override fun query(id: Int): V4l2Control? = try {
        queried(id)
    } catch (_: ControlException) {
        // A property the camera won't give a range for is taken to be missing.
        null
    }

    /** [query]'s answer, which throws where the camera refuses. */
    private fun queried(id: Int): V4l2Control? = when (id) {
        V4L2_CID_EXPOSURE_AUTO -> exposure()?.takeIf { it.auto && it.manual }?.let {
            V4l2Control(
                V4L2_EXPOSURE_AUTO, V4L2_EXPOSURE_MANUAL, 1,
                setOf(V4L2_EXPOSURE_AUTO, V4L2_EXPOSURE_MANUAL))
        }
        V4L2_CID_EXPOSURE_ABSOLUTE -> exposure()?.takeIf { it.manual }?.let {
            V4l2Control(tenthsOfMillis(it.minimum), tenthsOfMillis(it.maximum), 1)
        }
        V4L2_CID_FOCUS_AUTO -> switch(false, CAMERA_CONTROL_FOCUS)
        V4L2_CID_AUTO_WHITE_BALANCE -> switch(true, PROC_AMP_WHITE_BALANCE)
        V4L2_CID_AUTOGAIN -> switch(true, PROC_AMP_GAIN)
        else -> PROPERTIES[id]?.let { (procAmp, property) ->
            properties.range(procAmp, property)?.takeIf { it.manual }?.let {
                V4l2Control(it.minimum, it.maximum, it.step.coerceAtLeast(1))
            }
        }
    }

    override fun get(id: Int): Int = when (id) {
        V4L2_CID_EXPOSURE_AUTO ->
            if (properties.get(false, CAMERA_CONTROL_EXPOSURE).second) V4L2_EXPOSURE_AUTO
            else V4L2_EXPOSURE_MANUAL
        V4L2_CID_EXPOSURE_ABSOLUTE ->
            tenthsOfMillis(properties.get(false, CAMERA_CONTROL_EXPOSURE).first)
        V4L2_CID_FOCUS_AUTO -> if (properties.get(false, CAMERA_CONTROL_FOCUS).second) 1 else 0
        V4L2_CID_AUTO_WHITE_BALANCE ->
            if (properties.get(true, PROC_AMP_WHITE_BALANCE).second) 1 else 0
        V4L2_CID_AUTOGAIN -> if (properties.get(true, PROC_AMP_GAIN).second) 1 else 0
        else -> {
            val (procAmp, property) =
                PROPERTIES[id] ?: throw ControlException(ControlFailure.Unsupported)
            properties.get(procAmp, property).first
        }
    }

    override fun set(id: Int, value: Int) {
        when (id) {
            V4L2_CID_EXPOSURE_AUTO -> {
                val now = properties.get(false, CAMERA_CONTROL_EXPOSURE).first
                properties.set(false, CAMERA_CONTROL_EXPOSURE, now, value != V4L2_EXPOSURE_MANUAL)
            }
            V4L2_CID_EXPOSURE_ABSOLUTE -> {
                val range = exposure() ?: throw ControlException(ControlFailure.Unsupported)
                val power = log2(value.coerceAtLeast(1) / TENTHS_PER_SECOND).roundToInt()
                properties.set(
                    false, CAMERA_CONTROL_EXPOSURE, power.coerceIn(range.minimum, range.maximum),
                    false)
            }
            V4L2_CID_FOCUS_AUTO -> setAuto(false, CAMERA_CONTROL_FOCUS, value != 0)
            V4L2_CID_AUTO_WHITE_BALANCE -> setAuto(true, PROC_AMP_WHITE_BALANCE, value != 0)
            V4L2_CID_AUTOGAIN -> setAuto(true, PROC_AMP_GAIN, value != 0)
            else -> {
                val (procAmp, property) =
                    PROPERTIES[id] ?: throw ControlException(ControlFailure.Unsupported)
                properties.set(procAmp, property, value, false)
            }
        }
    }

    /** The exposure's range, in powers of two seconds. */
    private fun exposure(): KsRange? = properties.range(false, CAMERA_CONTROL_EXPOSURE)

    /** A switch between automatic and by hand for [property], where it has both. */
    private fun switch(procAmp: Boolean, property: Int): V4l2Control? =
        properties.range(procAmp, property)?.takeIf { it.auto && it.manual }
            ?.let { V4l2Control(0, 1, 1) }

    /** Has the camera set [property] by itself, or holds it at its value by hand. */
    private fun setAuto(procAmp: Boolean, property: Int, auto: Boolean) {
        val now = properties.get(procAmp, property).first
        properties.set(procAmp, property, now, auto)
    }

    private companion object {
        /** 100 µs steps in a second. */
        const val TENTHS_PER_SECOND = 10_000.0

        /** strmif.h's CameraControl_Zoom. */
        const val CAMERA_CONTROL_ZOOM = 3

        /** strmif.h's CameraControl_Exposure: a power of two seconds. */
        const val CAMERA_CONTROL_EXPOSURE = 4

        /** strmif.h's CameraControl_Focus. */
        const val CAMERA_CONTROL_FOCUS = 6

        /** strmif.h's VideoProcAmp_WhiteBalance, in kelvin. */
        const val PROC_AMP_WHITE_BALANCE = 7

        /** strmif.h's VideoProcAmp_Gain, in the camera's own units. */
        const val PROC_AMP_GAIN = 9

        /** The properties behind V4L2's IDs that keep their values as they are. */
        val PROPERTIES = mapOf(
            V4L2_CID_ZOOM_ABSOLUTE to (false to CAMERA_CONTROL_ZOOM),
            V4L2_CID_FOCUS_ABSOLUTE to (false to CAMERA_CONTROL_FOCUS),
            V4L2_CID_WHITE_BALANCE_TEMPERATURE to (true to PROC_AMP_WHITE_BALANCE),
            V4L2_CID_GAIN to (true to PROC_AMP_GAIN),
        )

        /** A power of two seconds in 100 µs steps, at least one. */
        fun tenthsOfMillis(power: Int): Int =
            (2.0.pow(power) * TENTHS_PER_SECOND).roundToInt().coerceAtLeast(1)
    }
}

/**
 * A Windows camera's DirectShow properties through its Media Foundation source, which the
 * camera's symbolic link opens beside GStreamer's stream, as the Frame Server shares a camera.
 * COM runs on one thread of its own, in the multithreaded apartment, and the source and its two
 * interfaces are released by [close].
 *
 * The interfaces are COM tables of functions, called at the slots strmif.h and mfobjects.h give
 * them.
 */
internal class MediaFoundationProperties private constructor(
    /** The thread every COM call runs on. */
    private val com: ExecutorService,
    /** The source, IMFMediaSource*. */
    private val source: Pointer,
    /** Its IAMCameraControl*, or null where it has none. */
    private val cameraControl: Pointer?,
    /** Its IAMVideoProcAmp*, or null where it has none. */
    private val procAmp: Pointer?,
) : KsProperties, AutoCloseable {
    /** Whether [close] has released everything. Guarded by this object. */
    private var closed = false

    override fun range(procAmp: Boolean, property: Int): KsRange? = onCom {
        val target = target(procAmp) ?: return@onCom null
        val values = Memory(20).apply { clear() }
        val result = call(
            target, GET_RANGE, target, property, values, values.share(4), values.share(8),
            values.share(12), values.share(16))
        if (result < 0) return@onCom null
        val caps = values.getInt(16)
        KsRange(
            values.getInt(0), values.getInt(4), values.getInt(8),
            auto = caps and FLAGS_AUTO != 0, manual = caps and FLAGS_MANUAL != 0)
    }

    override fun get(procAmp: Boolean, property: Int): Pair<Int, Boolean> = onCom {
        val target = target(procAmp) ?: throw ControlException(ControlFailure.Unsupported)
        val value = IntByReference()
        val flags = IntByReference()
        check(call(target, GET, target, property, value.pointer, flags.pointer))
        value.value to (flags.value and FLAGS_AUTO != 0)
    }

    override fun set(procAmp: Boolean, property: Int, value: Int, auto: Boolean) = onCom {
        val target = target(procAmp) ?: throw ControlException(ControlFailure.Unsupported)
        check(call(target, SET, target, property, value, if (auto) FLAGS_AUTO else FLAGS_MANUAL))
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        com.submit {
            cameraControl?.let { call(it, RELEASE, it) }
            procAmp?.let { call(it, RELEASE, it) }
            call(source, SHUTDOWN, source)
            call(source, RELEASE, source)
        }
        com.shutdown()
    }

    /** The interface a property is in. */
    private fun target(procAmp: Boolean): Pointer? = if (procAmp) this.procAmp else cameraControl

    /** Runs [block] on the COM thread, while this is open. */
    private fun <T> onCom(block: () -> T): T {
        synchronized(this) {
            if (closed) throw ControlException(ControlFailure.CameraClosed)
        }
        return awaitOn(com, block)
    }

    /** The Media Foundation calls this makes. */
    internal interface Mfplat : Library {
        fun MFStartup(version: Int, flags: Int): Int
        fun MFCreateAttributes(attributes: PointerByReference, size: Int): Int
    }

    /** The Media Foundation call that opens a device. */
    internal interface Mf : Library {
        fun MFCreateDeviceSource(attributes: Pointer, source: PointerByReference): Int
    }

    /** The COM call that joins a thread to the multithreaded apartment. */
    internal interface Ole32 : Library {
        fun CoInitializeEx(reserved: Pointer?, coInit: Int): Int
    }

    /** A COM GUID, as it lies in memory. */
    @Structure.FieldOrder("bytes")
    internal class Guid(guid: ByteArray = ByteArray(16)) : Structure() {
        /** Its 16 bytes: the first three fields little-endian, as Windows stores them. */
        @JvmField var bytes: ByteArray = guid.copyOf()
    }

    internal companion object {
        /**
         * The properties of the camera at [symbolicLink], or null where Media Foundation can't
         * open it, or where it has neither interface.
         */
        fun open(symbolicLink: String): MediaFoundationProperties? {
            val com = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "CameraView-COM").apply { isDaemon = true }
            }
            val opened = try {
                awaitOn(com) { openOnCom(symbolicLink) }
            } catch (_: Throwable) {
                null
            }
            if (opened == null) {
                com.shutdown()
                return null
            }
            val (source, cameraControl, procAmp) = opened
            return MediaFoundationProperties(com, source, cameraControl, procAmp)
        }

        /** Opens the source and asks it for both interfaces, on the COM thread. */
        private fun openOnCom(symbolicLink: String): Triple<Pointer, Pointer?, Pointer?>? {
            val ole32 = Native.load("ole32", Ole32::class.java)
            val mfplat = Native.load("mfplat", Mfplat::class.java)
            val mf = Native.load("mf", Mf::class.java)
            if (ole32.CoInitializeEx(null, COINIT_MULTITHREADED) < 0) return null
            if (mfplat.MFStartup(MF_VERSION, MFSTARTUP_FULL) < 0) return null
            val attributes = PointerByReference()
            if (mfplat.MFCreateAttributes(attributes, 2) < 0) return null
            val store = attributes.value ?: return null
            try {
                if (call(store, SET_GUID, store, guid(SOURCE_TYPE).pointer, guid(VIDCAP).pointer) < 0 ||
                    call(store, SET_STRING, store, guid(SYMBOLIC_LINK).pointer, WString(symbolicLink)) < 0) {
                    return null
                }
                val source = PointerByReference()
                if (mf.MFCreateDeviceSource(store, source) < 0) return null
                val opened = source.value ?: return null
                val cameraControl = queryInterface(opened, CAMERA_CONTROL)
                val procAmp = queryInterface(opened, VIDEO_PROC_AMP)
                if (cameraControl == null && procAmp == null) {
                    call(opened, SHUTDOWN, opened)
                    call(opened, RELEASE, opened)
                    return null
                }
                return Triple(opened, cameraControl, procAmp)
            } finally {
                call(store, RELEASE, store)
            }
        }

        /** [unknown]'s interface [iid], or null where it has none. */
        private fun queryInterface(unknown: Pointer, iid: ByteArray): Pointer? {
            val wanted = PointerByReference()
            return if (call(unknown, QUERY_INTERFACE, unknown, guid(iid).pointer, wanted.pointer) >= 0) {
                wanted.value
            } else {
                null
            }
        }

        /** [bytes] as a GUID in memory. */
        private fun guid(bytes: ByteArray): Guid = Guid(bytes).also { it.write() }

        /** Calls slot [slot] of [com]'s table with [arguments], and returns its HRESULT. */
        private fun call(com: Pointer, slot: Int, vararg arguments: Any): Int {
            val table = com.getPointer(0)
            return Function.getFunction(table.getPointer(slot.toLong() * Native.POINTER_SIZE))
                .invokeInt(arguments)
        }

        /** Throws [ControlException] for a failed HRESULT. */
        private fun check(result: Int) {
            if (result < 0) {
                throw ControlException(
                    ControlFailure.Unsupported,
                    IllegalStateException("HRESULT 0x%08x".format(result)))
            }
        }

        /** Runs [block] on [executor] and returns what it returns, or throws what it threw. */
        private fun <T> awaitOn(executor: ExecutorService, block: () -> T): T = try {
            executor.submit(Callable { block() }).get()
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }

        /** IUnknown's QueryInterface slot. */
        private const val QUERY_INTERFACE = 0

        /** IUnknown's Release slot. */
        private const val RELEASE = 2

        /** IAMCameraControl's and IAMVideoProcAmp's GetRange slot. */
        private const val GET_RANGE = 3

        /** Their Set slot. */
        private const val SET = 4

        /** Their Get slot. */
        private const val GET = 5

        /** IMFAttributes's SetGUID slot. */
        private const val SET_GUID = 24

        /** IMFAttributes's SetString slot. */
        private const val SET_STRING = 25

        /** IMFMediaSource's Shutdown slot, after IMFMediaEventGenerator's four and its own five. */
        private const val SHUTDOWN = 12

        /** CameraControl_Flags_Auto, and VideoProcAmp_Flags_Auto. */
        private const val FLAGS_AUTO = 0x1

        /** CameraControl_Flags_Manual, and VideoProcAmp_Flags_Manual. */
        private const val FLAGS_MANUAL = 0x2

        /** COINIT_MULTITHREADED. */
        private const val COINIT_MULTITHREADED = 0x0

        /** MF_VERSION, as mfapi.h builds it for Windows 7 and later. */
        private const val MF_VERSION = 0x00020070

        /** MFSTARTUP_FULL. */
        private const val MFSTARTUP_FULL = 0

        /** MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE, c60ac5fe-252a-478f-a0ef-bc8fa5f7cad3. */
        private val SOURCE_TYPE = guidBytes("c60ac5fe", "252a", "478f", "a0efbc8fa5f7cad3")

        /** MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_GUID, 8ac3587a-4ae7-42d8-99e0-0a6013eef90f. */
        private val VIDCAP = guidBytes("8ac3587a", "4ae7", "42d8", "99e00a6013eef90f")

        /** MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_SYMBOLIC_LINK. */
        private val SYMBOLIC_LINK = guidBytes("58f0aad8", "22bf", "4f8a", "bb3dd2c4978c6e2f")

        /** IID_IAMCameraControl, C6E13370-30AC-11d0-A18C-00A0C9118956. */
        private val CAMERA_CONTROL = guidBytes("c6e13370", "30ac", "11d0", "a18c00a0c9118956")

        /** IID_IAMVideoProcAmp, C6E13360-30AC-11d0-A18C-00A0C9118956. */
        private val VIDEO_PROC_AMP = guidBytes("c6e13360", "30ac", "11d0", "a18c00a0c9118956")

        /** A GUID's bytes as Windows lays them out: three little-endian fields, then eight bytes. */
        internal fun guidBytes(data1: String, data2: String, data3: String, data4: String): ByteArray {
            fun littleEndian(hex: String) =
                hex.chunked(2).map { it.toInt(16).toByte() }.reversed()
            val tail = data4.chunked(2).map { it.toInt(16).toByte() }
            return (littleEndian(data1) + littleEndian(data2) + littleEndian(data3) + tail)
                .toByteArray()
        }
    }
}
