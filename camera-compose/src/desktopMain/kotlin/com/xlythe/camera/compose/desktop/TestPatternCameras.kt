package com.xlythe.camera.compose.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.CameraProvider
import com.xlythe.camera.compose.NoCameras
import com.xlythe.camera.compose.Permission
import com.xlythe.camera.compose.PermissionStatus
import com.xlythe.camera.compose.media.DesktopLibrary
import com.xlythe.camera.compose.media.DesktopOs
import com.xlythe.camera.compose.media.MediaRuntime
import com.xlythe.camera.compose.media.MediaRuntimeException
import com.xlythe.camera.compose.media.devices
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The desktop's test cameras for as long as the call stays in the composition, each closed as it
 * leaves.
 */
@Composable
internal fun rememberTestPatternProvider(): CameraProvider {
    val provider = remember { TestPatternCameras.create() }
    DisposableEffect(provider) {
        onDispose { (provider as? AutoCloseable)?.close() }
    }
    return provider
}

/**
 * Cameras that are GStreamer's test patterns, streamed, captured and recorded by the same
 * pipelines as a webcam: only the source element differs.
 */
internal object TestPatternCameras {
    /** A provider of the two test cameras, or [NoCameras] where there's no GStreamer runtime. */
    fun create(): CameraProvider {
        val runtime = try {
            MediaRuntime.get()
        } catch (e: MediaRuntimeException) {
            return NoCameras
        }
        val os = runtime.platform.os
        val devices = TestPatternSource(runtime, os)
        return DesktopCameraProvider(
            TestPatternSystem(os), devices, GstStreamFactory(runtime, devices),
            v4l2Controls = { null },
            library = DesktopLibrary.create(os),
            // No microphone: a test camera films a pattern and hears nothing.
            captures = { preview -> DesktopCameraCapture(runtime, preview, { null }) },
        )
    }
}

/**
 * The test cameras as device records: a back one filming SMPTE colour bars that scroll left, and
 * a front one filming 75% bars that scroll right, each listed through the API [os] opens cameras
 * with, so the provider selects them as it does a webcam.
 */
internal class TestPatternSource(
    /** The runtime the sources are made on. */
    private val runtime: MediaRuntime,
    /** The OS whose camera API the records name. */
    os: DesktopOs,
) : DeviceSource {
    /** Each camera's source, in GStreamer's launch syntax, by its record's key. */
    private val sources = mapOf(
        BACK_KEY to "videotestsrc is-live=true pattern=smpte horizontal-speed=4",
        FRONT_KEY to "videotestsrc is-live=true pattern=smpte75 horizontal-speed=-4",
    )

    /** The two records, which never change. */
    private val listed = MutableStateFlow(
        listOf(
            record(os, BACK_KEY, CameraFacing.BACK),
            record(os, FRONT_KEY, CameraFacing.FRONT),
        ),
    )

    override val records: StateFlow<List<DeviceRecord>> = listed.asStateFlow()

    override fun createSource(record: DeviceRecord): Pointer? {
        val description = sources[record.key] ?: return null
        val error = PointerByReference()
        val bin = runtime.devices.gst.gst_parse_bin_from_description(description, true, error)
        error.value?.let { throw IllegalStateException(runtime.takeError(it)) }
        return bin
    }

    override fun refresh() = Unit

    override fun close() {
        listed.value = emptyList()
    }

    private companion object {
        /** The back camera's key. */
        const val BACK_KEY = 1L

        /** The front camera's key. */
        const val FRONT_KEY = 2L

        /**
         * The sizes each lists, at 30 frames a second, in I420, which every converter takes:
         * 16:9 and 4:3, as a webcam lists.
         */
        val CAPS = listOf(1280 to 720, 640 to 480).joinToString("; ") { (width, height) ->
            "video/x-raw, format=(string)I420, width=(int)$width, height=(int)$height, " +
                "framerate=(fraction)30/1"
        }

        /** A record such as [os]'s own device provider lists, facing [facing]. */
        fun record(os: DesktopOs, key: Long, facing: CameraFacing): DeviceRecord {
            val serial = "test-camera-$key"
            val properties = when (os) {
                DesktopOs.MACOS -> mapOf("device.api" to "avf", "avf.unique_id" to serial)
                DesktopOs.WINDOWS -> mapOf(
                    "device.api" to "mediafoundation",
                    "device.path" to "\\\\?\\test#camera#$key#{e5323777-f976-4f5b-9b55-b94699c46e44}\\global")
                DesktopOs.LINUX -> mapOf(
                    "device.api" to "v4l2", "device.path" to "test-camera-$key",
                    "device.serial" to serial)
            }
            return DeviceRecord(key, "", "Video/Source", CAPS, properties, facing)
        }
    }
}

/** The test cameras' system: nothing to ask for, so every permission is granted. */
private class TestPatternSystem(override val os: DesktopOs) : DesktopSystem {
    override val sandboxed: Boolean = false

    override fun permission(permission: Permission): PermissionStatus = PermissionStatus.GRANTED

    override fun facing(properties: Map<String, String>): CameraFacing = CameraFacing.EXTERNAL
}
