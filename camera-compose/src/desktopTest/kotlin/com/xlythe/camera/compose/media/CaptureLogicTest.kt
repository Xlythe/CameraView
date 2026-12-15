package com.xlythe.camera.compose.media

import com.xlythe.camera.compose.GeoLocation
import com.xlythe.camera.compose.MediaOrientation
import com.xlythe.camera.compose.MimeType
import okio.Path.Companion.toPath
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What capture decides without the media runtime: EXIF, timestamps, geometry and support. */
class CaptureLogicTest {
    /**
     * A picture's location is EXIF's GPS IFD as camera-view writes an Android fix's: degrees,
     * minutes and seconds, the hemispheres, and what else is known; nothing of it where none.
     */
    @Test
    fun exifSaysWhereThePictureWasTaken() {
        val place = GeoLocation(
            -33.8568, 151.2153, altitude = -12.5, accuracy = 4f, speed = 2.5f, bearing = 271f,
            time = 1_765_700_000_123L)
        val tiff = ExifWriter.tiff(
            ExifMetadata(MediaOrientation.NORMAL, 4, 4, Instant.EPOCH, location = place))

        val gps = assertNotNull(ExifReader.gps(tiff))
        assertEquals("02030000", gps[0x0000])
        assertEquals("S", gps[0x0001])
        // 33.8568 degrees: 33 degrees, 51 minutes, 24.48 seconds.
        assertEquals("33/1 51/1 244800/10000", gps[0x0002])
        assertEquals("E", gps[0x0003])
        // 151.2153 degrees: 151 degrees, 12 minutes, 55.08 seconds.
        assertEquals("151/1 12/1 550800/10000", gps[0x0004])
        assertEquals("01", gps[0x0005], "below sea level")
        assertEquals("12500/1000", gps[0x0006])
        assertEquals("8/1 13/1 20123/1000", gps[0x0007])
        assertEquals("K", gps[0x000C])
        assertEquals("9000/1000", gps[0x000D], "2.5 m/s in km/h")
        assertEquals("T", gps[0x000E])
        assertEquals("271000/1000", gps[0x000F])
        assertEquals("WGS-84", gps[0x0012])
        assertEquals("2025:12:14", gps[0x001D])
        assertEquals("4000/1000", gps[0x001F])
        // The Exif IFD is where it was.
        assertEquals("0232".toByteArray().joinToString("") { "%02x".format(it) }, ExifReader.read(tiff)[0x9000])

        val bare = ExifReader.gps(
            ExifWriter.tiff(
                ExifMetadata(MediaOrientation.NORMAL, 4, 4, Instant.EPOCH, location = GeoLocation(1.0, -2.0))))
        assertEquals(setOf(0x0000, 0x0001, 0x0002, 0x0003, 0x0004, 0x0012), assertNotNull(bare).keys)
        assertEquals("N", bare[0x0001])
        assertEquals("W", bare[0x0003])

        assertNull(ExifReader.gps(ExifWriter.tiff(ExifMetadata(MediaOrientation.NORMAL, 4, 4, Instant.EPOCH))))
    }

    @Test
    fun exifHoldsEveryFieldThereIsDataForAndWhatTheStandardRequires() {
        val taken = Instant.parse("2026-12-14T06:30:15.042Z")
        val tiff = ExifWriter.tiff(
            ExifMetadata(
                orientation = MediaOrientation.FLIP_HORIZONTAL,
                width = 1280,
                height = 720,
                capturedAt = taken,
                zone = ZoneId.of("Asia/Kolkata"),
                make = "Acme",
                model = "Webcam HD",
            ),
        )

        val tags = ExifReader.read(tiff)

        assertEquals("MM", String(tiff, 0, 2, Charsets.US_ASCII))
        assertEquals("Acme", tags[0x010F])
        assertEquals("Webcam HD", tags[0x0110])
        assertEquals("2", tags[0x0112])
        assertEquals("72/1", tags[0x011A])
        assertEquals("72/1", tags[0x011B])
        assertEquals("2", tags[0x0128])
        // 06:30 UTC is 12:00 in India, five and a half hours ahead.
        assertEquals("2026:12:14 12:00:15", tags[0x0132])
        assertEquals("1", tags[0x0213])
        assertEquals("30323332", tags[0x9000])
        assertEquals("2026:12:14 12:00:15", tags[0x9003])
        assertEquals("2026:12:14 12:00:15", tags[0x9004])
        assertEquals("+05:30", tags[0x9010])
        assertEquals("+05:30", tags[0x9011])
        assertEquals("+05:30", tags[0x9012])
        assertEquals("01020300", tags[0x9101])
        assertEquals("0", tags[0x9209])
        assertEquals("042", tags[0x9290])
        assertEquals("042", tags[0x9291])
        assertEquals("042", tags[0x9292])
        assertEquals("30313030", tags[0xA000])
        assertEquals("1", tags[0xA001])
        assertEquals("1280", tags[0xA002])
        assertEquals("720", tags[0xA003])
    }

    @Test
    fun exifLeavesOutWhatItHasNoDataForAndWritesUtcAsAnOffset() {
        val tags = ExifReader.read(
            ExifWriter.tiff(
                ExifMetadata(
                    MediaOrientation.ROTATE_90, 10, 20, Instant.EPOCH, ZoneOffset.UTC,
                    compressedYCbCr = false,
                ),
            ),
        )

        assertNull(tags[0x010F])
        assertNull(tags[0x0110])
        assertNull(tags[0x0213])
        assertNull(tags[0x9101])
        assertEquals("6", tags[0x0112])
        assertEquals("+00:00", tags[0x9010])
        assertEquals("1970:01:01 00:00:00", tags[0x0132])
    }

    /** A capture shrinks to its lines along its shorter side, keeping its shape and its turn. */
    @Test
    fun aCaptureShrinksToItsLinesKeepingItsShape() {
        val crop = CropRect(0, 0, 1920, 1080)
        assertEquals(1920 to 1080, CaptureGeometry(crop = crop).scaledSize(crop, even = true))
        assertEquals(1920 to 1080, CaptureGeometry(lines = 1080).scaledSize(crop, even = true))
        assertEquals(1280 to 720, CaptureGeometry(lines = 720).scaledSize(crop, even = true))
        assertEquals(853 to 480, CaptureGeometry(lines = 480).scaledSize(crop, even = false))
        // A video's sides stay even, as 4:2:0 chroma needs.
        assertEquals(852 to 480, CaptureGeometry(lines = 480).scaledSize(crop, even = true))
        // The shorter side is the crop's own, before a quarter turn swaps the sides.
        val turned = CaptureGeometry(rotationDegrees = 90, lines = 480)
        assertEquals(480 to 852, turned.upright(turned.scaledSize(crop, even = true)))

        assertEquals("", CaptureGeometry().videoscale(crop, 1920 to 1080))
        assertEquals(
            " ! videoscale add-borders=false ! " +
                "video/x-raw,width=1280,height=720,pixel-aspect-ratio=1/1",
            CaptureGeometry(lines = 720).videoscale(crop, 1280 to 720))
        assertFailsWith<IllegalArgumentException> { CaptureGeometry(lines = 0) }
    }

    @Test
    fun eachOrientationIsWrittenAsItsExifValue() {
        MediaOrientation.entries.forEachIndexed { index, orientation ->
            val tags = ExifReader.read(ExifWriter.tiff(ExifMetadata(orientation, 1, 1, Instant.EPOCH)))
            assertEquals("${index + 1}", tags[0x0112], "$orientation")
        }
    }

    @Test
    fun exifGoesStraightAfterAJpegsStartInPlaceOfJfif() {
        // SOI, a JFIF APP0, a DQT, then EOI: the segments the encoder writes, cut short.
        val jfif = byteArrayOf(0xFF.b, 0xE0.b, 0, 16) + "JFIF".toByteArray() + ByteArray(10)
        val dqt = byteArrayOf(0xFF.b, 0xDB.b, 0, 4, 1, 2)
        val jpeg = byteArrayOf(0xFF.b, 0xD8.b) + jfif + dqt + byteArrayOf(0xFF.b, 0xD9.b)
        val tiff = ExifWriter.tiff(ExifMetadata(MediaOrientation.NORMAL, 4, 4, Instant.EPOCH))

        val out = ExifWriter.intoJpeg(jpeg, tiff)

        val (read, markers) = ExifReader.fromJpeg(out)
        assertContentEquals(tiff, read)
        assertEquals(listOf(0xE1), markers)
        assertContentEquals(dqt + byteArrayOf(0xFF.b, 0xD9.b), out.copyOfRange(out.size - 8, out.size))
        assertFailsWith<IllegalArgumentException> { ExifWriter.intoJpeg(byteArrayOf(1, 2, 3, 4), tiff) }
    }

    @Test
    fun exifGoesInAPngChunkAfterItsHeaderWithAValidCrc() {
        val ihdr = chunk("IHDR", ByteArray(13))
        val png = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10) + ihdr + chunk("IDAT", ByteArray(5)) +
            chunk("IEND", ByteArray(0))
        val tiff = ExifWriter.tiff(ExifMetadata(MediaOrientation.NORMAL, 4, 4, Instant.EPOCH))

        val (read, types) = ExifReader.fromPng(ExifWriter.intoPng(png, tiff))

        assertContentEquals(tiff, read)
        assertEquals(listOf("IHDR", "eXIf", "IDAT", "IEND"), types)
    }

    @Test
    fun geometryTurnsAndMirrorsAsExifAndVideoflipSayIt() {
        val expected = mapOf(
            (0 to false) to (MediaOrientation.NORMAL to "identity"),
            (0 to true) to (MediaOrientation.FLIP_HORIZONTAL to "horiz"),
            (90 to false) to (MediaOrientation.ROTATE_90 to "90r"),
            (90 to true) to (MediaOrientation.TRANSPOSE to "ul-lr"),
            (180 to false) to (MediaOrientation.ROTATE_180 to "180"),
            (180 to true) to (MediaOrientation.FLIP_VERTICAL to "vert"),
            (270 to false) to (MediaOrientation.ROTATE_270 to "90l"),
            (270 to true) to (MediaOrientation.TRANSVERSE to "ur-ll"),
        )
        for ((key, value) in expected) {
            val geometry = CaptureGeometry(key.first, key.second)
            assertEquals(value.first, geometry.orientation, "$key")
            assertEquals(value.second, geometry.direction, "$key")
        }
        assertFailsWith<IllegalArgumentException> { CaptureGeometry(rotationDegrees = 45) }
    }

    @Test
    fun aCropIsHeldInsideTheFrameAndEvenForVideo() {
        val geometry = CaptureGeometry(90, crop = CropRect(101, 51, 999, 333))

        assertEquals(CropRect(101, 51, 539, 333), geometry.cropIn(640, 480, even = false))
        assertEquals(CropRect(100, 50, 540, 334), geometry.cropIn(640, 480, even = true))
        assertEquals(CropRect(0, 0, 640, 480), CaptureGeometry().cropIn(640, 480, even = true))
        assertEquals(CropRect(2, 0, 638, 480), CaptureGeometry(crop = CropRect(3, 0, 637, 480)).cropIn(640, 480, even = true))
        assertEquals(334 to 540, geometry.uprightSize(CropRect(100, 50, 540, 334)))
        assertEquals(
            "videocrop left=100 top=50 right=0 bottom=96",
            geometry.videocrop(CropRect(100, 50, 540, 334), 640, 480),
        )
    }

    @Test
    fun rawVideoCapsAreRead() {
        assertEquals(
            VideoFormat("BGRA", 1280, 720, 30.0),
            VideoFormat.parse(
                "video/x-raw, format=(string)BGRA, width=(int)1280, height=(int)720, " +
                    "framerate=(fraction)30/1, multiview-mode=(string)mono"),
        )
        assertEquals(
            VideoFormat("NV12", 640, 480, null),
            VideoFormat.parse("video/x-raw, format=(string)NV12, width=(int)640, height=(int)480, framerate=(fraction)0/1"),
        )
        assertNull(VideoFormat.parse("audio/x-raw, rate=(int)48000"))
        assertNull(VideoFormat.parse("video/x-raw, format=(string)BGRA"))
    }

    @Test
    fun aMissingEncoderIsUnsupportedAndSaysWhatProvidesIt() {
        val has = setOf(
            "appsrc", "appsink", "queue", "videoconvert", "videocrop", "videoflip", "mp4mux",
            "filesink", "h264parse", "openh264enc", "audioconvert", "audioresample", "aacparse",
        )
        val catalog = EncoderCatalog(DesktopOs.LINUX, { it in has }, "GStreamer 1.24.2 from a test")

        assertIs<EncoderSupport.Supported>(catalog.video(VideoCodec.H264))
        val hevc = assertIs<EncoderSupport.Unsupported>(catalog.video(VideoCodec.HEVC))
        assertEquals(listOf("vah265enc", "h265parse"), hevc.missing)
        assertTrue("gstreamer1.0-plugins-bad" in hevc.message, hevc.message)
        val jpeg = assertIs<EncoderSupport.Unsupported>(catalog.still(StillFormat.JPEG))
        assertEquals(listOf("jpegenc"), jpeg.missing)
        assertTrue("gstreamer1.0-plugins-good" in jpeg.message, jpeg.message)
        val aac = assertIs<EncoderSupport.Unsupported>(catalog.audio())
        assertEquals(listOf("avenc_aac or fdkaacenc or voaacenc"), aac.missing)
        assertTrue("gstreamer1.0-libav" in aac.message, aac.message)
        assertEquals(EncoderSupport.NotImplemented, catalog.still(StillFormat.HEIC))
        assertNull(catalog.microphone())

        val mac = EncoderCatalog(DesktopOs.MACOS, { true }, "a test")
        assertEquals("vtenc_h265", (mac.video(VideoCodec.HEVC) as EncoderSupport.Supported).elements.first())
        assertEquals("atenc", (mac.audio() as EncoderSupport.Supported).elements.first())
        assertEquals("osxaudiosrc", mac.microphone())
        assertEquals("wasapi2src", EncoderCatalog(DesktopOs.WINDOWS, { true }, "a test").microphone())
        assertTrue(EncoderCatalog(DesktopOs.WINDOWS, { true }, "a test").direct3d)
        assertFalse(EncoderCatalog(DesktopOs.WINDOWS, { it != "d3d11convert" }, "a test").direct3d)
        assertFalse(mac.direct3d, "Direct3D is Windows's")
    }

    @Test
    fun theDesktopLibraryUsesTheUsersFoldersAndNamesItemsByTime() {
        val time = LocalDateTime.of(2026, 12, 14, 1, 2, 3)
        assertEquals("IMG_20261214_010203", DesktopLibrary.name(MimeType.JPEG, time))
        assertEquals("IMG_20261214_010203", DesktopLibrary.name(MimeType("image/png"), time))
        assertEquals("VID_20261214_010203", DesktopLibrary.name(MimeType.MP4, time))

        val dirs = """
            # This file is written by xdg-user-dirs-update
            XDG_DESKTOP_DIR="${'$'}HOME/Desktop"
            XDG_PICTURES_DIR="${'$'}HOME/Bilder"
            XDG_VIDEOS_DIR="/media/videos"
            XDG_MUSIC_DIR="${'$'}HOME/"
        """.trimIndent()
        val home = File(System.getProperty("java.io.tmpdir"), "home").path
        assertEquals(File(home, "Bilder").path.toPath(), DesktopFolders.xdgUserDir(dirs, "XDG_PICTURES_DIR", home))
        assertEquals("/media/videos".toPath(), DesktopFolders.xdgUserDir(dirs, "XDG_VIDEOS_DIR", home))
        assertNull(DesktopFolders.xdgUserDir(dirs, "XDG_MUSIC_DIR", home), "the home folder turns it off")
        assertNull(DesktopFolders.xdgUserDir(dirs, "XDG_TEMPLATES_DIR", home))
        assertNull(DesktopFolders.xdgUserDir(null, "XDG_PICTURES_DIR", home))

        val platform = DesktopPlatform.current() ?: return
        val folders = DesktopFolders.of(platform.os)
        val user = File(System.getProperty("user.home")).absolutePath
        assertTrue(folders.pictures.toString().startsWith(user) || platform.os == DesktopOs.LINUX, "${folders.pictures}")
        assertTrue(folders.videos.toString() != folders.pictures.toString())
        println("Library folders on ${platform.os}: ${folders.pictures} and ${folders.videos}")
    }

    private fun chunk(type: String, data: ByteArray): ByteArray {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val crc = java.util.zip.CRC32().apply {
            update(typeBytes)
            update(data)
        }.value
        return int32(data.size.toLong()) + typeBytes + data + int32(crc)
    }

    private fun int32(value: Long) = byteArrayOf(
        (value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte())

    /** This as a byte, for bytes written as unsigned hex. */
    private val Int.b: Byte
        get() = toByte()
}
