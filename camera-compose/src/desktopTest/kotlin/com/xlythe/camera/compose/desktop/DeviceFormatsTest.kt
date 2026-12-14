package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CameraFormat
import com.xlythe.camera.compose.Resolution
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A device's caps, mapped to the formats the session lists and the caps each is opened with. */
class DeviceFormatsTest {
    /**
     * A Logitech C922 on Linux, as its v4l2 caps list it (cut to three sizes): raw YUY2 is slow
     * at its larger sizes, where JPEG runs at 30.
     */
    private val webcam = "video/x-raw, format=(string)YUY2, width=(int)1920, height=(int)1080, " +
        "pixel-aspect-ratio=(fraction)1/1, framerate=(fraction)5/1; " +
        "video/x-raw, format=(string)YUY2, width=(int)1280, height=(int)720, " +
        "pixel-aspect-ratio=(fraction)1/1, framerate=(fraction){ 10/1, 15/2, 5/1 }; " +
        "video/x-raw, format=(string)YUY2, width=(int)640, height=(int)480, " +
        "pixel-aspect-ratio=(fraction)1/1, framerate=(fraction){ 30/1, 24/1, 20/1, 15/1, 10/1, 15/2, 5/1 }; " +
        "image/jpeg, width=(int)1920, height=(int)1080, pixel-aspect-ratio=(fraction)1/1, " +
        "framerate=(fraction){ 60/1, 30/1, 24/1 }; " +
        "image/jpeg, width=(int)1280, height=(int)720, pixel-aspect-ratio=(fraction)1/1, " +
        "framerate=(fraction){ 60/1, 30/1 }; " +
        "video/x-h264, stream-format=(string)byte-stream, width=(int)3840, height=(int)2160, " +
        "framerate=(fraction)30/1"

    @Test
    fun eachSizeIsOneFormatWithEveryRateItsPixelFormatsReach() {
        val formats = DeviceFormats.of(webcam).formats

        assertEquals(
            listOf(
                CameraFormat(Resolution(1920, 1080), listOf(60f..60f, 30f..30f, 24f..24f, 5f..5f)),
                CameraFormat(Resolution(1280, 720), listOf(60f..60f, 30f..30f, 10f..10f, 7.5f..7.5f, 5f..5f)),
                CameraFormat(
                    Resolution(640, 480),
                    listOf(30f..30f, 24f..24f, 20f..20f, 15f..15f, 10f..10f, 7.5f..7.5f, 5f..5f)),
            ),
            formats,
            "H.264, which isn't decoded, lists no 4K format")
    }

    @Test
    fun eachFormatStreamsAtItsFastestRateInRawFramesWhereTheyReachItElseJpeg() {
        val device = DeviceFormats.of(webcam)
        val (full, hd, vga) = device.formats

        assertEquals("image/jpeg,width=1920,height=1080,framerate=60/1", device.streamCaps(full)?.caps)
        assertEquals("image/jpeg,width=1280,height=720,framerate=60/1", device.streamCaps(hd)?.caps)
        assertEquals(
            "video/x-raw,format=YUY2,width=640,height=480,framerate=30/1", device.streamCaps(vga)?.caps)
        assertNull(device.streamCaps(CameraFormat(Resolution(800, 600), listOf(30f..30f))))
    }

    @Test
    fun theDefaultIsTheLargestUpToFullHdAtThirtyOrFaster() {
        assertEquals(Resolution(1920, 1080), DeviceFormats.of(webcam).default()?.resolution)

        val slowOnly = DeviceFormats.of(
            "video/x-raw, format=(string)NV12, width=(int)3840, height=(int)2160, framerate=(fraction)15/1; " +
                "video/x-raw, format=(string)NV12, width=(int)2560, height=(int)1440, framerate=(fraction)24/1; " +
                "video/x-raw, format=(string)NV12, width=(int)1280, height=(int)720, framerate=(fraction)24/1")
        // None reaches 30, so the fastest, and the largest of those.
        assertEquals(Resolution(2560, 1440), slowOnly.default()?.resolution)

        val ntsc = DeviceFormats.of(
            "video/x-raw, format=(string)UYVY, width=(int)1920, height=(int)1080, " +
                "framerate=(fraction)30000/1001")
        assertEquals(Resolution(1920, 1080), ntsc.default()?.resolution, "29.97 counts as 30")
    }

    @Test
    fun aDeviceThatTakesAnySizeListsTheStandardSizesInItsRange() {
        // A virtual camera's caps: any size up to 1920x1080, rates as a range.
        val device = DeviceFormats.of(
            "video/x-raw, format=(string){ BGRA, NV12 }, width=(int)[ 320, 1920 ], " +
                "height=(int)[ 240, 1080 ], framerate=(fraction)[ 1/1, 60/1 ]")

        assertEquals(
            // 1600x1200 is taller than the range allows.
            listOf(
                Resolution(1920, 1080), Resolution(1280, 960), Resolution(1280, 720),
                Resolution(1024, 768), Resolution(800, 600), Resolution(640, 480),
                Resolution(640, 360), Resolution(320, 240),
            ),
            device.formats.map { it.resolution })
        assertTrue(device.formats.all { it.frameRates == listOf(1f..60f) })
        // BGRA needs no conversion, so it's picked over NV12.
        assertEquals(
            "video/x-raw,format=BGRA,width=1280,height=720,framerate=60/1",
            device.streamCaps(device.formats.first { it.resolution == Resolution(1280, 720) })?.caps)
    }

    @Test
    fun formatsInMemoryTheJvmCantReadAndUnknownRatesAreLeftOut() {
        val device = DeviceFormats.of(
            "video/x-raw(memory:GLMemory), format=(string)BGRA, width=(int)1920, height=(int)1080, " +
                "framerate=(fraction)30/1; " +
                "video/x-raw(memory:SystemMemory), format=(string)NV12, width=(int)1280, " +
                "height=(int)720, framerate=(fraction)30/1; " +
                "video/x-raw, format=(string)NV12, width=(int)640, height=(int)480, " +
                "framerate=(fraction)0/1; " +
                "video/x-raw, format=(string)NV12, width=(int)320, height=(int)240")

        assertEquals(listOf(CameraFormat(Resolution(1280, 720), listOf(30f..30f))), device.formats)
    }

    @Test
    fun theSameSizeInSeveralStructuresMergesItsRates() {
        // AVFoundation lists one structure per format and rate range.
        val device = DeviceFormats.of(
            "video/x-raw, format=(string)NV12, width=(int)1280, height=(int)720, " +
                "framerate=(fraction)[ 1/1, 30/1 ]; " +
                "video/x-raw, format=(string)NV12, width=(int)1280, height=(int)720, " +
                "framerate=(fraction)[ 1/1, 60/1 ]; " +
                "video/x-raw, format=(string)UYVY, width=(int)1280, height=(int)720, " +
                "framerate=(fraction)[ 1/1, 30/1 ]")

        assertEquals(listOf(CameraFormat(Resolution(1280, 720), listOf(1f..60f, 1f..30f))), device.formats)
        assertEquals(
            "video/x-raw,format=NV12,width=1280,height=720,framerate=60/1",
            device.streamCaps(device.formats.single())?.caps)
    }

    @Test
    fun ratesCompareAsFractions() {
        assertEquals(0, FrameRate(30, 1).compareTo(FrameRate(60, 2)))
        assertTrue(FrameRate(30000, 1001) < FrameRate(30, 1))
        assertNull(FrameRate.parse("30"))
        assertNull(FrameRate.parse("30/0"))
        assertEquals(FrameRate(15, 2), FrameRate.parse(" 15/2 "))
    }
}
