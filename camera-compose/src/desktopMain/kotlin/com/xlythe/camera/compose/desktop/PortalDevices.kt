package com.xlythe.camera.compose.desktop

import com.sun.jna.Pointer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The cameras a sandboxed Linux app reaches: those the device monitor sees, which the sandbox
 * shares directly, and, once the camera portal has let the app use the camera, those PipeWire
 * offers through the portal's connection. The portal's are keyed apart from the monitor's.
 */
internal class PortalDeviceSource(
    /** The device monitor's sources. */
    private val monitor: DeviceSource,
    /**
     * PipeWire's sources through the portal's connection, or null while the portal hasn't let
     * the app use the camera. Tried again on each [refresh] until it connects.
     */
    private val connect: () -> DeviceSource?,
) : DeviceSource {
    /** Follows the portal's sources once connected. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** PipeWire's sources through the portal, once connected. Guarded by this source. */
    private var portal: DeviceSource? = null

    /** Written by [publish]. */
    private val mutableRecords = MutableStateFlow(monitor.records.value)

    override val records: StateFlow<List<DeviceRecord>> = mutableRecords.asStateFlow()

    /** Whether [close] has run. Guarded by this source. */
    private var closed = false

    init {
        scope.launch { monitor.records.collect { publish() } }
    }

    override fun createSource(record: DeviceRecord): Pointer? {
        if (record.key < PORTAL_KEYS) return monitor.createSource(record)
        val portal = synchronized(this) { portal } ?: return null
        return portal.createSource(record.copy(key = record.key - PORTAL_KEYS))
    }

    override fun refresh() {
        monitor.refresh()
        val connected = synchronized(this) {
            if (closed) return
            portal ?: connect()?.also { source ->
                portal = source
                scope.launch { source.records.collect { publish() } }
            }
        }
        connected?.refresh()
        // Now as well as from the collectors, so an open right after a refresh finds the
        // devices it found.
        publish()
    }

    override fun close() {
        val portal = synchronized(this) {
            if (closed) return
            closed = true
            portal
        }
        scope.cancel()
        portal?.close()
        monitor.close()
    }

    /** Lists the monitor's records and the portal's, rekeyed past the monitor's. */
    private fun publish() = synchronized(this) {
        val offered = portal?.records?.value.orEmpty()
        mutableRecords.value =
            monitor.records.value + offered.map { it.copy(key = it.key + PORTAL_KEYS) }
    }

    companion object {
        /** The first key of the portal's sources, far past any the monitor gives. */
        const val PORTAL_KEYS = 1L shl 40
    }
}
