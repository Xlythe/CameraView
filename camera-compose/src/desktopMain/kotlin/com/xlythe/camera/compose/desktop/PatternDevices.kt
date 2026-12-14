package com.xlythe.camera.compose.desktop

import com.sun.jna.Pointer
import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.Permission
import com.xlythe.camera.compose.PermissionStatus
import com.xlythe.camera.compose.media.DesktopOs
import com.xlythe.camera.compose.media.MediaRuntime
import com.xlythe.camera.compose.media.devices
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * GStreamer test patterns listed as the desktop's cameras, so an app's camera screens run on a
 * machine with no camera, such as a build machine. Each is `videotestsrc` in place of a camera's
 * own element, so the stream after it, the preview and the session are the real ones. The first
 * pattern faces the user, as a laptop's camera does, and the rest are plugged in.
 *
 * Listed only where the [PROPERTY] system property names patterns, which only a test or a
 * developer's run sets. They're listed in place of the machine's cameras, under a
 * [GrantedSystem], so nothing reaches a camera or asks for a permission.
 */
internal class PatternDevices(
    /** The runtime the patterns' source elements are made on. */
    private val runtime: MediaRuntime,
    /** The OS whose camera API the patterns are listed through, as its own cameras are. */
    os: DesktopOs,
    /** `videotestsrc` pattern names, such as `smpte` or `ball`, in the order they're listed. */
    patterns: List<String>,
) : DeviceSource {
    /** Each pattern's name by its record's key. */
    private val names: Map<Long, String> =
        patterns.withIndex().associate { (index, name) -> index + 1L to name }

    /** Written only by [close], which lists nothing from then on. */
    private val mutableRecords = MutableStateFlow(
        names.map { (key, name) ->
            record(os, key, name, if (key == 1L) CameraFacing.FRONT else CameraFacing.EXTERNAL)
        })

    override val records: StateFlow<List<DeviceRecord>> = mutableRecords.asStateFlow()

    override fun createSource(record: DeviceRecord): Pointer? {
        if (record !in mutableRecords.value) return null
        val name = names[record.key] ?: return null
        val element = runtime.devices.gst
            .gst_element_factory_make(TEST_SOURCE, GstDeviceSource.SOURCE) ?: return null
        // Live, so it runs at its caps' frame rate as a camera does, not as fast as it can.
        runtime.gst.gst_util_set_object_arg(element, "is-live", "true")
        runtime.gst.gst_util_set_object_arg(element, "pattern", name)
        return element
    }

    /** The patterns never change. */
    override fun refresh() = Unit

    override fun close() {
        mutableRecords.value = emptyList()
    }

    companion object {
        /**
         * The system property that names the patterns, comma-separated, such as
         * `-Dcom.xlythe.camera.desktop.testPatterns=smpte,ball`.
         */
        const val PROPERTY = "com.xlythe.camera.desktop.testPatterns"

        /** GStreamer's test-pattern source. */
        private const val TEST_SOURCE = "videotestsrc"

        /** Windows's camera device interface class, which a camera's interface path ends in. */
        private const val CAMERA_INTERFACE = "{e5323777-f976-4f5b-9b55-b94699c46e44}"

        /** The sizes a pattern streams, as a webcam lists them. */
        private val SIZES = listOf(640 to 480, 1280 to 720, 1920 to 1080)

        /** What a pattern name may hold: `videotestsrc`'s names are lower case words and dashes. */
        private val NAME = Regex("[a-z0-9-]+")

        /** The patterns [value] names, or none where it's unset or names none. */
        fun patternsIn(value: String?): List<String> =
            value.orEmpty().split(',').map { it.trim() }.filter { NAME.matches(it) }

        /**
         * A record for the pattern [name], as [os]'s own device provider lists a webcam: through
         * the API that OS opens cameras with, in YUY2 at three sizes and 30 frames a second.
         */
        fun record(os: DesktopOs, key: Long, name: String, facing: CameraFacing): DeviceRecord {
            val properties = when (os) {
                DesktopOs.MACOS ->
                    mapOf("device.api" to "avf", "avf.unique_id" to "test-pattern-$key")
                DesktopOs.WINDOWS -> mapOf(
                    "device.api" to "mediafoundation",
                    "device.path" to
                        "\\\\?\\root#test-pattern#$key#$CAMERA_INTERFACE\\global")
                DesktopOs.LINUX -> mapOf(
                    "device.api" to "v4l2", "device.path" to "/dev/test-pattern-$key",
                    "device.serial" to "test-pattern-$key")
            }
            val caps = SIZES.joinToString("; ") { (width, height) ->
                "video/x-raw, format=(string)YUY2, width=(int)$width, height=(int)$height, " +
                    "framerate=(fraction)30/1"
            }
            return DeviceRecord(
                key, "Test pattern ($name)", GstDeviceSource.VIDEO_SOURCE, caps, properties, facing)
        }
    }
}

/**
 * An OS whose permissions are granted and whose cameras face as their records say: the system
 * test patterns run under, and the tests' stand-in for one.
 */
internal class GrantedSystem(override val os: DesktopOs) : DesktopSystem {
    override val sandboxed: Boolean = false

    override fun permission(permission: Permission): PermissionStatus = PermissionStatus.GRANTED

    override fun facing(properties: Map<String, String>): CameraFacing = CameraFacing.EXTERNAL
}
