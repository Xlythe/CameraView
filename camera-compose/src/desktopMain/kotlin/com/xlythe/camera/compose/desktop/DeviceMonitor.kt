package com.xlythe.camera.compose.desktop

import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.media.GstDeviceConstants
import com.xlythe.camera.compose.media.MediaRuntime
import com.xlythe.camera.compose.media.devices
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The system's video sources, as they come and go. */
internal interface DeviceSource : AutoCloseable {
    /** The video sources listed now. */
    val records: StateFlow<List<DeviceRecord>>

    /**
     * A new source element for [record], named `source` and not yet in any pipeline, or null
     * where the device has gone. The caller adds it to a pipeline, which then owns it.
     */
    fun createSource(record: DeviceRecord): Pointer?

    /** Lists the devices again now, where they're only learned by looking. */
    fun refresh()

    /** Stops following the devices and releases them. */
    override fun close()
}

/**
 * GStreamer's device monitor, for video sources. Where every provider can watch for devices, as
 * on Windows and Linux, the monitor runs and its bus says when one comes or goes. macOS's
 * provider only lists devices when asked, so there the list is taken again every [pollMillis]
 * and before each open, which also keeps the device index it opens by current.
 */
internal class GstDeviceSource(
    /** The runtime the monitor runs on. */
    private val runtime: MediaRuntime,
    /** Whether the providers are asked rather than watched, as where none can be watched. */
    polling: Boolean,
    /** Which way a device faces, worked out from what the OS says of it. */
    private val facingOf: (properties: Map<String, String>) -> CameraFacing,
    /** How often a polling monitor lists the devices again. */
    private val pollMillis: Long = POLL_MILLIS,
) : DeviceSource {
    /** The device functions. */
    private val gst = runtime.devices.gst

    /** The core functions. */
    private val core = runtime.gst

    /** The monitor. Tests post device messages on its bus. */
    internal val monitor: Pointer = gst.gst_device_monitor_new()
        ?: throw IllegalStateException("GStreamer couldn't make a device monitor")

    /**
     * Whether the monitor runs and its bus says when devices come and go. A monitor that won't
     * start, as where no provider for cameras is installed, is asked instead.
     */
    private val watching: Boolean

    /** Each listed device's GstDevice, by its record's key. Guarded by this source. */
    private val handles = linkedMapOf<Long, Pointer>()

    /** Each listed device's record, by its key. Guarded by this source. */
    private val listed = linkedMapOf<Long, DeviceRecord>()

    /** The key the next new device gets. Guarded by this source. */
    private var nextKey = 1L

    /** Written under this source's lock. */
    private val mutableRecords = MutableStateFlow<List<DeviceRecord>>(emptyList())

    override val records: StateFlow<List<DeviceRecord>> = mutableRecords.asStateFlow()

    /** Whether [close] has begun. */
    @Volatile
    private var closing = false

    /** Follows the devices: reads the bus, or lists them again now and then. */
    private val follower: Thread

    init {
        gst.gst_device_monitor_add_filter(monitor, VIDEO_SOURCE, null)
        watching = !polling && gst.gst_device_monitor_start(monitor)
        refresh()
        follower = Thread(if (watching) ::watch else ::poll, "camera-devices").apply {
            isDaemon = true
            start()
        }
    }

    override fun createSource(record: DeviceRecord): Pointer? = synchronized(this) {
        val device = handles[record.key] ?: return null
        gst.gst_device_create_element(device, SOURCE)
    }

    override fun refresh() {
        val list = gst.gst_device_monitor_get_devices(monitor)
        val found = mutableListOf<Pointer>()
        var node = list
        while (node != null) {
            node.getPointer(GstDeviceConstants.LIST_DATA_OFFSET)?.let { found += it }
            node = node.getPointer(GstDeviceConstants.LIST_NEXT_OFFSET)
        }
        runtime.devices.glib.g_list_free(list)
        synchronized(this) {
            if (closing) {
                found.forEach(core::gst_object_unref)
                return
            }
            val fresh = found.map { it to record(it, key = 0) }
            val kept = mutableSetOf<Long>()
            for ((device, record) in fresh) {
                // The same device, listed again, keeps its key; its newest handle replaces the
                // old, since a device the provider only lists by index is opened by the newest.
                val match = listed.entries.firstOrNull { (key, old) ->
                    key !in kept && old.copy(key = 0) == record
                }?.key
                if (match != null) {
                    kept += match
                    handles.put(match, device)?.let(core::gst_object_unref)
                } else {
                    val key = nextKey++
                    kept += key
                    handles[key] = device
                    listed[key] = record.copy(key = key)
                }
            }
            for (key in listed.keys.toList() - kept) forget(key)
            publish()
        }
    }

    override fun close() {
        synchronized(this) {
            if (closing) return
            closing = true
        }
        if (Thread.currentThread() !== follower) follower.join()
        if (watching) gst.gst_device_monitor_stop(monitor)
        synchronized(this) {
            for (key in listed.keys.toList()) forget(key)
            publish()
        }
        core.gst_object_unref(monitor)
    }

    /** Reads the monitor's bus until [close]. */
    private fun watch() {
        val bus = gst.gst_device_monitor_get_bus(monitor) ?: return
        try {
            while (!closing) {
                val message = core.gst_bus_timed_pop_filtered(
                    bus, WAIT_NANOS, GstDeviceConstants.MESSAGE_ANY) ?: continue
                try {
                    handle(message)
                } finally {
                    core.gst_mini_object_unref(message)
                }
            }
        } finally {
            core.gst_object_unref(bus)
        }
    }

    /** Lists the devices every [pollMillis] until [close]. */
    private fun poll() {
        while (!closing) {
            try {
                Thread.sleep(pollMillis)
            } catch (e: InterruptedException) {
                return
            }
            if (!closing) refresh()
        }
    }

    /** Takes one bus message: a device added, removed or changed. */
    private fun handle(message: Pointer) {
        val type = message.getInt(com.xlythe.camera.compose.media.GstConstants.MESSAGE_TYPE_OFFSET)
        val device = PointerByReference()
        when (type) {
            GstDeviceConstants.MESSAGE_DEVICE_ADDED -> {
                gst.gst_message_parse_device_added(message, device)
                device.value?.let(::added)
            }
            GstDeviceConstants.MESSAGE_DEVICE_REMOVED -> {
                gst.gst_message_parse_device_removed(message, device)
                device.value?.let(::removed)
            }
            GstDeviceConstants.MESSAGE_DEVICE_CHANGED -> {
                val old = PointerByReference()
                gst.gst_message_parse_device_changed(message, device, old)
                old.value?.let(::removed)
                device.value?.let(::added)
            }
        }
    }

    /** Lists [device], whose reference this takes. */
    private fun added(device: Pointer) = synchronized(this) {
        if (closing || handles.values.any { it == device }) {
            core.gst_object_unref(device)
            return
        }
        val key = nextKey++
        handles[key] = device
        listed[key] = record(device, key)
        publish()
    }

    /** Stops listing [device], whose reference this releases. */
    private fun removed(device: Pointer) {
        synchronized(this) {
            val key = handles.entries.firstOrNull { it.value == device }?.key
            if (key != null) {
                forget(key)
                publish()
            }
        }
        core.gst_object_unref(device)
    }

    /** Drops [key]'s device. Called with the lock held. */
    private fun forget(key: Long) {
        listed.remove(key)
        handles.remove(key)?.let(core::gst_object_unref)
    }

    /** Publishes the records. Called with the lock held. */
    private fun publish() {
        val now = listed.values.toList()
        if (now != mutableRecords.value) mutableRecords.value = now
    }

    /** What [device] says of itself, as a record with [key]. */
    private fun record(device: Pointer, key: Long): DeviceRecord {
        val name = runtime.takeString(gst.gst_device_get_display_name(device)).orEmpty()
        val deviceClass = runtime.takeString(gst.gst_device_get_device_class(device)).orEmpty()
        val caps = gst.gst_device_get_caps(device)?.let { caps ->
            try {
                runtime.takeString(core.gst_caps_to_string(caps))
            } finally {
                core.gst_mini_object_unref(caps)
            }
        }.orEmpty()
        val properties = linkedMapOf<String, String>()
        gst.gst_device_get_properties(device)?.let { structure ->
            try {
                for (index in 0 until gst.gst_structure_n_fields(structure)) {
                    val field = gst.gst_structure_nth_field_name(structure, index) ?: continue
                    gst.gst_structure_get_string(structure, field)?.let {
                        properties[field] = it.getString(0, UTF_8)
                    }
                }
            } finally {
                gst.gst_structure_free(structure)
            }
        }
        return DeviceRecord(key, name, deviceClass, caps, properties, facingOf(properties))
    }

    companion object {
        /** The device class of cameras. */
        const val VIDEO_SOURCE = "Video/Source"

        /** The name every created source element takes. */
        const val SOURCE = "source"

        /** How often a polling monitor lists the devices again. */
        const val POLL_MILLIS = 2_000L

        /** How long a bus read waits before checking whether to stop. */
        private const val WAIT_NANOS = 100_000_000L

        /** GStreamer's strings are UTF-8. */
        private const val UTF_8 = "UTF-8"
    }
}
