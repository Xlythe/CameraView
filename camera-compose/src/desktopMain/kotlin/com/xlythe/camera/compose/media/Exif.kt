package com.xlythe.camera.compose.media

import com.xlythe.camera.compose.GeoLocation
import com.xlythe.camera.compose.MediaOrientation
import com.xlythe.camera.compose.exifValue
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.CRC32
import kotlin.math.abs
import kotlin.math.roundToLong

/** What a picture's EXIF says about it. */
internal data class ExifMetadata(
    /** How to turn the stored pixels upright. */
    val orientation: MediaOrientation,
    /** The stored width, in pixels. */
    val width: Int,
    /** The stored height, in pixels. */
    val height: Int,
    /** When the picture was taken. */
    val capturedAt: Instant,
    /** The time zone it was taken in, whose offset the EXIF records beside the local time. */
    val zone: ZoneId = ZoneId.systemDefault(),
    /** The camera's maker, where the system names one. */
    val make: String? = null,
    /** The camera's name, such as a webcam's model, where the system names one. */
    val model: String? = null,
    /**
     * Whether the picture is a JPEG, whose EXIF adds the two fields that describe its YCbCr
     * samples, which the standard requires of a compressed picture and other formats don't have.
     */
    val compressedYCbCr: Boolean = true,
    /** Where the picture was taken, written as the GPS fields, or null to say nothing of it. */
    val location: GeoLocation? = null,
    /**
     * Whether the library processed the picture after the camera took it, as a photo mode does,
     * which EXIF's custom rendered field says.
     */
    val processed: Boolean = false,
    /**
     * The scene the picture was processed for, as EXIF's scene capture type numbers it: 2 for a
     * portrait, 3 for night; null to leave it out, which reads as standard.
     */
    val sceneCaptureType: Int? = null,
)

/**
 * Writes EXIF 2.32 as the TIFF structure both containers carry it in: a JPEG's APP1 segment and a
 * PNG's eXIf chunk. Big-endian, as camera makers write it. It holds every field there's data for:
 * the orientation, the stored size, when the picture was taken with its sub-second and UTC offset,
 * the camera's name and where it was taken, along with the fields EXIF requires of every picture.
 */
internal object ExifWriter {
    /** EXIF's TIFF structure for [metadata]. */
    fun tiff(metadata: ExifMetadata): ByteArray {
        val local = ZonedDateTime.ofInstant(metadata.capturedAt, metadata.zone)
        val dateTime = DATE_TIME.format(local)
        val subSec = String.format(Locale.ROOT, "%03d", local.nano / 1_000_000)
        val offset = OFFSET.format(local).let { if (it == "Z") "+00:00" else it }

        val primary = mutableListOf<Entry>()
        metadata.make?.let { primary += ascii(TAG_MAKE, it) }
        metadata.model?.let { primary += ascii(TAG_MODEL, it) }
        primary += short(TAG_ORIENTATION, metadata.orientation.exifValue)
        primary += rational(TAG_X_RESOLUTION, 72, 1)
        primary += rational(TAG_Y_RESOLUTION, 72, 1)
        primary += short(TAG_RESOLUTION_UNIT, RESOLUTION_UNIT_INCHES)
        primary += ascii(TAG_DATE_TIME, dateTime)
        if (metadata.compressedYCbCr) primary += short(TAG_YCBCR_POSITIONING, YCBCR_CENTERED)

        val exif = mutableListOf<Entry>()
        exif += undefined(TAG_EXIF_VERSION, "0232".toByteArray(Charsets.US_ASCII))
        exif += ascii(TAG_DATE_TIME_ORIGINAL, dateTime)
        exif += ascii(TAG_DATE_TIME_DIGITIZED, dateTime)
        exif += ascii(TAG_OFFSET_TIME, offset)
        exif += ascii(TAG_OFFSET_TIME_ORIGINAL, offset)
        exif += ascii(TAG_OFFSET_TIME_DIGITIZED, offset)
        if (metadata.compressedYCbCr) {
            exif += undefined(TAG_COMPONENTS_CONFIGURATION, byteArrayOf(1, 2, 3, 0))
        }
        exif += short(TAG_FLASH, FLASH_DID_NOT_FIRE)
        exif += ascii(TAG_SUB_SEC_TIME, subSec)
        exif += ascii(TAG_SUB_SEC_TIME_ORIGINAL, subSec)
        exif += ascii(TAG_SUB_SEC_TIME_DIGITIZED, subSec)
        exif += undefined(TAG_FLASHPIX_VERSION, "0100".toByteArray(Charsets.US_ASCII))
        exif += short(TAG_COLOR_SPACE, COLOR_SPACE_SRGB)
        exif += long(TAG_PIXEL_X_DIMENSION, metadata.width.toLong())
        exif += long(TAG_PIXEL_Y_DIMENSION, metadata.height.toLong())
        if (metadata.processed) exif += short(TAG_CUSTOM_RENDERED, CUSTOM_PROCESS)
        metadata.sceneCaptureType?.let { exif += short(TAG_SCENE_CAPTURE_TYPE, it) }

        val gps = metadata.location?.let(::gpsEntries)

        // IFD0 follows the 8-byte header; the Exif IFD follows IFD0 and its values, and the GPS
        // IFD follows the Exif IFD and its.
        val pointers = listOfNotNull(
            long(TAG_EXIF_IFD_POINTER, 0), gps?.let { long(TAG_GPS_IFD_POINTER, 0) })
        val exifOffset = HEADER_SIZE + ifdSize(primary + pointers)
        val gpsOffset = exifOffset + ifdSize(exif)
        val out = Tiff()
        out.header(firstIfd = HEADER_SIZE)
        out.ifd(
            primary + listOfNotNull(
                long(TAG_EXIF_IFD_POINTER, exifOffset.toLong()),
                gps?.let { long(TAG_GPS_IFD_POINTER, gpsOffset.toLong()) },
            ),
            HEADER_SIZE,
        )
        out.ifd(exif, exifOffset)
        gps?.let { out.ifd(it, gpsOffset) }
        return out.bytes()
    }

    /**
     * [location] as the GPS IFD's fields, as camera-view writes an Android fix: the coordinates
     * in WGS 84, and the altitude above sea level, speed in kilometres an hour, track from true
     * north, accuracy and the fix's UTC date and time where they're known.
     */
    private fun gpsEntries(location: GeoLocation): List<Entry> {
        val gps = mutableListOf<Entry>()
        gps += Entry(TAG_GPS_VERSION_ID, TYPE_BYTE, 4, byteArrayOf(2, 3, 0, 0))
        gps += ascii(TAG_GPS_LATITUDE_REF, if (location.latitude < 0) "S" else "N")
        gps += degrees(TAG_GPS_LATITUDE, location.latitude)
        gps += ascii(TAG_GPS_LONGITUDE_REF, if (location.longitude < 0) "W" else "E")
        gps += degrees(TAG_GPS_LONGITUDE, location.longitude)
        location.altitude?.let {
            gps += Entry(TAG_GPS_ALTITUDE_REF, TYPE_BYTE, 1, byteArrayOf(if (it < 0) 1 else 0))
            gps += decimal(TAG_GPS_ALTITUDE, abs(it))
        }
        location.time?.let { millis ->
            val utc = ZonedDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneOffset.UTC)
            gps += rationals(
                TAG_GPS_TIME_STAMP,
                utc.hour.toLong() to 1L,
                utc.minute.toLong() to 1L,
                (utc.second * 1000L + utc.nano / 1_000_000) to 1000L,
            )
            gps += ascii(TAG_GPS_DATE_STAMP, GPS_DATE.format(utc))
        }
        location.speed?.let {
            gps += ascii(TAG_GPS_SPEED_REF, "K")
            gps += decimal(TAG_GPS_SPEED, it * 3.6)
        }
        location.bearing?.let {
            gps += ascii(TAG_GPS_TRACK_REF, "T")
            gps += decimal(TAG_GPS_TRACK, it.toDouble())
        }
        gps += ascii(TAG_GPS_MAP_DATUM, "WGS-84")
        location.accuracy?.let { gps += decimal(TAG_GPS_H_POSITIONING_ERROR, it.toDouble()) }
        return gps
    }

    /** [value]'s magnitude in degrees, minutes and seconds to a ten-thousandth, as GPS keeps it. */
    private fun degrees(tag: Int, value: Double): Entry {
        val tenThousandths = (abs(value) * 3600 * 10_000).roundToLong()
        val seconds = tenThousandths % (60 * 10_000)
        val minutes = tenThousandths / (60 * 10_000) % 60
        val whole = tenThousandths / (3600 * 10_000)
        return rationals(tag, whole to 1L, minutes to 1L, seconds to 10_000L)
    }

    /** [value], which isn't negative, to a thousandth. */
    private fun decimal(tag: Int, value: Double) = rationals(tag, (value * 1000).roundToLong() to 1000L)

    /**
     * [jpeg] with [tiff] in an APP1 segment straight after its start of image, where EXIF puts it,
     * in place of the encoder's JFIF APP0 segment, which EXIF doesn't allow beside it.
     */
    fun intoJpeg(jpeg: ByteArray, tiff: ByteArray): ByteArray {
        require(jpeg.size >= 4 && jpeg.u8(0) == 0xFF && jpeg.u8(1) == SOI) { "Not a JPEG" }
        val segment = EXIF_HEADER.size + tiff.size
        require(segment + 2 <= MAX_SEGMENT) { "EXIF of ${tiff.size} bytes doesn't fit APP1" }
        // Skips any JFIF APP0 segments the encoder wrote after the start of image.
        var rest = 2
        while (rest + 4 <= jpeg.size && jpeg.u8(rest) == 0xFF && jpeg.u8(rest + 1) == APP0) {
            rest += 2 + ((jpeg.u8(rest + 2) shl 8) or jpeg.u8(rest + 3))
        }
        val out = ByteArrayOutputStream(jpeg.size + segment + 4)
        out.write(jpeg, 0, 2)
        out.write(0xFF)
        out.write(APP1)
        out.write((segment + 2) shr 8)
        out.write((segment + 2) and 0xFF)
        out.write(EXIF_HEADER)
        out.write(tiff)
        out.write(jpeg, rest, jpeg.size - rest)
        return out.toByteArray()
    }

    /** [png] with [tiff] in an eXIf chunk after its header chunk, before its image data. */
    fun intoPng(png: ByteArray, tiff: ByteArray): ByteArray {
        require(png.size > PNG_HEADER_END && png.copyOf(PNG_SIGNATURE.size).contentEquals(PNG_SIGNATURE)) {
            "Not a PNG"
        }
        val type = "eXIf".toByteArray(Charsets.US_ASCII)
        val crc = CRC32().apply {
            update(type)
            update(tiff)
        }
        val out = ByteArrayOutputStream(png.size + tiff.size + 12)
        // The signature and IHDR, which is always first and always 13 bytes long.
        out.write(png, 0, PNG_HEADER_END)
        out.write(int32(tiff.size.toLong()))
        out.write(type)
        out.write(tiff)
        out.write(int32(crc.value))
        out.write(png, PNG_HEADER_END, png.size - PNG_HEADER_END)
        return out.toByteArray()
    }

    /** One IFD entry: a tag, its TIFF type, its count and its value's bytes. */
    private class Entry(
        /** The tag number. */
        val tag: Int,
        /** The TIFF field type. */
        val type: Int,
        /** How many values of the type there are. */
        val count: Int,
        /** The values, big-endian; stored in the entry when 4 bytes or fewer, else after it. */
        val value: ByteArray,
    )

    /** The bytes an IFD of [entries] and the values that don't fit in them takes. */
    private fun ifdSize(entries: List<Entry>): Int =
        2 + entries.size * 12 + 4 + entries.sumOf { if (it.value.size > 4) padded(it.value.size) else 0 }

    /** [size] rounded up to a whole word, as TIFF offsets are. */
    private fun padded(size: Int): Int = size + (size and 1)

    /** Builds the TIFF bytes. */
    private class Tiff {
        /** What's been written. */
        private val out = ByteArrayOutputStream()

        fun header(firstIfd: Int) {
            out.write("MM".toByteArray(Charsets.US_ASCII))
            out.write(int16(42))
            out.write(int32(firstIfd.toLong()))
        }

        /** Writes an IFD of [entries], sorted by tag as TIFF requires, at [offset]. */
        fun ifd(entries: List<Entry>, offset: Int) {
            check(out.size() == offset) { "IFD at ${out.size()}, expected $offset" }
            val sorted = entries.sortedBy { it.tag }
            var data = offset + 2 + sorted.size * 12 + 4
            val values = ByteArrayOutputStream()
            out.write(int16(sorted.size))
            for (entry in sorted) {
                out.write(int16(entry.tag))
                out.write(int16(entry.type))
                out.write(int32(entry.count.toLong()))
                if (entry.value.size <= 4) {
                    out.write(entry.value.copyOf(4))
                } else {
                    out.write(int32(data.toLong()))
                    values.write(entry.value)
                    if (entry.value.size % 2 == 1) values.write(0)
                    data += padded(entry.value.size)
                }
            }
            // No IFD follows: there's no thumbnail.
            out.write(int32(0))
            values.writeTo(out)
        }

        fun bytes(): ByteArray = out.toByteArray()
    }

    private fun ascii(tag: Int, value: String): Entry {
        val bytes = value.toByteArray(Charsets.US_ASCII) + 0
        return Entry(tag, TYPE_ASCII, bytes.size, bytes)
    }

    private fun short(tag: Int, value: Int) = Entry(tag, TYPE_SHORT, 1, int16(value))

    private fun long(tag: Int, value: Long) = Entry(tag, TYPE_LONG, 1, int32(value))

    private fun rational(tag: Int, numerator: Long, denominator: Long) =
        Entry(tag, TYPE_RATIONAL, 1, int32(numerator) + int32(denominator))

    private fun rationals(tag: Int, vararg values: Pair<Long, Long>) = Entry(
        tag,
        TYPE_RATIONAL,
        values.size,
        values.fold(ByteArray(0)) { bytes, (numerator, denominator) ->
            bytes + int32(numerator) + int32(denominator)
        },
    )

    private fun undefined(tag: Int, value: ByteArray) = Entry(tag, TYPE_UNDEFINED, value.size, value)

    private fun int16(value: Int) = byteArrayOf((value shr 8).toByte(), value.toByte())

    private fun int32(value: Long) = byteArrayOf(
        (value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte())

    private fun ByteArray.u8(index: Int): Int = this[index].toInt() and 0xFF

    /** EXIF's local date and time. */
    private val DATE_TIME = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss", Locale.ROOT)

    /** GPSDateStamp's UTC date. */
    private val GPS_DATE = DateTimeFormatter.ofPattern("yyyy:MM:dd", Locale.ROOT)

    /** EXIF's offset from UTC, such as +05:30; UTC itself comes out as Z and is written +00:00. */
    private val OFFSET = DateTimeFormatter.ofPattern("XXX", Locale.ROOT)

    /** What starts an APP1 segment's EXIF. */
    private val EXIF_HEADER = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0, 0)

    /** A PNG's first eight bytes. */
    private val PNG_SIGNATURE = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

    /** Where a PNG's IHDR chunk ends: the signature, then its length, type, 13 bytes and CRC. */
    private const val PNG_HEADER_END = 8 + 4 + 4 + 13 + 4

    /** JPEG's start of image marker. */
    private const val SOI = 0xD8

    /** JPEG's APP0 marker, which JFIF uses. */
    private const val APP0 = 0xE0

    /** JPEG's APP1 marker, which EXIF uses. */
    private const val APP1 = 0xE1

    /** The largest a JPEG segment's length field counts. */
    private const val MAX_SEGMENT = 0xFFFF

    /** The TIFF header's size, after which IFD0 starts. */
    private const val HEADER_SIZE = 8

    /** TIFF type 1: an unsigned byte. */
    private const val TYPE_BYTE = 1

    /** TIFF type 2: 7-bit text ending in NUL. */
    private const val TYPE_ASCII = 2

    /** TIFF type 3: an unsigned 16-bit integer. */
    private const val TYPE_SHORT = 3

    /** TIFF type 4: an unsigned 32-bit integer. */
    private const val TYPE_LONG = 4

    /** TIFF type 5: two LONGs, a numerator and a denominator. */
    private const val TYPE_RATIONAL = 5

    /** TIFF type 7: bytes the tag defines. */
    private const val TYPE_UNDEFINED = 7

    /** Make, in IFD0. */
    private const val TAG_MAKE = 0x010F

    /** Model, in IFD0. */
    private const val TAG_MODEL = 0x0110

    /** Orientation, in IFD0. */
    private const val TAG_ORIENTATION = 0x0112

    /** XResolution, in IFD0. */
    private const val TAG_X_RESOLUTION = 0x011A

    /** YResolution, in IFD0. */
    private const val TAG_Y_RESOLUTION = 0x011B

    /** ResolutionUnit, in IFD0. */
    private const val TAG_RESOLUTION_UNIT = 0x0128

    /** DateTime, in IFD0: when the file was last changed, which is when it was taken. */
    private const val TAG_DATE_TIME = 0x0132

    /** YCbCrPositioning, in IFD0. */
    private const val TAG_YCBCR_POSITIONING = 0x0213

    /** The Exif IFD's offset, in IFD0. */
    private const val TAG_EXIF_IFD_POINTER = 0x8769

    /** ExifVersion, in the Exif IFD. */
    private const val TAG_EXIF_VERSION = 0x9000

    /** DateTimeOriginal, in the Exif IFD. */
    private const val TAG_DATE_TIME_ORIGINAL = 0x9003

    /** DateTimeDigitized, in the Exif IFD. */
    private const val TAG_DATE_TIME_DIGITIZED = 0x9004

    /** OffsetTime, in the Exif IFD: DateTime's offset from UTC. */
    private const val TAG_OFFSET_TIME = 0x9010

    /** OffsetTimeOriginal, in the Exif IFD. */
    private const val TAG_OFFSET_TIME_ORIGINAL = 0x9011

    /** OffsetTimeDigitized, in the Exif IFD. */
    private const val TAG_OFFSET_TIME_DIGITIZED = 0x9012

    /** ComponentsConfiguration, in the Exif IFD. */
    private const val TAG_COMPONENTS_CONFIGURATION = 0x9101

    /** Flash, in the Exif IFD. */
    private const val TAG_FLASH = 0x9209

    /** SubSecTime, in the Exif IFD: DateTime's milliseconds. */
    private const val TAG_SUB_SEC_TIME = 0x9290

    /** SubSecTimeOriginal, in the Exif IFD. */
    private const val TAG_SUB_SEC_TIME_ORIGINAL = 0x9291

    /** SubSecTimeDigitized, in the Exif IFD. */
    private const val TAG_SUB_SEC_TIME_DIGITIZED = 0x9292

    /** FlashpixVersion, in the Exif IFD. */
    private const val TAG_FLASHPIX_VERSION = 0xA000

    /** ColorSpace, in the Exif IFD. */
    private const val TAG_COLOR_SPACE = 0xA001

    /** PixelXDimension, in the Exif IFD: the stored width. */
    private const val TAG_PIXEL_X_DIMENSION = 0xA002

    /** PixelYDimension, in the Exif IFD: the stored height. */
    private const val TAG_PIXEL_Y_DIMENSION = 0xA003

    /** GPSInfo, in IFD0: where the GPS IFD starts. */
    private const val TAG_GPS_IFD_POINTER = 0x8825

    /** Whether the picture was processed after it was taken. */
    private const val TAG_CUSTOM_RENDERED = 0xA401

    /** The kind of scene the picture was taken as. */
    private const val TAG_SCENE_CAPTURE_TYPE = 0xA406

    /** [TAG_CUSTOM_RENDERED]'s value for a picture processed after it was taken. */
    private const val CUSTOM_PROCESS = 1

    /** GPSVersionID, in the GPS IFD: 2.3, the version whose fields it holds. */
    private const val TAG_GPS_VERSION_ID = 0x0000

    /** GPSLatitudeRef, in the GPS IFD: N or S. */
    private const val TAG_GPS_LATITUDE_REF = 0x0001

    /** GPSLatitude, in the GPS IFD. */
    private const val TAG_GPS_LATITUDE = 0x0002

    /** GPSLongitudeRef, in the GPS IFD: E or W. */
    private const val TAG_GPS_LONGITUDE_REF = 0x0003

    /** GPSLongitude, in the GPS IFD. */
    private const val TAG_GPS_LONGITUDE = 0x0004

    /** GPSAltitudeRef, in the GPS IFD: 0 above sea level, 1 below. */
    private const val TAG_GPS_ALTITUDE_REF = 0x0005

    /** GPSAltitude, in the GPS IFD: metres from sea level. */
    private const val TAG_GPS_ALTITUDE = 0x0006

    /** GPSTimeStamp, in the GPS IFD: the fix's UTC time of day. */
    private const val TAG_GPS_TIME_STAMP = 0x0007

    /** GPSSpeedRef, in the GPS IFD: K for kilometres an hour. */
    private const val TAG_GPS_SPEED_REF = 0x000C

    /** GPSSpeed, in the GPS IFD. */
    private const val TAG_GPS_SPEED = 0x000D

    /** GPSTrackRef, in the GPS IFD: T for true north. */
    private const val TAG_GPS_TRACK_REF = 0x000E

    /** GPSTrack, in the GPS IFD: which way the device moved. */
    private const val TAG_GPS_TRACK = 0x000F

    /** GPSMapDatum, in the GPS IFD. */
    private const val TAG_GPS_MAP_DATUM = 0x0012

    /** GPSDateStamp, in the GPS IFD: the fix's UTC date. */
    private const val TAG_GPS_DATE_STAMP = 0x001D

    /** GPSHPositioningError, in the GPS IFD: the fix's accuracy in metres. */
    private const val TAG_GPS_H_POSITIONING_ERROR = 0x001F

    /** ResolutionUnit: inches. */
    private const val RESOLUTION_UNIT_INCHES = 2

    /** YCbCrPositioning: chroma sampled at the centre of each block, as JPEG does. */
    private const val YCBCR_CENTERED = 1

    /** Flash: it didn't fire. The camera fires none. */
    private const val FLASH_DID_NOT_FIRE = 0

    /** ColorSpace: sRGB. */
    private const val COLOR_SPACE_SRGB = 1
}
