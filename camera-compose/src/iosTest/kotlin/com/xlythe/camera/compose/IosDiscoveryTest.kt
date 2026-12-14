package com.xlythe.camera.compose

import com.xlythe.camera.compose.Devices.front
import com.xlythe.camera.compose.Devices.group
import com.xlythe.camera.compose.Devices.lens
import com.xlythe.camera.compose.Devices.tele
import com.xlythe.camera.compose.Devices.threeLensPhone
import com.xlythe.camera.compose.Devices.ultraWide
import com.xlythe.camera.compose.Devices.usb
import com.xlythe.camera.compose.Devices.wide
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** How AVFoundation's devices become the shared API's cameras, lenses and formats. */
class IosDiscoveryTest {
    /** Each camera's identifier, facing and lens zoom ratios, for a test to compare in one go. */
    private fun List<IosCamera>.summary() =
        map { Triple(it.info.id.value, it.info.facing, it.info.lenses.map { lens -> lens.zoomRatio }) }

    /**
     * A phone with three back lenses is one back camera, through its largest group, with the
     * ultra-wide below 1 and the telephoto above: none of its lenses, nor its smaller groups, is
     * listed again. The front camera is a camera of its own.
     */
    @Test
    fun aPhonesBackLensesAreOneCameraWithItsMainLensAtOne() {
        val cameras = camerasOf(threeLensPhone)

        assertEquals(
            listOf(
                Triple("triple", CameraFacing.BACK, listOf(0.5f, 1f, 3f)),
                Triple("f", CameraFacing.FRONT, listOf(1f)),
            ),
            cameras.summary())
        assertEquals(2.0, cameras[0].mainZoomFactor, "the wide lens is the triple's 2x")
        assertEquals(1.0, cameras[1].mainZoomFactor)
        assertEquals("Back TRIPLE", cameras[0].info.name, "the system's own name")
    }

    /** A wide and telephoto pair counts from the wide lens, which is already its widest. */
    @Test
    fun aWideAndTelephotoPairCountsFromItsWideLens() {
        val cameras = camerasOf(
            listOf(group("dual", DeviceKind.DUAL, listOf(wide, tele), listOf(2.0)), wide, tele, front))

        assertEquals(
            listOf(
                Triple("dual", CameraFacing.BACK, listOf(1f, 2f)),
                Triple("f", CameraFacing.FRONT, listOf(1f)),
            ),
            cameras.summary())
        assertEquals(1.0, cameras[0].mainZoomFactor)
    }

    /** An ultra-wide and wide pair reaches below 1. */
    @Test
    fun anUltraWideAndWidePairReachesBelowOne() {
        val cameras = camerasOf(
            listOf(
                group("dualWide", DeviceKind.DUAL_WIDE, listOf(ultraWide, wide), listOf(2.0)),
                ultraWide, wide, front))

        assertEquals(listOf(0.5f, 1f), cameras.first().info.lenses.map { it.zoomRatio })
        assertEquals(2.0, cameras.first().mainZoomFactor)
    }

    /**
     * Before iOS 13 AVFoundation can't say what lenses a group has, so the group is left out and
     * each lens is a back camera of its own.
     */
    @Test
    fun aGroupThatCannotSayItsLensesIsLeftOutForItsLenses() {
        val unexplained = CaptureDevice(
            "dual", DeviceKind.DUAL, DevicePosition.BACK, "Back Dual Camera",
            formats = Devices.phoneFormats())

        assertEquals(
            listOf(
                Triple("w", CameraFacing.BACK, listOf(1f)),
                Triple("t", CameraFacing.BACK, listOf(1f)),
                Triple("f", CameraFacing.FRONT, listOf(1f)),
            ),
            camerasOf(listOf(unexplained, wide, tele, front)).summary())
    }

    /** A group whose zoom factors don't fit its lenses is left out the same way. */
    @Test
    fun aGroupWhoseZoomFactorsDoNotFitItsLensesIsLeftOut() {
        val tooFew = group("triple", DeviceKind.TRIPLE, listOf(ultraWide, wide, tele), listOf(2.0))
        val backwards = group("dual", DeviceKind.DUAL, listOf(wide, tele), listOf(1.0))

        assertEquals(
            listOf("uw", "w", "t"),
            camerasOf(listOf(tooFew, ultraWide, wide, tele)).map { it.info.id.value })
        assertEquals(
            listOf("w", "t"), camerasOf(listOf(backwards, wide, tele)).map { it.info.id.value })
    }

    /**
     * A group's lenses are placed by kind, widest first, whatever order AVFoundation gives them
     * in, since its switch-over factors run from the widest.
     */
    @Test
    fun aGroupsLensesArePlacedWidestFirst() {
        val shuffled = group("triple", DeviceKind.TRIPLE, listOf(tele, ultraWide, wide), listOf(2.0, 10.0))

        assertEquals(
            listOf(0.5f, 1f, 5f), camerasOf(listOf(shuffled)).single().info.lenses.map { it.zoomRatio })
    }

    /**
     * A camera plugged into an iPad, and an iPhone used through Continuity Camera, face wherever
     * they're pointed, and come after the built-in cameras, named as the system names them.
     */
    @Test
    fun camerasPluggedInOrThroughContinuityAreExternal() {
        val continuity = CaptureDevice(
            "phone", DeviceKind.CONTINUITY, DevicePosition.BACK, "Someone's iPhone Camera",
            formats = Devices.phoneFormats())
        val cameras = camerasOf(listOf(usb, continuity, front, wide))

        assertEquals(
            listOf(
                Triple("w", CameraFacing.BACK, listOf(1f)),
                Triple("f", CameraFacing.FRONT, listOf(1f)),
                Triple("usb", CameraFacing.EXTERNAL, listOf(1f)),
                Triple("phone", CameraFacing.EXTERNAL, listOf(1f)),
            ),
            cameras.summary())
        assertEquals("USB Camera", cameras[2].info.name)
    }

    /** A device type this library doesn't list, such as a depth camera, is left out. */
    @Test
    fun aDeviceTypeThisLibraryDoesNotListIsLeftOut() {
        val depth = lens("depth", DeviceKind.OTHER)

        assertEquals(listOf("w"), camerasOf(listOf(depth, wide)).map { it.info.id.value })
    }

    /** A system with no cameras, as the simulator is, lists none. */
    @Test
    fun noDevicesMakeNoCameras() {
        assertEquals(emptyList(), camerasOf(emptyList()))
    }

    /**
     * Each frame size is one format, with every frame rate range AVFoundation lists at it across
     * pixel formats, largest size first.
     */
    @Test
    fun formatsAreOnePerSizeWithEveryFrameRateAtIt() {
        assertEquals(
            listOf(
                CameraFormat(Resolution(4032, 3024), listOf(1f..30f)),
                CameraFormat(Resolution(1920, 1080), listOf(1f..30f, 1f..60f)),
            ),
            camerasOf(listOf(wide)).single().info.formats)
    }

    /**
     * A format opens in full-range 8-bit 4:2:0, AVFoundation's own presets' choice, where the
     * size has it; else in video range; else in the first listed.
     */
    @Test
    fun aFormatOpensInTheFullRangePixelFormatFirst() {
        val format = CameraFormat(Resolution(1920, 1080), listOf(1f..30f, 1f..60f))
        assertEquals(1, deviceFormatFor(wide, format)?.index)

        val videoRangeOnly = wide.copyWithFormats(
            DeviceFormat(0, 1920, 1080, 0x78343230, listOf(1f..30f)),
            DeviceFormat(1, 1920, 1080, VIDEO_RANGE_420, listOf(1f..30f)))
        assertEquals(1, deviceFormatFor(videoRangeOnly, format)?.index)

        val tenBitOnly = wide.copyWithFormats(
            DeviceFormat(0, 1920, 1080, 0x78343230, listOf(1f..30f)))
        assertEquals(0, deviceFormatFor(tenBitOnly, format)?.index)

        assertNull(deviceFormatFor(wide, CameraFormat(Resolution(640, 480), listOf(1f..30f))))
    }

    /** The format a camera opened in is the one its list has at that size. */
    @Test
    fun theOpenedFormatIsTheListedOne() {
        val listed = camerasOf(listOf(wide)).single().info.formats
        assertEquals(listed[1], cameraFormatOf(wide, wide.formats[2]))
        assertEquals(listed[0], cameraFormatOf(wide, wide.formats[4]))
    }

    /**
     * Zoom runs on the shared scale, where the main lens is 1, and exposure compensation in EV;
     * either is unsupported where the device can't change it. Pictures, recordings and sound
     * aren't built on iOS yet.
     */
    @Test
    fun capabilitiesAreTheDevicesOnTheSharedScale() {
        val triple = capabilitiesOf(
            Configuration.Done(wide.formats[0], 1.0..123.75, -8f..8f), mainZoomFactor = 2.0)
        assertEquals(
            Capability.Supported(SupportedRange(0.5f..61.875f, 0f)), triple.zoomRatio)
        assertEquals(
            Capability.Supported(SupportedRange(-8f..8f, 0f)), triple.exposureCompensation)
        assertEquals(Capability.NotImplemented, triple.photo)
        assertEquals(Capability.NotImplemented, triple.video)
        assertEquals(Capability.NotImplemented, triple.audio)

        val webcam = capabilitiesOf(
            Configuration.Done(usb.formats[0], 1.0..1.0, 0f..0f), mainZoomFactor = 1.0)
        assertEquals(Capability.Unsupported, webcam.zoomRatio)
        assertEquals(Capability.Unsupported, webcam.exposureCompensation)
    }

    /** [this], listing [formats] instead of its own. */
    private fun CaptureDevice.copyWithFormats(vararg formats: DeviceFormat) =
        CaptureDevice(uniqueId, kind, position, name, constituents, switchOverZoomFactors, formats.toList())
}
