package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.CameraId
import com.xlythe.camera.compose.CameraInfo
import com.xlythe.camera.compose.CameraLens
import com.xlythe.camera.compose.media.DesktopOs

/** What GStreamer's device monitor reports of one video source, as plain data. */
internal data class DeviceRecord(
    /**
     * Names the device to the monitor that listed it, for as long as it's listed, so a camera
     * pipeline can ask the monitor for its source element.
     */
    val key: Long,
    /** The name the system gives the device, such as a webcam's model. */
    val displayName: String,
    /** GStreamer's device class, such as `Video/Source`. */
    val deviceClass: String,
    /** What the device streams, as a caps string. */
    val caps: String,
    /** The device's string properties, which say which API lists it and how it's reached. */
    val properties: Map<String, String>,
    /** Which way it faces, as far as the OS says. */
    val facing: CameraFacing = CameraFacing.EXTERNAL,
)

/** The OS camera APIs GStreamer's device providers list cameras through. */
internal enum class SourceApi(
    /** The source element GStreamer captures through it with. */
    val factory: String?,
) {
    /** macOS's AVFoundation. */
    AVFOUNDATION("avfvideosrc"),

    /** Windows's Media Foundation, through the Frame Server, which lets apps share a camera. */
    MEDIA_FOUNDATION("mfvideosrc"),

    /** Windows's kernel streaming, which reaches drivers Media Foundation doesn't. */
    KERNEL_STREAMING("ksvideosrc"),

    /** Windows's DirectShow, which only virtual cameras of its own still need. */
    DIRECTSHOW("dshowvideosrc"),

    /** Linux's Video4Linux2, the camera's own device node. */
    V4L2("v4l2src"),

    /**
     * PipeWire, which reaches cameras from inside a sandbox through the camera portal, and cameras
     * only libcamera drives.
     */
    PIPEWIRE("pipewiresrc"),

    /** Anything else a provider lists, which isn't opened. */
    OTHER(null),
    ;

    companion object {
        /** The API that listed [record], from its properties. */
        fun of(record: DeviceRecord): SourceApi {
            val properties = record.properties
            // PipeWire's provider copies the node's own properties, which name the API the node
            // wraps (v4l2 or libcamera), so its own keys tell it apart.
            if ("object.serial" in properties || "node.name" in properties) return PIPEWIRE
            return when (properties["device.api"]) {
                "avf" -> AVFOUNDATION
                "mediafoundation" -> MEDIA_FOUNDATION
                "ks", "winks" -> KERNEL_STREAMING
                "dshow" -> DIRECTSHOW
                "v4l2" -> V4L2
                else -> OTHER
            }
        }
    }
}

/**
 * One camera, as the session lists it, and the device records it can be opened through: the
 * same physical camera, listed by every API that reaches it, best first.
 */
internal data class DesktopCamera(
    /** How the session lists it. */
    val info: CameraInfo,
    /** What it streams, and how each of its formats is asked for. */
    val formats: DeviceFormats,
    /** The records to open it through, in the order they're tried. */
    val sources: List<DeviceRecord>,
)

/**
 * Turns the device monitor's records into cameras: one per physical camera however many APIs
 * list it, with an identifier that stays the same across launches and reconnects.
 */
internal object CameraSelection {
    /**
     * The cameras [records] describe on [os]. [sandboxed] says whether the app runs in a Linux
     * sandbox such as Flatpak, where the camera portal's PipeWire nodes are the way in, rather
     * than the device nodes.
     */
    fun select(os: DesktopOs, sandboxed: Boolean, records: List<DeviceRecord>): List<DesktopCamera> {
        val usable = records.filter {
            it.deviceClass.split('/').let { parts -> "Video" in parts && "Source" in parts } &&
                SourceApi.of(it).factory != null &&
                SourceApi.of(it) in apisFor(os)
        }
        val groups = linkedMapOf<String, MutableList<DeviceRecord>>()
        for (record in usable) groups.getOrPut(physicalKey(record)) { mutableListOf() } += record
        val order = preference(os, sandboxed)
        val cameras = groups.values.mapNotNull { group ->
            val sources = group.sortedBy { order.indexOf(SourceApi.of(it)) }
            val best = sources.first()
            val formats = DeviceFormats.of(best.caps)
            if (formats.formats.isEmpty()) return@mapNotNull null
            best to DesktopCamera(
                CameraInfo(
                    id = CameraId(stableId(best)),
                    facing = sources.firstOrNull { it.facing != CameraFacing.EXTERNAL }?.facing
                        ?: CameraFacing.EXTERNAL,
                    name = best.displayName.ifBlank { null },
                    lenses = listOf(CameraLens(1f)),
                    formats = formats.formats,
                ),
                formats,
                sources,
            )
        }
        return disambiguate(cameras)
    }

    /** The APIs whose devices are cameras on [os]. */
    private fun apisFor(os: DesktopOs): Set<SourceApi> = when (os) {
        DesktopOs.MACOS -> setOf(SourceApi.AVFOUNDATION)
        DesktopOs.WINDOWS -> setOf(
            SourceApi.MEDIA_FOUNDATION, SourceApi.KERNEL_STREAMING, SourceApi.DIRECTSHOW)
        DesktopOs.LINUX -> setOf(SourceApi.V4L2, SourceApi.PIPEWIRE)
    }

    /**
     * The APIs in the order a camera listed by several is opened through. Windows: Media
     * Foundation, whose Frame Server shares a camera between apps, then kernel streaming for a
     * driver it doesn't reach. Linux: the device node, which needs nothing else running, then
     * PipeWire for cameras only libcamera drives; inside a sandbox, PipeWire through the camera
     * portal first, since the sandbox hides the device nodes unless the app was given them.
     */
    fun preference(os: DesktopOs, sandboxed: Boolean): List<SourceApi> = when (os) {
        DesktopOs.MACOS -> listOf(SourceApi.AVFOUNDATION)
        DesktopOs.WINDOWS -> listOf(
            SourceApi.MEDIA_FOUNDATION, SourceApi.KERNEL_STREAMING, SourceApi.DIRECTSHOW)
        DesktopOs.LINUX -> if (sandboxed) {
            listOf(SourceApi.PIPEWIRE, SourceApi.V4L2)
        } else {
            listOf(SourceApi.V4L2, SourceApi.PIPEWIRE)
        }
    }

    /**
     * What names the physical camera behind [record], the same for every API that lists it: the
     * device node on Linux, which PipeWire names too; the device instance on Windows, which Media
     * Foundation's and kernel streaming's interface paths share; AVFoundation's unique ID.
     */
    fun physicalKey(record: DeviceRecord): String {
        val properties = record.properties
        return when (SourceApi.of(record)) {
            SourceApi.V4L2 -> "node:" + (properties["device.path"] ?: record.displayName)
            SourceApi.PIPEWIRE -> properties["api.v4l2.path"]?.let { "node:$it" }
                ?: ("pipewire:" + (properties["api.libcamera.path"] ?: properties["node.name"]
                    ?: properties["object.path"] ?: record.displayName))
            SourceApi.MEDIA_FOUNDATION, SourceApi.KERNEL_STREAMING, SourceApi.DIRECTSHOW ->
                "win:" + (properties["device.path"]?.let(::windowsInstance)
                    ?: record.displayName.lowercase())
            SourceApi.AVFOUNDATION -> "avf:" + (properties["avf.unique_id"] ?: record.displayName)
            SourceApi.OTHER -> "other:" + record.key
        }
    }

    /**
     * The identifier a camera is listed with: what its system keeps for the device across
     * reconnects, rather than what changes with the order cameras appear in, such as
     * `/dev/video0` or an index.
     */
    fun stableId(record: DeviceRecord): String {
        val properties = record.properties
        return when (SourceApi.of(record)) {
            SourceApi.V4L2 -> "v4l2:" + (properties["device.serial"]
                ?: properties["device.bus_path"] ?: properties["device.path"] ?: record.displayName)
            SourceApi.PIPEWIRE -> if ("api.v4l2.path" in properties) {
                "v4l2:" + (properties["device.serial"] ?: properties["device.bus-path"]
                    ?: properties.getValue("api.v4l2.path"))
            } else {
                physicalKey(record)
            }
            else -> physicalKey(record)
        }
    }

    /**
     * The device instance a Windows device interface path names, such as
     * `usb\vid_046d&pid_085c&mi_00\8&420e059&0&0000` for
     * `\\?\usb#vid_046d&pid_085c&mi_00#8&420e059&0&0000#{e5323777-...}\global`: the part every
     * interface of one device shares, lower case.
     */
    fun windowsInstance(path: String): String {
        val withoutPrefix = path.removePrefix("\\\\?\\").removePrefix("\\\\.\\")
        val instance = withoutPrefix.substringBefore("#{")
        return instance.replace('#', '\\').lowercase()
    }

    /**
     * Makes identifiers unique where two cameras share one, as the infrared and colour sensors
     * of one USB camera share its serial: each after the first takes its device's own key too.
     */
    private fun disambiguate(cameras: List<Pair<DeviceRecord, DesktopCamera>>): List<DesktopCamera> {
        val seen = mutableSetOf<String>()
        return cameras.map { (best, camera) ->
            val id = camera.info.id.value
            if (seen.add(id)) {
                camera
            } else {
                val unique = id + "#" + physicalKey(best).substringAfter(':')
                seen += unique
                camera.copy(info = camera.info.copy(id = CameraId(unique)))
            }
        }
    }
}
