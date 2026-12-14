package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.CameraId
import com.xlythe.camera.compose.media.DesktopOs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Which device records become cameras on each OS, which API each is opened through, and the
 * identifiers they keep. The properties are the ones each GStreamer device provider sets.
 */
class CameraSelectionTest {
    @Test
    fun linuxOpensTheDeviceNodeAndKeepsPipeWireForWhatOnlyItReaches() {
        val node = v4l2(key = 1, path = "/dev/video0", serial = "046d_C922_Pro_Stream_Webcam_8F1D")
        val sameThroughPipeWire = pipewire(
            key = 2, name = "C922 Pro Stream Webcam (V4L2)",
            properties = mapOf("api.v4l2.path" to "/dev/video0", "node.name" to "v4l2_input.pci-0000_00_14.0"))
        val libcamera = pipewire(
            key = 3, name = "Built-in Front Camera",
            properties = mapOf(
                "node.name" to "libcamera_input._SB_.PCI0.I2C2.CAM0",
                "api.libcamera.path" to "\\_SB_.PCI0.I2C2.CAM0"),
            facing = CameraFacing.FRONT)

        val cameras = CameraSelection.select(DesktopOs.LINUX, false, listOf(node, sameThroughPipeWire, libcamera))

        assertEquals(2, cameras.size, "one camera per physical device")
        val webcam = cameras[0]
        assertEquals(CameraId("v4l2:046d_C922_Pro_Stream_Webcam_8F1D"), webcam.info.id)
        assertEquals(listOf(1L, 2L), webcam.sources.map { it.key }, "the node first, then PipeWire")
        assertEquals("v4l2src", SourceApi.of(webcam.sources[0]).factory)
        assertEquals("C922 Pro Stream Webcam", webcam.info.name)
        assertEquals(CameraFacing.EXTERNAL, webcam.info.facing)
        val front = cameras[1]
        assertEquals(CameraId("pipewire:\\_SB_.PCI0.I2C2.CAM0"), front.info.id)
        assertEquals("pipewiresrc", SourceApi.of(front.sources.single()).factory)
        assertEquals(CameraFacing.FRONT, front.info.facing)
    }

    @Test
    fun aSandboxedLinuxAppOpensThroughThePortalsPipeWireFirst() {
        val node = v4l2(key = 1, path = "/dev/video0", serial = "cam")
        val portal = pipewire(
            key = 2, name = "Webcam",
            properties = mapOf(
                "api.v4l2.path" to "/dev/video0", "object.serial" to "61", "device.serial" to "cam"))

        val camera = CameraSelection.select(DesktopOs.LINUX, true, listOf(node, portal)).single()

        assertEquals(listOf(2L, 1L), camera.sources.map { it.key })
        assertEquals(CameraId("v4l2:cam"), camera.info.id, "the same identifier in or out of a sandbox")
    }

    @Test
    fun aCameraWithNoSerialIsNamedByItsPortNotItsNodeNumber() {
        val camera = CameraSelection.select(
            DesktopOs.LINUX, false,
            listOf(v4l2(key = 1, path = "/dev/video2", serial = null, busPath = "pci-0000:00:14.0-usb-0:2:1.0")),
        ).single()

        assertEquals(CameraId("v4l2:pci-0000:00:14.0-usb-0:2:1.0"), camera.info.id)
    }

    @Test
    fun twoSensorsOfOneUsbCameraKeepIdentifiersOfTheirOwn() {
        // A Windows Hello style camera: colour and infrared nodes sharing one serial.
        val cameras = CameraSelection.select(
            DesktopOs.LINUX, false,
            listOf(
                v4l2(key = 1, path = "/dev/video0", serial = "IR_Cam"),
                v4l2(key = 2, path = "/dev/video2", serial = "IR_Cam"),
            ))

        assertEquals(
            listOf(CameraId("v4l2:IR_Cam"), CameraId("v4l2:IR_Cam#/dev/video2")),
            cameras.map { it.info.id })
    }

    @Test
    fun windowsOpensThroughMediaFoundationThenKernelStreamingForTheSameDevice() {
        val mf = record(
            key = 1, name = "C922 Pro Stream Webcam",
            properties = mapOf(
                "device.api" to "mediafoundation",
                "device.path" to
                    "\\\\?\\usb#vid_046d&pid_085c&mi_00#8&420e059&0&0000#{e5323777-f976-4f5b-9b55-b94699c46e44}\\global"))
        val ks = record(
            key = 2, name = "C922 Pro Stream Webcam",
            properties = mapOf(
                "device.api" to "ks",
                "device.path" to
                    "\\\\?\\USB#VID_046D&PID_085C&MI_00#8&420E059&0&0000#{65e8773d-8f56-11d0-a3b9-00a0c9223196}\\global"))
        val audio = record(key = 3, name = "Microphone", deviceClass = "Audio/Source",
            properties = mapOf("device.api" to "wasapi2"))

        val camera = CameraSelection.select(DesktopOs.WINDOWS, false, listOf(ks, mf, audio)).single()

        assertEquals(listOf(1L, 2L), camera.sources.map { it.key })
        assertEquals("mfvideosrc", SourceApi.of(camera.sources[0]).factory)
        assertEquals("ksvideosrc", SourceApi.of(camera.sources[1]).factory)
        assertEquals(CameraId("win:usb\\vid_046d&pid_085c&mi_00\\8&420e059&0&0000"), camera.info.id)
    }

    @Test
    fun macOsNamesCamerasByAvFoundationsUniqueId() {
        val builtIn = record(
            key = 7, name = "FaceTime HD Camera",
            properties = mapOf(
                "device.api" to "avf", "avf.unique_id" to "47B4B64B70674B9CAD2BAE273A71F4B5",
                "avf.model_id" to "FaceTime HD Camera"),
            facing = CameraFacing.FRONT)

        val camera = CameraSelection.select(DesktopOs.MACOS, false, listOf(builtIn)).single()

        assertEquals(CameraId("avf:47B4B64B70674B9CAD2BAE273A71F4B5"), camera.info.id)
        assertEquals(CameraFacing.FRONT, camera.info.facing)
        assertEquals("avfvideosrc", SourceApi.of(camera.sources.single()).factory)
    }

    @Test
    fun anotherOsesDevicesOrOnesWithNothingReadableAreNotCameras() {
        val h264Only = v4l2(key = 1, path = "/dev/video4", serial = "h264",
            caps = "video/x-h264, width=(int)1920, height=(int)1080, framerate=(fraction)30/1")
        val avf = record(key = 2, name = "x", properties = mapOf("device.api" to "avf"))
        val unknown = record(key = 3, name = "y", properties = mapOf("device.api" to "decklink"))

        assertTrue(CameraSelection.select(DesktopOs.LINUX, false, listOf(h264Only, avf, unknown)).isEmpty())
    }

    @Test
    fun aWindowsInterfacePathNamesItsDeviceInstance() {
        assertEquals(
            "usb\\vid_046d&pid_085c&mi_00\\8&420e059&0&0000",
            CameraSelection.windowsInstance(
                "\\\\?\\usb#vid_046d&pid_085c&mi_00#8&420e059&0&0000#{e5323777-f976-4f5b-9b55-b94699c46e44}\\global"))
    }

    private companion object {
        /** A webcam's caps, cut short. */
        const val CAPS = "video/x-raw, format=(string)YUY2, width=(int)640, height=(int)480, " +
            "framerate=(fraction)30/1"

        fun record(
            key: Long,
            name: String,
            properties: Map<String, String>,
            deviceClass: String = "Video/Source",
            caps: String = CAPS,
            facing: CameraFacing = CameraFacing.EXTERNAL,
        ) = DeviceRecord(key, name, deviceClass, caps, properties, facing)

        fun v4l2(
            key: Long,
            path: String,
            serial: String?,
            busPath: String? = null,
            caps: String = CAPS,
        ) = record(
            key, "C922 Pro Stream Webcam",
            buildMap {
                put("udev-probed", "true")
                put("device.api", "v4l2")
                put("device.path", path)
                serial?.let { put("device.serial", it) }
                busPath?.let { put("device.bus_path", it) }
            },
            caps = caps)

        fun pipewire(
            key: Long,
            name: String,
            properties: Map<String, String>,
            facing: CameraFacing = CameraFacing.EXTERNAL,
        ) = record(key, name, properties + ("media.class" to "Video/Source"), facing = facing)
    }
}
