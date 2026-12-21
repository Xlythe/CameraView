package com.xlythe.camera.compose.desktop

import com.sun.jna.Pointer
import com.xlythe.camera.compose.media.DBusBindings
import com.xlythe.camera.compose.media.MediaRuntime
import com.xlythe.camera.compose.media.devices
import java.io.File
import java.io.IOException

/**
 * Where a [GstDeviceSource] learns of the feeds of v4l2loopback's devices, which GStreamer's
 * V4L2 monitor can't: such a device offers only output until a producer feeds it, and then only
 * capture, as a virtual camera such as OBS's does, but the kernel tells udev of neither. So the
 * monitor goes on listing it as it was when the monitor started.
 */
internal interface LoopbackWatch {
    /**
     * Each loopback device's node, such as /dev/video40, with what it's fed now: its format, or
     * empty where nothing feeds it. Cheap, as it's read twice a second.
     */
    fun feeds(): Map<String, String>

    /** New references to the V4L2 devices GStreamer finds now, each probed afresh. */
    fun probe(): List<Pointer>
}

/** Linux's loopback devices, through sysfs and a V4L2 device provider of the watch's own. */
internal class V4l2Loopbacks(
    /** The runtime the provider is made on. */
    private val runtime: MediaRuntime,
    /** The root of the file system, which tests replace. */
    private val root: File = File("/"),
) : LoopbackWatch {
    override fun feeds(): Map<String, String> {
        // Without the module, as nearly everywhere, one look says there's nothing to read.
        if (!File(root, "sys/module/v4l2loopback").isDirectory) return emptyMap()
        val nodes = File(root, "sys/class/video4linux").listFiles() ?: return emptyMap()
        return nodes.sortedBy { it.name }.mapNotNull { node ->
            // Of the V4L2 devices, only v4l2loopback's have a format in sysfs.
            val format = File(node, "format")
            if (format.isFile) "/dev/${node.name}" to read(format) else null
        }.toMap()
    }

    override fun probe(): List<Pointer> {
        val gst = runtime.devices.gst
        val factory = gst.gst_device_provider_factory_find(V4L2_PROVIDER) ?: return emptyList()
        val loaded = gst.gst_plugin_feature_load(factory)
        runtime.gst.gst_object_unref(factory)
        if (loaded == null) return emptyList()
        val type = gst.gst_device_provider_factory_get_device_provider_type(loaded)
        runtime.gst.gst_object_unref(loaded)
        // A provider of its own rather than the factory's shared one, which the monitor has
        // started and which lists only what it found then. One that isn't started probes.
        val provider = DBusBindings.get().gobject.g_object_new_with_properties(type, 0, null, null)
            ?.let(gst::gst_object_ref_sink) ?: return emptyList()
        return try {
            takeDevices(runtime, gst.gst_device_provider_get_devices(provider))
        } finally {
            runtime.gst.gst_object_unref(provider)
        }
    }

    /** [file]'s text, or empty where it can't be read, as when its device has just gone. */
    private fun read(file: File): String = try {
        file.readText().trim()
    } catch (e: IOException) {
        ""
    }

    private companion object {
        /** GStreamer's V4L2 device provider. */
        const val V4L2_PROVIDER = "v4l2deviceprovider"
    }
}
