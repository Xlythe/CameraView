package com.xlythe.camera.compose.media

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference

/**
 * The functions of libgstreamer-1.0 the desktop camera calls besides [GstLibrary]'s: the device
 * monitor, devices and their properties, and what a camera pipeline reports while it runs. Bound
 * from the same library as [GstLibrary], through [MediaRuntime.devices].
 */
internal interface GstDeviceLibrary : Library {
    fun gst_device_monitor_new(): Pointer?

    fun gst_device_monitor_add_filter(monitor: Pointer, classes: String?, caps: Pointer?): Int

    fun gst_device_monitor_start(monitor: Pointer): Boolean

    fun gst_device_monitor_stop(monitor: Pointer)

    fun gst_device_monitor_get_devices(monitor: Pointer): Pointer?

    fun gst_device_monitor_get_bus(monitor: Pointer): Pointer?

    fun gst_device_provider_factory_find(name: String): Pointer?

    fun gst_device_provider_factory_get_device_provider_type(factory: Pointer): Long

    fun gst_plugin_feature_load(feature: Pointer): Pointer?

    fun gst_device_provider_start(provider: Pointer): Boolean

    fun gst_device_provider_stop(provider: Pointer)

    fun gst_device_provider_get_devices(provider: Pointer): Pointer?

    fun gst_device_provider_get_bus(provider: Pointer): Pointer?

    fun gst_object_ref_sink(instance: Pointer): Pointer?

    fun gst_object_ref(instance: Pointer): Pointer

    fun gst_util_set_object_arg(instance: Pointer, name: String, value: String)

    fun gst_device_get_display_name(device: Pointer): Pointer?

    fun gst_device_get_device_class(device: Pointer): Pointer?

    fun gst_device_get_caps(device: Pointer): Pointer?

    fun gst_device_get_properties(device: Pointer): Pointer?

    fun gst_device_create_element(device: Pointer, name: String?): Pointer?

    fun gst_bin_add(bin: Pointer, element: Pointer): Boolean

    fun gst_parse_bin_from_description(
        description: String,
        ghostUnlinkedPads: Boolean,
        error: PointerByReference,
    ): Pointer?

    fun gst_element_link(source: Pointer, destination: Pointer): Boolean

    fun gst_structure_n_fields(structure: Pointer): Int

    fun gst_structure_nth_field_name(structure: Pointer, index: Int): String?

    fun gst_structure_get_string(structure: Pointer, field: String): Pointer?

    fun gst_structure_free(structure: Pointer)

    fun gst_message_parse_device_added(message: Pointer, device: PointerByReference)

    fun gst_message_parse_device_removed(message: Pointer, device: PointerByReference)

    fun gst_message_parse_device_changed(
        message: Pointer,
        device: PointerByReference,
        changed: PointerByReference,
    )
}

/** The functions of libglib-2.0 the desktop camera calls besides [GLibLibrary]'s. */
internal interface GLibDeviceLibrary : Library {
    fun g_list_free(list: Pointer?)

    fun g_quark_to_string(quark: Int): String?
}

/** What [GstDeviceLibrary]'s callers need of GStreamer's headers, besides [GstConstants]. */
internal object GstDeviceConstants {
    /** GST_MESSAGE_EXTENDED: the bit every newer message type sets. */
    private const val MESSAGE_EXTENDED = 1 shl 31

    /** GST_MESSAGE_DEVICE_ADDED. */
    const val MESSAGE_DEVICE_ADDED = MESSAGE_EXTENDED + 1

    /** GST_MESSAGE_DEVICE_REMOVED. */
    const val MESSAGE_DEVICE_REMOVED = MESSAGE_EXTENDED + 2

    /** GST_MESSAGE_DEVICE_CHANGED. */
    const val MESSAGE_DEVICE_CHANGED = MESSAGE_EXTENDED + 7

    /** GST_MESSAGE_ANY, which a bus filter passes everything with. */
    const val MESSAGE_ANY = -1

    /** GList.data. */
    const val LIST_DATA_OFFSET = 0L

    /** GList.next. */
    const val LIST_NEXT_OFFSET = 8L

    /** GError.domain, a quark. */
    const val ERROR_DOMAIN_OFFSET = 0L

    /** GError.code. */
    const val ERROR_CODE_OFFSET = 4L
}

/** The device and error functions of [this] runtime, bound once from its own libraries. */
internal val MediaRuntime.devices: DeviceBindings
    get() = DeviceBindings.of(this)

/** [GstDeviceLibrary] and [GLibDeviceLibrary], bound from one runtime's libraries. */
internal class DeviceBindings private constructor(
    /** libgstreamer-1.0's device functions. */
    val gst: GstDeviceLibrary,
    /** libglib-2.0's list and quark functions. */
    val glib: GLibDeviceLibrary,
) {
    companion object {
        /** Guards [bound]. */
        private val lock = Any()

        /** The bindings of the process's one runtime, once bound. */
        private var bound: Pair<MediaRuntime, DeviceBindings>? = null

        /** The bindings of [runtime], bound on first use. */
        fun of(runtime: MediaRuntime): DeviceBindings = synchronized(lock) {
            bound?.takeIf { it.first === runtime }?.second ?: run {
                val files = MediaRuntime.libraryFiles(runtime.platform, runtime.location)
                    ?: throw IllegalStateException("${runtime.location.description} has no libraries")
                val options = MediaRuntime.LIBRARY_OPTIONS
                DeviceBindings(
                    Native.load(files.gstreamer, GstDeviceLibrary::class.java, options),
                    Native.load(files.glib, GLibDeviceLibrary::class.java, options),
                ).also { bound = runtime to it }
            }
        }
    }
}
