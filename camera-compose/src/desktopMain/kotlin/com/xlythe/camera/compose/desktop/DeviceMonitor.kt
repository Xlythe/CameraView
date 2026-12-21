package com.xlythe.camera.compose.desktop

import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.media.DBusBindings
import com.xlythe.camera.compose.media.GstDeviceConstants
import com.xlythe.camera.compose.media.LibC
import com.xlythe.camera.compose.media.MediaRuntime
import com.xlythe.camera.compose.media.devices
import java.util.concurrent.TimeUnit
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
 * Where a [GstDeviceSource] learns of devices: GStreamer's device monitor over every provider,
 * or one device provider of its own. Both list devices and post on a bus as they come and go.
 */
internal interface DeviceWatch {
    /** Starts posting on the bus; false where it can't, so the devices are only listed. */
    fun start(): Boolean

    /** Stops posting. */
    fun stop()

    /** A GList of new references to the devices there are now, which the caller frees. */
    fun devices(): Pointer?

    /** A new reference to the bus it posts on, or null where it has none. */
    fun bus(): Pointer?

    /** Releases it, once stopped. */
    fun release()
}

/** GStreamer's device monitor over every provider, for video sources. */
internal class MonitorWatch(
    /** The runtime the monitor runs on. */
    runtime: MediaRuntime,
) : DeviceWatch {
    /** The device functions. */
    private val gst = runtime.devices.gst

    /** The core functions. */
    private val core = runtime.gst

    /** The monitor. */
    private val monitor: Pointer = gst.gst_device_monitor_new()
        ?: throw IllegalStateException("GStreamer couldn't make a device monitor")

    init {
        gst.gst_device_monitor_add_filter(monitor, GstDeviceSource.VIDEO_SOURCE, null)
    }

    override fun start(): Boolean = gst.gst_device_monitor_start(monitor)

    override fun stop() = gst.gst_device_monitor_stop(monitor)

    override fun devices(): Pointer? = gst.gst_device_monitor_get_devices(monitor)

    override fun bus(): Pointer? = gst.gst_device_monitor_get_bus(monitor)

    override fun release() = core.gst_object_unref(monitor)
}

/**
 * One device provider of its own, apart from the one the device monitor shares: PipeWire's,
 * connected through the file descriptor the camera portal gave, which reaches only the cameras
 * the user let the app use.
 */
internal class ProviderWatch private constructor(
    /** The runtime the provider runs on. */
    runtime: MediaRuntime,
    /** The provider, which this owns. */
    private val provider: Pointer,
    /** The connection the provider was given, which this closes. */
    private val fd: Int,
) : DeviceWatch {
    /** The device functions. */
    private val gst = runtime.devices.gst

    /** The core functions. */
    private val core = runtime.gst

    override fun start(): Boolean = gst.gst_device_provider_start(provider)

    override fun stop() = gst.gst_device_provider_stop(provider)

    override fun devices(): Pointer? = gst.gst_device_provider_get_devices(provider)

    override fun bus(): Pointer? = gst.gst_device_provider_get_bus(provider)

    override fun release() {
        core.gst_object_unref(provider)
        LibC.INSTANCE.close(fd)
    }

    companion object {
        /**
         * PipeWire's provider over [fd], a connection to PipeWire that it takes, or null where
         * the runtime has no PipeWire plugin; [fd] is closed then too.
         */
        fun pipeWire(runtime: MediaRuntime, fd: Int, dbus: DBusBindings): ProviderWatch? {
            val gst = runtime.devices.gst
            val factory = gst.gst_device_provider_factory_find(PIPEWIRE_PROVIDER)
            val loaded = factory?.let { gst.gst_plugin_feature_load(it) }
            factory?.let(runtime.gst::gst_object_unref)
            if (loaded == null) {
                LibC.INSTANCE.close(fd)
                return null
            }
            val type = gst.gst_device_provider_factory_get_device_provider_type(loaded)
            runtime.gst.gst_object_unref(loaded)
            // A new provider rather than the factory's shared one, which the device monitor may
            // already have started without the portal's connection.
            val provider = dbus.gobject.g_object_new_with_properties(type, 0, null, null)
                ?.let(gst::gst_object_ref_sink)
            if (provider == null) {
                LibC.INSTANCE.close(fd)
                return null
            }
            gst.gst_util_set_object_arg(provider, "fd", fd.toString())
            return ProviderWatch(runtime, provider, fd)
        }

        /** PipeWire's device provider. */
        private const val PIPEWIRE_PROVIDER = "pipewiredeviceprovider"
    }
}

/** The devices in [list], a GList of new references that this frees: the references. */
internal fun takeDevices(runtime: MediaRuntime, list: Pointer?): List<Pointer> {
    val found = mutableListOf<Pointer>()
    var node = list
    while (node != null) {
        node.getPointer(GstDeviceConstants.LIST_DATA_OFFSET)?.let { found += it }
        node = node.getPointer(GstDeviceConstants.LIST_NEXT_OFFSET)
    }
    runtime.devices.glib.g_list_free(list)
    return found
}

/**
 * The video sources a [DeviceWatch] knows of. Where it can watch for devices, as GStreamer's
 * providers do on Windows and Linux, it runs and its bus says when one comes or goes. macOS's
 * provider only lists devices when asked, so there the list is taken again every [pollMillis]
 * and before each open, which also keeps the device index it opens by current. Linux's loopback
 * devices become cameras when they're fed and stop when they aren't, which no bus says, so a
 * watched source also reads their feeds and probes those that change.
 */
internal class GstDeviceSource(
    /** The runtime the devices are found on. */
    private val runtime: MediaRuntime,
    /** Whether the providers are asked rather than watched, as where none can be watched. */
    polling: Boolean,
    /** Which way a device faces, worked out from what the OS says of it. */
    private val facingOf: (properties: Map<String, String>) -> CameraFacing,
    /** How often a polling source lists the devices again. */
    private val pollMillis: Long = POLL_MILLIS,
    /** Where the devices come from. Tests post device messages on its bus. */
    internal val watch: DeviceWatch = MonitorWatch(runtime),
    /**
     * The loopback devices, on Linux, whose feeds the monitor doesn't see change, or null where
     * there are none to follow.
     */
    private val loopbacks: LoopbackWatch? = null,
) : DeviceSource {
    /** The device functions. */
    private val gst = runtime.devices.gst

    /** The core functions. */
    private val core = runtime.gst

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

    /**
     * What a probe found at each loopback node whose feed has changed since the source began, or
     * null where it found no camera there: the node is listed as this says, in place of what the
     * monitor says of it. Guarded by this source.
     */
    private val probed = linkedMapOf<String, Pointer?>()

    /** What each loopback device was fed when last read. The follower's once it runs. */
    private var feeds: Map<String, String>

    /** When [feeds] was last read, by [System.nanoTime]. The follower's once it runs. */
    private var feedsRead: Long

    /** Follows the devices: reads the bus, or lists them again now and then. */
    private val follower: Thread

    init {
        // Read before the monitor starts, so a feed that changes as it starts is seen to change.
        feeds = loopbacks?.feeds().orEmpty()
        feedsRead = System.nanoTime()
        watching = !polling && watch.start()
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
        val found = takeDevices(runtime, watch.devices())
        synchronized(this) {
            if (closing) {
                found.forEach(core::gst_object_unref)
                return
            }
            // A loopback node that a probe has spoken for since is listed as the probe found it.
            val monitored = found.mapNotNull { device ->
                val record = record(device, key = 0)
                if (record.node in probed) {
                    core.gst_object_unref(device)
                    null
                } else {
                    device to record
                }
            }
            val fresh = monitored + probed.values.filterNotNull().map {
                gst.gst_object_ref(it) to record(it, key = 0)
            }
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
        if (watching) watch.stop()
        synchronized(this) {
            for (key in listed.keys.toList()) forget(key)
            probed.values.filterNotNull().forEach(core::gst_object_unref)
            probed.clear()
            publish()
        }
        watch.release()
    }

    /** Reads the monitor's bus until [close]. */
    private fun watch() {
        val bus = watch.bus() ?: return
        try {
            while (!closing) {
                followLoopbacks()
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

    /**
     * Lists the loopback devices again where one's feed has changed since they were last read,
     * at most every [LOOPBACK_NANOS]: each that changed is listed as a fresh probe finds it, and
     * the rest as they were, as a probe can't open a device that has all the users it allows.
     * Follower only.
     */
    private fun followLoopbacks() {
        val loopbacks = loopbacks ?: return
        val now = System.nanoTime()
        if (now - feedsRead < LOOPBACK_NANOS) return
        feedsRead = now
        val fresh = loopbacks.feeds()
        if (fresh == feeds) return
        val changed = (fresh.keys + feeds.keys).filter { fresh[it] != feeds[it] }
        feeds = fresh
        val found = loopbacks.probe().map { it to record(it, key = 0) }
        synchronized(this) {
            if (!closing) {
                for (node in changed) {
                    val camera = found.firstOrNull { (_, record) -> record.node == node && record.isVideoSource }
                    probed.put(node, camera?.let { gst.gst_object_ref(it.first) })?.let(core::gst_object_unref)
                }
            }
        }
        found.forEach { core.gst_object_unref(it.first) }
        refresh()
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
        val record = record(device, key = 0)
        // A loopback node that a probe has spoken for is listed as the probe found it.
        if (closing || handles.values.any { it == device } || record.node in probed) {
            core.gst_object_unref(device)
            return
        }
        val key = nextKey++
        handles[key] = device
        listed[key] = record.copy(key = key)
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

    /** The V4L2 device node this record lists, or null where it lists none. */
    private val DeviceRecord.node: String?
        get() = if (SourceApi.of(this) == SourceApi.V4L2) properties["device.path"] else null

    /** Whether this lists a camera: a video source, and not a sink. */
    private val DeviceRecord.isVideoSource: Boolean
        get() = deviceClass.split('/').containsAll(listOf("Video", "Source"))

    companion object {
        /** The device class of cameras. */
        const val VIDEO_SOURCE = "Video/Source"

        /** The name every created source element takes. */
        const val SOURCE = "source"

        /** How often a polling monitor lists the devices again. */
        const val POLL_MILLIS = 2_000L

        /** How often the loopback devices' feeds are read, each a look at sysfs. */
        private val LOOPBACK_NANOS = TimeUnit.MILLISECONDS.toNanos(500)

        /** How long a bus read waits before checking whether to stop. */
        private const val WAIT_NANOS = 100_000_000L

        /** GStreamer's strings are UTF-8. */
        private const val UTF_8 = "UTF-8"
    }
}
