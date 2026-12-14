package com.xlythe.camera.compose.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.Permission
import com.xlythe.camera.compose.PermissionStatus
import com.xlythe.camera.compose.media.DesktopOs
import com.xlythe.camera.compose.media.MediaRuntime
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import kotlin.math.abs

/**
 * Cameras that are GStreamer test patterns: everything after the source element is the real
 * stream, and `videotestsrc` stands in for the camera's own element. No camera is opened.
 */
internal class TestPatternDevices(
    /** The runtime the sources are made on. */
    private val runtime: MediaRuntime,
    /** Each listed camera's source, in launch syntax, by its record. */
    sources: Map<DeviceRecord, String>,
) : DeviceSource {
    /** Each source by its record's key. */
    private val descriptions = sources.mapKeys { it.key.key }.toMutableMap()

    override val records = MutableStateFlow(sources.keys.toList())

    /** How often the provider asked for a fresh list. */
    @Volatile
    var refreshes = 0

    override fun createSource(record: DeviceRecord): Pointer? {
        val description = descriptions[record.key] ?: return null
        val error = PointerByReference()
        val bin = TestGst.of(runtime).gst_parse_bin_from_description(description, true, error)
        error.value?.let { throw IllegalArgumentException(runtime.takeError(it)) }
        return bin
    }

    override fun refresh() {
        refreshes++
    }

    override fun close() {
        records.value = emptyList()
    }

    /** The GStreamer function the patterns need and the library doesn't. */
    interface TestGst : Library {
        fun gst_parse_bin_from_description(
            description: String,
            ghostUnlinkedPads: Boolean,
            error: PointerByReference,
        ): Pointer?

        companion object {
            /** Bound once per runtime. */
            private val bound = mutableMapOf<MediaRuntime, TestGst>()

            fun of(runtime: MediaRuntime): TestGst = synchronized(bound) {
                bound.getOrPut(runtime) {
                    val files = MediaRuntime.libraryFiles(runtime.platform, runtime.location)!!
                    Native.load(files.gstreamer, TestGst::class.java, MediaRuntime.LIBRARY_OPTIONS)
                }
            }
        }
    }

    companion object {
        /**
         * A record such as [os]'s own device provider lists, so the camera is selected through
         * the API that OS opens cameras with.
         */
        fun record(
            os: DesktopOs,
            key: Long,
            caps: String,
            name: String = "Test pattern $key",
            facing: CameraFacing = CameraFacing.EXTERNAL,
        ): DeviceRecord {
            val properties = when (os) {
                DesktopOs.MACOS -> mapOf("device.api" to "avf", "avf.unique_id" to "TEST-PATTERN-$key")
                DesktopOs.WINDOWS -> mapOf(
                    "device.api" to "mediafoundation",
                    "device.path" to "\\\\?\\root#camera#000$key#{e5323777-f976-4f5b-9b55-b94699c46e44}\\global")
                DesktopOs.LINUX -> mapOf(
                    "device.api" to "v4l2", "device.path" to "/dev/video-test-$key",
                    "device.serial" to "test-pattern-$key")
            }
            return DeviceRecord(key, name, "Video/Source", caps, properties, facing)
        }

        /** A webcam-like set of raw sizes at 30 frames a second, as YUY2. */
        fun rawCaps(vararg sizes: Pair<Int, Int>, format: String = "YUY2", rate: String = "30/1"): String =
            sizes.joinToString("; ") { (width, height) ->
                "video/x-raw, format=(string)$format, width=(int)$width, height=(int)$height, " +
                    "framerate=(fraction)$rate"
            }

        /** The same sizes as JPEG, as a USB camera sends its larger sizes. */
        fun jpegCaps(vararg sizes: Pair<Int, Int>, rate: String = "30/1"): String =
            sizes.joinToString("; ") { (width, height) ->
                "image/jpeg, width=(int)$width, height=(int)$height, framerate=(fraction)$rate"
            }
    }
}

/** An OS whose permissions are granted and whose cameras face as the records say. */
internal class GrantedSystem(override val os: DesktopOs) : DesktopSystem {
    override val sandboxed: Boolean = false

    override fun permission(permission: Permission): PermissionStatus = PermissionStatus.GRANTED

    override fun facing(properties: Map<String, String>): CameraFacing = CameraFacing.EXTERNAL
}

/** [image]'s pixel at ([x], [y]) as ARGB. */
internal fun Image.pixel(x: Int, y: Int): Int {
    val bitmap = Bitmap()
    try {
        bitmap.allocPixels(ImageInfo(1, 1, ColorType.BGRA_8888, ColorAlphaType.PREMUL))
        check(readPixels(bitmap, x, y)) { "Couldn't read ($x, $y)" }
        return bitmap.getColor(0, 0)
    } finally {
        bitmap.close()
    }
}

/** Whether ARGB [actual] is within [tolerance] of [expected] in each channel. */
internal fun near(actual: Int, expected: Int, tolerance: Int): Boolean =
    (0 until 32 step 8).all { shift ->
        abs((actual ushr shift and 0xff) - (expected ushr shift and 0xff)) <= tolerance
    }

/** ARGB as #aarrggbb, for messages. */
internal fun argb(color: Int): String = "#%08x".format(color)
