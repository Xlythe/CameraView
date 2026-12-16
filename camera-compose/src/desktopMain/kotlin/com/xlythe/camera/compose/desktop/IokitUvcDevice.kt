package com.xlythe.camera.compose.desktop

import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.xlythe.camera.compose.ControlException
import com.xlythe.camera.compose.ControlFailure

/**
 * A USB camera's VideoControl interface on macOS, through IOKit's USB device and interface
 * plug-ins, as macOS's own camera apps reach a webcam's controls: class requests on the
 * interface's default pipe, beside AVFoundation's stream. Since macOS 12 the system's UVC driver
 * holds the interface, and IOKit lets those requests through without opening it.
 *
 * The plug-ins are COM-style tables of functions, called here at the offsets IOUSBLib.h gives
 * them on 64-bit macOS. A camera that goes away fails its requests with [ControlFailure.CameraClosed].
 */
internal class IokitUvcDevice private constructor(
    /** The device's plug-in, IOUSBDeviceInterface**, until [close]. */
    private val device: Pointer,
    /** The VideoControl interface's plug-in, IOUSBInterfaceInterface**, until [close]. */
    private val videoControl: Pointer,
    override val configuration: ByteArray,
) : UvcDevice, AutoCloseable {
    /** Whether [close] has released the plug-ins. Guarded by this object. */
    private var closed = false

    @Synchronized
    override fun request(requestType: Int, request: Int, value: Int, index: Int, data: ByteArray): Int {
        if (closed) throw ControlException(ControlFailure.CameraClosed)
        val buffer = Memory(data.size.coerceAtLeast(1).toLong())
        buffer.write(0, data, 0, data.size)
        val call = DevRequest().apply {
            bmRequestType = requestType.toByte()
            bRequest = request.toByte()
            wValue = value.toShort()
            wIndex = index.toShort()
            wLength = data.size.toShort()
            pData = buffer
        }
        call.write()
        // The default pipe, 0. Small integers go as Ints, which JNA passes as the ABI wants.
        val result = invoke(videoControl, INTERFACE_CONTROL_REQUEST, videoControl, 0, call.pointer)
        if (result != 0) {
            throw ControlException(
                ControlFailure.Unsupported,
                IllegalStateException("UVC request 0x%x failed: 0x%x".format(request, result)))
        }
        call.read()
        buffer.read(0, data, 0, data.size)
        return call.wLenDone
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        invoke(videoControl, RELEASE, videoControl)
        invoke(device, RELEASE, device)
    }

    /** IOUSBDevRequest, as IOUSBLib.h lays it out. */
    @Structure.FieldOrder("bmRequestType", "bRequest", "wValue", "wIndex", "wLength", "pData", "wLenDone")
    internal class DevRequest : Structure() {
        /** The request's direction, type and recipient. */
        @JvmField var bmRequestType: Byte = 0

        /** The request. */
        @JvmField var bRequest: Byte = 0

        /** Its value: a UVC control's selector, shifted up a byte. */
        @JvmField var wValue: Short = 0

        /** Its index: the unit and the interface. */
        @JvmField var wIndex: Short = 0

        /** How many bytes [pData] holds. */
        @JvmField var wLength: Short = 0

        /** The bytes sent or read. */
        @JvmField var pData: Pointer? = null

        /** How many bytes went, once it's done. */
        @JvmField var wLenDone: Int = 0
    }

    /** IOUSBFindInterfaceRequest, which matches interfaces by class. */
    @Structure.FieldOrder("bInterfaceClass", "bInterfaceSubClass", "bInterfaceProtocol", "bAlternateSetting")
    internal class FindInterface : Structure() {
        /** The interface class to match. */
        @JvmField var bInterfaceClass: Short = 0

        /** The subclass to match. */
        @JvmField var bInterfaceSubClass: Short = 0

        /** Any protocol. */
        @JvmField var bInterfaceProtocol: Short = DONT_CARE

        /** Any alternate setting. */
        @JvmField var bAlternateSetting: Short = DONT_CARE
    }

    /** The IOKit calls this makes. */
    internal interface IoKit : Library {
        fun IOServiceMatching(name: String): Pointer?
        fun IOServiceGetMatchingServices(mainPort: Int, matching: Pointer, existing: IntByReference): Int
        fun IOIteratorNext(iterator: Int): Int
        fun IOObjectRelease(objectId: Int): Int
        fun IOCreatePlugInInterfaceForService(
            service: Int,
            pluginType: Pointer,
            interfaceType: Pointer,
            plugin: PointerByReference,
            score: IntByReference,
        ): Int
    }

    /** The CoreFoundation calls this makes, for IOKit's UUIDs. */
    internal interface CoreFoundation : Library {
        fun CFStringCreateWithCString(allocator: Pointer?, string: String, encoding: Int): Pointer
        fun CFUUIDCreateFromString(allocator: Pointer?, string: Pointer): Pointer
        fun CFRelease(cf: Pointer)
    }

    internal companion object {
        /** IOKit, loaded on first use, on macOS only. */
        private val ioKit: IoKit by lazy { Native.load("IOKit", IoKit::class.java) }

        /** CoreFoundation, loaded on first use. */
        private val cf: CoreFoundation by lazy {
            Native.load("CoreFoundation", CoreFoundation::class.java)
        }

        /**
         * Every USB device's location, vendor and product IDs, configuration descriptor and, for
         * a hub, its interface's number, for checking the plug-ins against the devices a machine
         * has, camera or not, without sending any of them a request.
         */
        fun describeDevices(): List<String> = buildList {
            eachDevice { device ->
                val location = IntByReference()
                val vendor = shortOf(device, DEVICE_GET_VENDOR)
                val product = shortOf(device, DEVICE_GET_PRODUCT)
                invoke(device, DEVICE_GET_LOCATION_ID, device, location.pointer)
                val configuration = configurationOf(device)
                val hub = interfaceOf(device, HUB_CLASS, 0)?.let { hub ->
                    try {
                        val number = Memory(1)
                        invoke(hub, INTERFACE_GET_NUMBER, hub, number)
                        number.getByte(0).toInt() and 0xFF
                    } finally {
                        invoke(hub, RELEASE, hub)
                    }
                }
                add(
                    "0x%x %04x:%04x, %d-byte configuration, %s, %s".format(
                        location.value, vendor, product, configuration?.size ?: 0,
                        if (configuration?.let(UvcLayout::of) != null) "a camera" else "no camera",
                        hub?.let { "hub interface $it" } ?: "no hub interface"))
                false
            }
        }

        /**
         * The camera AVFoundation names [uniqueId], where it's a USB camera with a VideoControl
         * interface, or null where it isn't one: its unique ID is "0x", its USB location and its
         * vendor and product IDs, in hex, as macOS writes them for a USB camera.
         */
        fun open(uniqueId: String): IokitUvcDevice? {
            if (!uniqueId.startsWith("0x")) return null
            var found: IokitUvcDevice? = null
            eachDevice { device ->
                val location = IntByReference()
                invoke(device, DEVICE_GET_LOCATION_ID, device, location.pointer)
                val name = "0x%x%04x%04x".format(
                    location.value, shortOf(device, DEVICE_GET_VENDOR),
                    shortOf(device, DEVICE_GET_PRODUCT))
                if (!name.equals(uniqueId, ignoreCase = true)) return@eachDevice false
                val configuration = configurationOf(device) ?: return@eachDevice true
                val videoControl = interfaceOf(device, VIDEO_CLASS, VIDEO_CONTROL_SUBCLASS)
                    ?: return@eachDevice true
                // Kept past eachDevice, which releases the device's plug-in once this returns.
                invoke(device, ADD_REF, device)
                found = IokitUvcDevice(device, videoControl, configuration)
                true
            }
            return found
        }

        /**
         * Runs [block] with each USB device's plug-in, releasing it after, until [block] returns
         * true.
         */
        private fun eachDevice(block: (Pointer) -> Boolean) {
            val matching = ioKit.IOServiceMatching(USB_DEVICE) ?: return
            val iterator = IntByReference()
            // IOServiceGetMatchingServices takes the matching dictionary's reference.
            if (ioKit.IOServiceGetMatchingServices(MAIN_PORT, matching, iterator) != 0) return
            try {
                while (true) {
                    val service = ioKit.IOIteratorNext(iterator.value)
                    if (service == 0) return
                    val device = try {
                        plugInOf(service, DEVICE_USER_CLIENT, DEVICE_INTERFACE)
                    } finally {
                        ioKit.IOObjectRelease(service)
                    }
                    if (device == null) continue
                    val done = try {
                        block(device)
                    } finally {
                        invoke(device, RELEASE, device)
                    }
                    if (done) return
                }
            } finally {
                ioKit.IOObjectRelease(iterator.value)
            }
        }

        /** [device]'s active configuration descriptor, copied out. */
        private fun configurationOf(device: Pointer): ByteArray? {
            val descriptor = PointerByReference()
            if (invoke(device, DEVICE_GET_CONFIGURATION, device, 0, descriptor.pointer) != 0) {
                return null
            }
            val start = descriptor.value ?: return null
            // wTotalLength, the third and fourth bytes, is the whole configuration's.
            val total = (start.getByte(2).toInt() and 0xFF) or ((start.getByte(3).toInt() and 0xFF) shl 8)
            return start.getByteArray(0, total)
        }

        /** The plug-in of [device]'s first interface of [cls] and [subclass], if it has one. */
        private fun interfaceOf(device: Pointer, cls: Short, subclass: Short): Pointer? {
            val find = FindInterface().apply {
                bInterfaceClass = cls
                bInterfaceSubClass = subclass
            }
            find.write()
            val iterator = IntByReference()
            if (invoke(device, DEVICE_CREATE_INTERFACE_ITERATOR, device, find.pointer, iterator.pointer) != 0) {
                return null
            }
            try {
                val service = ioKit.IOIteratorNext(iterator.value)
                if (service == 0) return null
                return try {
                    plugInOf(service, INTERFACE_USER_CLIENT, INTERFACE_INTERFACE)
                } finally {
                    ioKit.IOObjectRelease(service)
                }
            } finally {
                ioKit.IOObjectRelease(iterator.value)
            }
        }

        /**
         * The interface [interfaceId] of [service]'s user client [clientType], through IOKit's
         * CFPlugIn, or null where it has none.
         */
        private fun plugInOf(service: Int, clientType: ByteArray, interfaceId: ByteArray): Pointer? {
            val plugin = PointerByReference()
            val score = IntByReference()
            if (ioKit.IOCreatePlugInInterfaceForService(
                    service, uuid(clientType), uuid(PLUGIN_INTERFACE), plugin, score) != 0) {
                return null
            }
            val plugInInterface = plugin.value ?: return null
            try {
                val wanted = PointerByReference()
                // CFUUIDBytes by value: 16 bytes go in two registers, as two 64-bit integers
                // loaded from them would, on arm64 and x86-64 alike.
                val result = invoke(
                    plugInInterface, PLUGIN_QUERY_INTERFACE, plugInInterface,
                    interfaceId.longAt(0), interfaceId.longAt(8), wanted.pointer)
                return if (result == 0) wanted.value else null
            } finally {
                invoke(plugInInterface, RELEASE, plugInInterface)
            }
        }

        /** The 16-bit value a device getter at [offset] writes. */
        private fun shortOf(device: Pointer, offset: Long): Int {
            val value = Memory(2)
            invoke(device, offset, device, value)
            return value.getShort(0).toInt() and 0xFFFF
        }

        /**
         * A CFUUID with [bytes], made once for each and kept, as IOKit's own constants are.
         * IOKit compares UUIDs by value, so it needn't be the constant itself.
         */
        private fun uuid(bytes: ByteArray): Pointer = synchronized(uuids) {
            uuids.getOrPut(bytes.toList()) {
                val hex = bytes.joinToString("") { "%02X".format(it) }
                val text = listOf(0..8, 8..12, 12..16, 16..20, 20..32)
                    .joinToString("-") { hex.substring(it.first, it.last) }
                val string = cf.CFStringCreateWithCString(null, text, UTF8)
                try {
                    cf.CFUUIDCreateFromString(null, string)
                } finally {
                    cf.CFRelease(string)
                }
            }
        }

        /** The CFUUIDs made so far, by their bytes. Guarded by itself. */
        private val uuids = mutableMapOf<List<Byte>, Pointer>()

        /** The little-endian 64 bits of this from [at]. */
        private fun ByteArray.longAt(at: Int): Long {
            var value = 0L
            for (i in 7 downTo 0) value = (value shl 8) or (this[at + i].toLong() and 0xFF)
            return value
        }

        /** kCFStringEncodingUTF8. */
        private const val UTF8 = 0x08000100

        /** Calls the function at [offset] in the table [plugIn] points to, with [arguments]. */
        private fun invoke(plugIn: Pointer, offset: Long, vararg arguments: Any): Int {
            val table = plugIn.getPointer(0)
            return Function.getFunction(table.getPointer(offset)).invokeInt(arguments)
        }

        /** IOServiceMatching's class for a USB device. */
        private const val USB_DEVICE = "IOUSBDevice"

        /** kIOMainPortDefault. */
        private const val MAIN_PORT = 0

        /** kIOUSBFindInterfaceDontCare. */
        private const val DONT_CARE: Short = -1

        /** The video class's interface class. */
        private const val VIDEO_CLASS: Short = 0x0E

        /** The VideoControl interface's subclass. */
        private const val VIDEO_CONTROL_SUBCLASS: Short = 0x01

        /** A hub's interface class. */
        private const val HUB_CLASS: Short = 0x09

        /** QueryInterface's offset in IOCFPlugInInterface. */
        private const val PLUGIN_QUERY_INTERFACE = 8L

        /** AddRef's offset in every plug-in's table. */
        private const val ADD_REF = 16L

        /** Release's offset in every plug-in's table. */
        private const val RELEASE = 24L

        /** IOUSBDeviceInterface's GetDeviceVendor. */
        private const val DEVICE_GET_VENDOR = 104L

        /** IOUSBDeviceInterface's GetDeviceProduct. */
        private const val DEVICE_GET_PRODUCT = 112L

        /** IOUSBDeviceInterface's GetLocationID. */
        private const val DEVICE_GET_LOCATION_ID = 160L

        /** IOUSBDeviceInterface's GetConfigurationDescriptorPtr. */
        private const val DEVICE_GET_CONFIGURATION = 168L

        /** IOUSBDeviceInterface's CreateInterfaceIterator. */
        private const val DEVICE_CREATE_INTERFACE_ITERATOR = 224L

        /** IOUSBInterfaceInterface's GetInterfaceNumber. */
        private const val INTERFACE_GET_NUMBER = 136L

        /** IOUSBInterfaceInterface's ControlRequest. */
        private const val INTERFACE_CONTROL_REQUEST = 192L

        /** kIOUSBDeviceUserClientTypeID. */
        private val DEVICE_USER_CLIENT = bytes("9dc7b7809ec011d4a54f000a27052861")

        /** kIOUSBInterfaceUserClientTypeID. */
        private val INTERFACE_USER_CLIENT = bytes("2d9786c69ef311d4ad51000a27052861")

        /** kIOCFPlugInInterfaceID. */
        private val PLUGIN_INTERFACE = bytes("c244e858109c11d491d40050e4c6426f")

        /** kIOUSBDeviceInterfaceID. */
        private val DEVICE_INTERFACE = bytes("5c8187d09ef311d48b45000a27052861")

        /** kIOUSBInterfaceInterfaceID. */
        private val INTERFACE_INTERFACE = bytes("73c97ae89ef311d4b1d0000a27052861")

        /** [hex]'s bytes. */
        private fun bytes(hex: String): ByteArray =
            ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
