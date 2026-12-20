package com.xlythe.camera.compose

import okio.Buffer
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * A picture's EXIF, as the TIFF structure JPEG's APP1 segment and PNG's eXIf chunk carry: its
 * main IFD, the Exif, GPS and interoperability IFDs it points to, and the thumbnail's IFD. Read
 * whole and written again with every field kept as it was, in the byte order it was, except those
 * an edit changes: the orientation, the size and the thumbnail.
 */
internal class ExifBlock private constructor(
    /** Whether the values are little-endian, as the block was written. */
    private val littleEndian: Boolean,
    /** The main IFD's fields. */
    val primary: List<ExifField>,
    /** The Exif IFD's fields. */
    val exif: List<ExifField>,
    /** The GPS IFD's fields. */
    val gps: List<ExifField>,
    /** The interoperability IFD's fields. */
    val interop: List<ExifField>,
    /** The thumbnail IFD's fields, without its pointers to the thumbnail. */
    val thumbnailFields: List<ExifField>,
    /** The thumbnail, a JPEG, or null for none. */
    val thumbnail: ByteArray?,
) {
    /** The field [tag] in [fields], or null. */
    fun field(fields: List<ExifField>, tag: Int): ExifField? = fields.firstOrNull { it.tag == tag }

    /** The first number field [tag] holds in [fields], or null. */
    fun number(fields: List<ExifField>, tag: Int): Long? = field(fields, tag)?.let { numberOf(it, 0) }

    /** Field [field]'s [index]th number, as its type stores it, or null for a type that isn't one. */
    fun numberOf(field: ExifField, index: Int): Long? {
        val size = TYPE_SIZES[field.type] ?: return null
        val at = index * size
        if (at + size > field.value.size) return null
        return when (field.type) {
            TYPE_BYTE, TYPE_UNDEFINED -> (field.value[at].toInt() and 0xFF).toLong()
            TYPE_SBYTE -> field.value[at].toLong()
            TYPE_SHORT -> readUnsigned(field.value, at, 2)
            TYPE_SSHORT -> readUnsigned(field.value, at, 2).toShort().toLong()
            TYPE_LONG -> readUnsigned(field.value, at, 4)
            TYPE_SLONG -> readUnsigned(field.value, at, 4).toInt().toLong()
            else -> null
        }
    }

    /** Field [field]'s [index]th rational, as numerator and denominator, or null. */
    fun rationalOf(field: ExifField, index: Int): Pair<Long, Long>? {
        if (field.type != TYPE_RATIONAL && field.type != TYPE_SRATIONAL) return null
        val at = index * 8
        if (at + 8 > field.value.size) return null
        val numerator = readUnsigned(field.value, at, 4)
        val denominator = readUnsigned(field.value, at + 4, 4)
        return if (field.type == TYPE_SRATIONAL) {
            numerator.toInt().toLong() to denominator.toInt().toLong()
        } else {
            numerator to denominator
        }
    }

    /** Field [field]'s text, without its terminating zero, or null for a field that isn't text. */
    fun textOf(field: ExifField): String? =
        if (field.type != TYPE_ASCII) null else field.value.decodeToString().trimEnd('\u0000')

    /**
     * This block written again for an edited picture of [width] by [height] stored upright, with
     * [thumbnail] in place of the old one where there was one.
     */
    fun edited(width: Int, height: Int, thumbnail: ByteArray?): ByteArray {
        val primary = primary.map { field ->
            when (field.tag) {
                TAG_ORIENTATION -> short(TAG_ORIENTATION, 1)
                TAG_IMAGE_WIDTH -> long(TAG_IMAGE_WIDTH, width)
                TAG_IMAGE_LENGTH -> long(TAG_IMAGE_LENGTH, height)
                else -> field
            }
        }.let { if (it.none { field -> field.tag == TAG_ORIENTATION }) it + short(TAG_ORIENTATION, 1) else it }
        val exif = exif.map { field ->
            when (field.tag) {
                TAG_PIXEL_X_DIMENSION -> long(TAG_PIXEL_X_DIMENSION, width)
                TAG_PIXEL_Y_DIMENSION -> long(TAG_PIXEL_Y_DIMENSION, height)
                else -> field
            }
        }
        return write(primary, exif, gps, interop, if (this.thumbnail != null) thumbnail else null)
    }

    /**
     * This block written again for a picture the library processed from the one it came with, of
     * [width] by [height] stored upright: custom rendered, and of [sceneType], EXIF's scene
     * capture type, where that's given. Pictures the session processes for a photo mode say so
     * this way on every platform.
     */
    fun processed(width: Int, height: Int, sceneType: Int?): ByteArray {
        val sized = read(edited(width, height, null)) ?: this
        val exif = sized.exif.filter { it.tag != TAG_CUSTOM_RENDERED && it.tag != TAG_SCENE_CAPTURE_TYPE } +
            short(TAG_CUSTOM_RENDERED, CUSTOM_PROCESS) +
            listOfNotNull(sceneType?.let { short(TAG_SCENE_CAPTURE_TYPE, it) })
        return write(sized.primary, exif, sized.gps, sized.interop, null)
    }

    /**
     * This block written again for the same pixels stored as [orientation] says, which turns and
     * flips alone change without touching the pixels. The thumbnail stays, as stored.
     */
    fun reoriented(orientation: MediaOrientation): ByteArray {
        val primary = primary.filter { it.tag != TAG_ORIENTATION } + short(TAG_ORIENTATION, orientation.exifValue)
        return write(primary, exif, gps, interop, thumbnail)
    }

    /**
     * This block with [location] in place of its GPS IFD: where, how high, when, how fast,
     * which way and how surely, as many of them as [location] knows.
     */
    fun located(location: GeoLocation): ByteArray {
        val gps = mutableListOf(
            ExifField(TAG_GPS_VERSION_ID, TYPE_BYTE, 4, byteArrayOf(2, 3, 0, 0)),
            ascii(TAG_GPS_LATITUDE_REF, if (location.latitude < 0) "S" else "N"),
            degrees(TAG_GPS_LATITUDE, location.latitude),
            ascii(TAG_GPS_LONGITUDE_REF, if (location.longitude < 0) "W" else "E"),
            degrees(TAG_GPS_LONGITUDE, location.longitude),
            ascii(TAG_GPS_MAP_DATUM, "WGS-84"),
        )
        location.altitude?.let {
            gps += ExifField(TAG_GPS_ALTITUDE_REF, TYPE_BYTE, 1, byteArrayOf(if (it < 0) 1 else 0))
            gps += thousandths(TAG_GPS_ALTITUDE, abs(it))
        }
        location.time?.let { millis ->
            val days = millis.floorDiv(DAY_MILLIS)
            val ofDay = millis.mod(DAY_MILLIS)
            gps += rationals(
                TAG_GPS_TIME_STAMP,
                ofDay / 3_600_000 to 1L,
                ofDay / 60_000 % 60 to 1L,
                ofDay % 60_000 to 1000L,
            )
            gps += ascii(TAG_GPS_DATE_STAMP, gpsDate(days))
        }
        location.speed?.let {
            gps += ascii(TAG_GPS_SPEED_REF, "K")
            gps += thousandths(TAG_GPS_SPEED, abs(it) * 3.6)
        }
        location.bearing?.let {
            gps += ascii(TAG_GPS_TRACK_REF, "T")
            gps += thousandths(TAG_GPS_TRACK, it.toDouble().mod(360.0))
        }
        location.accuracy?.let { gps += thousandths(TAG_GPS_H_POSITIONING_ERROR, abs(it).toDouble()) }
        return write(primary, exif, gps, interop, thumbnail)
    }

    /** An ASCII field holding [value] and its terminating zero. */
    private fun ascii(tag: Int, value: String): ExifField {
        val bytes = value.encodeToByteArray() + 0
        return ExifField(tag, TYPE_ASCII, bytes.size.toLong(), bytes)
    }

    /** A RATIONAL field of [values], each a numerator and a denominator. */
    private fun rationals(tag: Int, vararg values: Pair<Long, Long>) = ExifField(
        tag, TYPE_RATIONAL, values.size.toLong(),
        values.fold(ByteArray(0)) { bytes, (numerator, denominator) ->
            bytes + encode(numerator, 4) + encode(denominator, 4)
        },
    )

    /** [value]'s magnitude in degrees, minutes and seconds to a ten-thousandth, as GPS keeps it. */
    private fun degrees(tag: Int, value: Double): ExifField {
        val tenThousandths = (abs(value) * 3600 * 10_000).roundToLong()
        return rationals(
            tag,
            tenThousandths / (3600 * 10_000) to 1L,
            tenThousandths / (60 * 10_000) % 60 to 1L,
            tenThousandths % (60 * 10_000) to 10_000L,
        )
    }

    /** [value], which isn't negative, to a thousandth. */
    private fun thousandths(tag: Int, value: Double) = rationals(tag, (value * 1000).roundToLong() to 1000L)

    /** The UTC date [days] after 1970's first, as GPS writes it: YYYY:MM:DD. */
    private fun gpsDate(days: Long): String {
        // Howard Hinnant's days-to-civil: the proleptic Gregorian calendar in 400-year eras.
        val shifted = days + 719_468
        val era = shifted.floorDiv(146_097)
        val dayOfEra = shifted - era * 146_097
        val yearOfEra = (dayOfEra - dayOfEra / 1_460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
        val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
        val shiftedMonth = (5 * dayOfYear + 2) / 153
        val day = dayOfYear - (153 * shiftedMonth + 2) / 5 + 1
        val month = if (shiftedMonth < 10) shiftedMonth + 3 else shiftedMonth - 9
        val year = yearOfEra + era * 400 + if (month <= 2) 1 else 0
        return "${year.toString().padStart(4, '0')}:${month.toString().padStart(2, '0')}:" +
            day.toString().padStart(2, '0')
    }

    /** The TIFF structure for these IFDs, laid out afresh, in this block's byte order. */
    private fun write(
        primary: List<ExifField>,
        exif: List<ExifField>,
        gps: List<ExifField>,
        interop: List<ExifField>,
        thumbnail: ByteArray?,
    ): ByteArray {
        // Pointers are placeholders until the IFDs are placed; each IFD's fields go in tag order.
        val interopIfd = interop.sortedBy { it.tag }
        val exifIfd = (exif.filter { it.tag != TAG_INTEROP_IFD } +
            if (interop.isNotEmpty()) listOf(long(TAG_INTEROP_IFD, 0)) else emptyList()).sortedBy { it.tag }
        val gpsIfd = gps.sortedBy { it.tag }
        val primaryIfd = (primary.filter { it.tag != TAG_EXIF_IFD && it.tag != TAG_GPS_IFD } +
            (if (exifIfd.isNotEmpty()) listOf(long(TAG_EXIF_IFD, 0)) else emptyList()) +
            (if (gpsIfd.isNotEmpty()) listOf(long(TAG_GPS_IFD, 0)) else emptyList())).sortedBy { it.tag }
        val thumbnailIfd = if (thumbnail == null) emptyList() else (thumbnailFields.filter {
            it.tag != TAG_THUMBNAIL_OFFSET && it.tag != TAG_THUMBNAIL_LENGTH
        } + long(TAG_THUMBNAIL_OFFSET, 0) + long(TAG_THUMBNAIL_LENGTH, thumbnail.size)).sortedBy { it.tag }

        val primaryAt = HEADER_SIZE
        val exifAt = primaryAt + ifdSize(primaryIfd)
        val gpsAt = exifAt + ifdSize(exifIfd)
        val interopAt = gpsAt + ifdSize(gpsIfd)
        val thumbnailIfdAt = interopAt + ifdSize(interopIfd)
        val thumbnailAt = thumbnailIfdAt + ifdSize(thumbnailIfd)

        fun pointing(fields: List<ExifField>): List<ExifField> = fields.map { field ->
            when (field.tag) {
                TAG_EXIF_IFD -> long(TAG_EXIF_IFD, exifAt)
                TAG_GPS_IFD -> long(TAG_GPS_IFD, gpsAt)
                TAG_INTEROP_IFD -> long(TAG_INTEROP_IFD, interopAt)
                TAG_THUMBNAIL_OFFSET -> long(TAG_THUMBNAIL_OFFSET, thumbnailAt)
                else -> field
            }
        }

        val out = Output(littleEndian)
        out.bytes(if (littleEndian) byteArrayOf(0x49, 0x49) else byteArrayOf(0x4D, 0x4D))
        out.unsigned(42, 2)
        out.unsigned(primaryAt.toLong(), 4)
        out.ifd(pointing(primaryIfd), primaryAt, if (thumbnailIfd.isEmpty()) 0 else thumbnailIfdAt)
        if (exifIfd.isNotEmpty()) out.ifd(pointing(exifIfd), exifAt, 0)
        if (gpsIfd.isNotEmpty()) out.ifd(gpsIfd, gpsAt, 0)
        if (interopIfd.isNotEmpty()) out.ifd(interopIfd, interopAt, 0)
        if (thumbnail != null) {
            out.ifd(pointing(thumbnailIfd), thumbnailIfdAt, 0)
            out.bytes(thumbnail)
        }
        return out.toByteArray()
    }

    /** A SHORT field. */
    private fun short(tag: Int, value: Int) = ExifField(tag, TYPE_SHORT, 1, encode(value.toLong(), 2))

    /** A LONG field. */
    private fun long(tag: Int, value: Int) = ExifField(tag, TYPE_LONG, 1, encode(value.toLong(), 4))

    /** [value] in this block's byte order. */
    private fun encode(value: Long, size: Int): ByteArray = ByteArray(size) { i ->
        val shift = 8 * if (littleEndian) i else size - 1 - i
        (value shr shift).toByte()
    }

    /** An unsigned number of [size] bytes at [at], in this block's byte order. */
    private fun readUnsigned(bytes: ByteArray, at: Int, size: Int): Long = readNumber(bytes, at, size, littleEndian)

    /** The bytes an IFD of [fields] and the values too large for its entries take. */
    private fun ifdSize(fields: List<ExifField>): Int =
        if (fields.isEmpty()) 0 else 2 + 12 * fields.size + 4 + fields.sumOf { it.value.size.let { n -> if (n > 4) n + (n and 1) else 0 } }

    /** Writes TIFF in a byte order. */
    private class Output(
        /** Whether numbers are little-endian. */
        private val littleEndian: Boolean,
    ) {
        /** What's been written. */
        private val buffer = Buffer()

        /** The offset of the next byte. */
        val size: Int get() = buffer.size.toInt()

        /** Appends [bytes]. */
        fun bytes(bytes: ByteArray) {
            buffer.write(bytes)
        }

        /** Appends [value] as [size] bytes. */
        fun unsigned(value: Long, size: Int) {
            for (i in 0 until size) {
                val shift = 8 * if (littleEndian) i else size - 1 - i
                buffer.writeByte((value shr shift).toInt())
            }
        }

        /** An IFD at [at], its large values just after it. */
        fun ifd(fields: List<ExifField>, at: Int, next: Int) {
            check(size == at) { "The IFD belongs at $at, not $size" }
            var valuesAt = at + 2 + 12 * fields.size + 4
            val values = ArrayList<ByteArray>()
            unsigned(fields.size.toLong(), 2)
            for (field in fields) {
                unsigned(field.tag.toLong(), 2)
                unsigned(field.type.toLong(), 2)
                unsigned(field.count, 4)
                if (field.value.size <= 4) {
                    bytes(field.value)
                    repeat(4 - field.value.size) { buffer.writeByte(0) }
                } else {
                    unsigned(valuesAt.toLong(), 4)
                    val padded = if (field.value.size and 1 == 1) field.value + 0 else field.value
                    values += padded
                    valuesAt += padded.size
                }
            }
            unsigned(next.toLong(), 4)
            values.forEach(::bytes)
        }

        /** What's been written. */
        fun toByteArray(): ByteArray = buffer.readByteArray()
    }

    companion object {
        /** TIFF's unsigned byte. */
        const val TYPE_BYTE = 1

        /** TIFF's zero-terminated text. */
        const val TYPE_ASCII = 2

        /** TIFF's unsigned 16-bit number. */
        const val TYPE_SHORT = 3

        /** TIFF's unsigned 32-bit number. */
        const val TYPE_LONG = 4

        /** TIFF's fraction of two unsigned 32-bit numbers. */
        const val TYPE_RATIONAL = 5

        /** TIFF's signed byte. */
        const val TYPE_SBYTE = 6

        /** TIFF's bytes of no set type. */
        const val TYPE_UNDEFINED = 7

        /** TIFF's signed 16-bit number. */
        const val TYPE_SSHORT = 8

        /** TIFF's signed 32-bit number. */
        const val TYPE_SLONG = 9

        /** TIFF's fraction of two signed 32-bit numbers. */
        const val TYPE_SRATIONAL = 10

        /** TIFF's 32-bit floating point number. */
        const val TYPE_FLOAT = 11

        /** TIFF's 64-bit floating point number. */
        const val TYPE_DOUBLE = 12

        /** Each type's size in bytes. */
        private val TYPE_SIZES = mapOf(
            TYPE_BYTE to 1, TYPE_ASCII to 1, TYPE_SHORT to 2, TYPE_LONG to 4, TYPE_RATIONAL to 8,
            TYPE_SBYTE to 1, TYPE_UNDEFINED to 1, TYPE_SSHORT to 2, TYPE_SLONG to 4,
            TYPE_SRATIONAL to 8, TYPE_FLOAT to 4, TYPE_DOUBLE to 8,
        )

        /** ImageWidth, in the main IFD. */
        const val TAG_IMAGE_WIDTH = 0x0100

        /** ImageLength, the height, in the main IFD. */
        const val TAG_IMAGE_LENGTH = 0x0101

        /** Orientation, in the main IFD. */
        const val TAG_ORIENTATION = 0x0112

        /** Where the Exif IFD is. */
        const val TAG_EXIF_IFD = 0x8769

        /** Where the GPS IFD is. */
        const val TAG_GPS_IFD = 0x8825

        /** GPSVersionID, in the GPS IFD. */
        const val TAG_GPS_VERSION_ID = 0x0000

        /** GPSLatitudeRef, N or S, in the GPS IFD. */
        const val TAG_GPS_LATITUDE_REF = 0x0001

        /** GPSLatitude, in the GPS IFD. */
        const val TAG_GPS_LATITUDE = 0x0002

        /** GPSLongitudeRef, E or W, in the GPS IFD. */
        const val TAG_GPS_LONGITUDE_REF = 0x0003

        /** GPSLongitude, in the GPS IFD. */
        const val TAG_GPS_LONGITUDE = 0x0004

        /** GPSAltitudeRef, above or below sea level, in the GPS IFD. */
        const val TAG_GPS_ALTITUDE_REF = 0x0005

        /** GPSAltitude, in the GPS IFD. */
        const val TAG_GPS_ALTITUDE = 0x0006

        /** GPSTimeStamp, the UTC time of day, in the GPS IFD. */
        const val TAG_GPS_TIME_STAMP = 0x0007

        /** GPSSpeedRef, the speed's unit, in the GPS IFD. */
        const val TAG_GPS_SPEED_REF = 0x000C

        /** GPSSpeed, in the GPS IFD. */
        const val TAG_GPS_SPEED = 0x000D

        /** GPSTrackRef, true or magnetic north, in the GPS IFD. */
        const val TAG_GPS_TRACK_REF = 0x000E

        /** GPSTrack, the direction of travel, in the GPS IFD. */
        const val TAG_GPS_TRACK = 0x000F

        /** GPSMapDatum, in the GPS IFD. */
        const val TAG_GPS_MAP_DATUM = 0x0012

        /** GPSDateStamp, the UTC date, in the GPS IFD. */
        const val TAG_GPS_DATE_STAMP = 0x001D

        /** GPSHPositioningError, in metres, in the GPS IFD. */
        const val TAG_GPS_H_POSITIONING_ERROR = 0x001F

        /** A day, in milliseconds. */
        private const val DAY_MILLIS = 86_400_000L

        /** Where the interoperability IFD is, in the Exif IFD. */
        const val TAG_INTEROP_IFD = 0xA005

        /** PixelXDimension, the width, in the Exif IFD. */
        const val TAG_PIXEL_X_DIMENSION = 0xA002

        /** PixelYDimension, the height, in the Exif IFD. */
        const val TAG_PIXEL_Y_DIMENSION = 0xA003

        /** CustomRendered, whether the picture was processed, in the Exif IFD. */
        const val TAG_CUSTOM_RENDERED = 0xA401

        /** SceneCaptureType, the kind of scene it was taken for, in the Exif IFD. */
        const val TAG_SCENE_CAPTURE_TYPE = 0xA406

        /** CustomRendered's value for a picture processed after it was taken. */
        const val CUSTOM_PROCESS = 1

        /** SceneCaptureType's value for a portrait. */
        const val SCENE_PORTRAIT = 2

        /** SceneCaptureType's value for a night scene. */
        const val SCENE_NIGHT = 3

        /** Where the thumbnail's JPEG is, in the thumbnail IFD. */
        const val TAG_THUMBNAIL_OFFSET = 0x0201

        /** How long the thumbnail's JPEG is, in the thumbnail IFD. */
        const val TAG_THUMBNAIL_LENGTH = 0x0202

        /** The TIFF header: byte order, 42, and where the first IFD is. */
        private const val HEADER_SIZE = 8

        /** The most fields an IFD is read with, past which it's taken to be damaged. */
        private const val MAX_FIELDS = 1000

        /** The marker JPEG's APP1 and HEIF's Exif item put before EXIF's TIFF structure. */
        val EXIF_PREFIX = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0, 0)

        /** PNG's signature. */
        private val PNG_SIGNATURE = byteArrayOf(-119, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

        /** A block with no fields, for a picture that had no EXIF, in big-endian order. */
        fun empty(): ExifBlock = ExifBlock(false, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), null)

        /** A JPEG's width and height, from its frame header, or null where it has none. */
        fun jpegSize(jpeg: ByteArray): Pair<Int, Int>? {
            if (!isJpeg(jpeg)) return null
            val frame = jpegSegments(jpeg).firstOrNull { (marker, start, end) ->
                marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC && end - start >= 5
            } ?: return null
            val at = frame.second
            val height = readNumber(jpeg, at + 1, 2, littleEndian = false).toInt()
            val width = readNumber(jpeg, at + 3, 2, littleEndian = false).toInt()
            return if (width > 0 && height > 0) width to height else null
        }

        /** Reads EXIF's TIFF structure, or returns null where it isn't one. */
        fun read(tiff: ByteArray): ExifBlock? = runCatching { parse(tiff) }.getOrNull()

        /** The EXIF in a JPEG or a PNG, or null where it has none. */
        fun fromPicture(picture: ByteArray): ExifBlock? = tiffIn(picture)?.let(::read)

        /** The TIFF structure of the EXIF in a JPEG or a PNG, or null where it has none. */
        fun tiffIn(picture: ByteArray): ByteArray? = when {
            isJpeg(picture) -> jpegSegments(picture).firstOrNull { (marker, start, end) ->
                marker == 0xE1 && end - start >= EXIF_PREFIX.size &&
                    picture.copyOfRange(start, start + EXIF_PREFIX.size).contentEquals(EXIF_PREFIX)
            }?.let { (_, start, end) -> picture.copyOfRange(start + EXIF_PREFIX.size, end) }
            isPng(picture) -> pngChunks(picture).firstOrNull { it.first == "eXIf" }
                ?.let { (_, start, end) -> picture.copyOfRange(start, end) }
            else -> null
        }

        /** [picture], a JPEG or a PNG, with [tiff] as its EXIF in place of any it had. */
        fun withExif(picture: ByteArray, tiff: ByteArray): ByteArray = when {
            isJpeg(picture) -> {
                require(EXIF_PREFIX.size + tiff.size + 2 <= 0xFFFF) { "EXIF too large for a JPEG segment" }
                val segments = jpegSegments(picture)
                // After SOI and a JFIF APP0, before everything else; any old EXIF goes.
                val app0 = segments.firstOrNull()?.takeIf { it.first == 0xE0 }
                val insertAt = app0?.third ?: 2
                val out = Buffer()
                fun add(bytes: ByteArray, from: Int = 0, to: Int = bytes.size) {
                    out.write(bytes, from, to - from)
                }
                add(picture, 0, insertAt)
                val length = EXIF_PREFIX.size + tiff.size + 2
                add(byteArrayOf(-1, 0xE1.toByte(), (length shr 8).toByte(), length.toByte()))
                add(EXIF_PREFIX)
                add(tiff)
                var at = insertAt
                for ((marker, start, end) in segments) {
                    if (start - 4 < insertAt) continue
                    val isExif = marker == 0xE1 && end - start >= EXIF_PREFIX.size &&
                        picture.copyOfRange(start, start + EXIF_PREFIX.size).contentEquals(EXIF_PREFIX)
                    add(picture, at, start - 4)
                    if (!isExif) add(picture, start - 4, end)
                    at = end
                }
                add(picture, at, picture.size)
                out.readByteArray()
            }
            isPng(picture) -> {
                val chunks = pngChunks(picture)
                val out = Buffer()
                fun add(bytes: ByteArray, from: Int = 0, to: Int = bytes.size) {
                    out.write(bytes, from, to - from)
                }
                add(picture, 0, PNG_SIGNATURE.size)
                var written = false
                for ((type, start, end) in chunks) {
                    if (type == "eXIf") continue
                    // Before the first IDAT, as the PNG specification asks.
                    if (type == "IDAT" && !written) {
                        addPngChunk(out, "eXIf", tiff)
                        written = true
                    }
                    add(picture, start - 8, end + 4)
                }
                out.readByteArray()
            }
            else -> throw IllegalArgumentException("Not a JPEG or a PNG")
        }

        /** Appends a PNG chunk of [type] holding [data], with its CRC. */
        private fun addPngChunk(out: Buffer, type: String, data: ByteArray) {
            val typeBytes = type.encodeToByteArray()
            out.writeInt(data.size)
            out.write(typeBytes)
            out.write(data)
            out.writeInt(crc32(typeBytes + data).toInt())
        }

        /** CRC-32, as PNG checks each chunk with. */
        fun crc32(bytes: ByteArray): Long {
            var crc = 0xFFFFFFFFL
            for (b in bytes) {
                crc = crc xor (b.toLong() and 0xFF)
                repeat(8) { crc = if (crc and 1L != 0L) (crc ushr 1) xor 0xEDB88320L else crc ushr 1 }
            }
            return crc xor 0xFFFFFFFFL
        }

        /** Whether [bytes] start as a JPEG does. */
        fun isJpeg(bytes: ByteArray) = bytes.size > 3 && bytes[0] == (-1).toByte() && bytes[1] == 0xD8.toByte()

        /** Whether [bytes] start as a PNG does. */
        fun isPng(bytes: ByteArray) = bytes.size > 8 && bytes.copyOf(8).contentEquals(PNG_SIGNATURE)

        /**
         * A JPEG's segments before its image data: each marker, and where its payload starts and
         * ends, after its length.
         */
        private fun jpegSegments(jpeg: ByteArray): List<Triple<Int, Int, Int>> {
            val segments = ArrayList<Triple<Int, Int, Int>>()
            var at = 2
            while (at + 4 <= jpeg.size) {
                if (jpeg[at] != (-1).toByte()) break
                val marker = jpeg[at + 1].toInt() and 0xFF
                if (marker == 0xD8 || marker in 0xD0..0xD7 || marker == 0x01) {
                    at += 2
                    continue
                }
                if (marker == 0xDA || marker == 0xD9) break
                val length = ((jpeg[at + 2].toInt() and 0xFF) shl 8) or (jpeg[at + 3].toInt() and 0xFF)
                if (length < 2 || at + 2 + length > jpeg.size) break
                segments += Triple(marker, at + 4, at + 2 + length)
                at += 2 + length
            }
            return segments
        }

        /** A PNG's chunks: each type, and where its data starts and ends, before its CRC. */
        private fun pngChunks(png: ByteArray): List<Triple<String, Int, Int>> {
            val chunks = ArrayList<Triple<String, Int, Int>>()
            var at = PNG_SIGNATURE.size
            while (at + 12 <= png.size) {
                val length = readNumber(png, at, 4, littleEndian = false).toInt()
                if (length < 0 || at + 12 + length > png.size) break
                val type = png.copyOfRange(at + 4, at + 8).decodeToString()
                chunks += Triple(type, at + 8, at + 8 + length)
                at += 12 + length
                if (type == "IEND") break
            }
            return chunks
        }

        /** An unsigned number of [size] bytes at [at]. */
        private fun readNumber(bytes: ByteArray, at: Int, size: Int, littleEndian: Boolean): Long {
            var value = 0L
            for (i in 0 until size) {
                val b = bytes[at + if (littleEndian) size - 1 - i else i].toLong() and 0xFF
                value = (value shl 8) or b
            }
            return value
        }

        private fun parse(tiff: ByteArray): ExifBlock {
            val littleEndian = when {
                tiff[0] == 0x49.toByte() && tiff[1] == 0x49.toByte() -> true
                tiff[0] == 0x4D.toByte() && tiff[1] == 0x4D.toByte() -> false
                else -> throw IllegalArgumentException("Not TIFF")
            }
            fun number(at: Int, size: Int) = readNumber(tiff, at, size, littleEndian)
            require(number(2, 2) == 42L) { "Not TIFF" }

            /** An IFD's fields and where the next IFD is. */
            fun ifd(at: Int): Pair<List<ExifField>, Int> {
                require(at in HEADER_SIZE until tiff.size - 2) { "An IFD outside the block" }
                val count = number(at, 2).toInt()
                require(count in 0..MAX_FIELDS && at + 2 + 12 * count + 4 <= tiff.size) { "A damaged IFD" }
                val fields = ArrayList<ExifField>(count)
                for (i in 0 until count) {
                    val entry = at + 2 + 12 * i
                    val tag = number(entry, 2).toInt()
                    val type = number(entry + 2, 2).toInt()
                    val itemCount = number(entry + 4, 4)
                    val size = TYPE_SIZES[type] ?: continue
                    val length = size * itemCount
                    if (length < 0 || length > tiff.size) continue
                    val valueAt = if (length <= 4) entry + 8 else number(entry + 8, 4).toInt()
                    if (valueAt < 0 || valueAt + length > tiff.size) continue
                    fields += ExifField(tag, type, itemCount, tiff.copyOfRange(valueAt, valueAt + length.toInt()))
                }
                return fields to number(at + 2 + 12 * count, 4).toInt()
            }

            fun pointer(fields: List<ExifField>, tag: Int): Int? =
                fields.firstOrNull { it.tag == tag }?.let { readNumber(it.value, 0, minOf(4, it.value.size), littleEndian).toInt() }

            val (primary, next) = ifd(number(4, 4).toInt())
            val exif = pointer(primary, TAG_EXIF_IFD)?.let { runCatching { ifd(it).first }.getOrNull() }.orEmpty()
            val gps = pointer(primary, TAG_GPS_IFD)?.let { runCatching { ifd(it).first }.getOrNull() }.orEmpty()
            val interop = pointer(exif, TAG_INTEROP_IFD)?.let { runCatching { ifd(it).first }.getOrNull() }.orEmpty()
            val thumbnailFields = if (next != 0) runCatching { ifd(next).first }.getOrNull().orEmpty() else emptyList()
            val thumbnailAt = pointer(thumbnailFields, TAG_THUMBNAIL_OFFSET)
            val thumbnailLength = pointer(thumbnailFields, TAG_THUMBNAIL_LENGTH)
            val thumbnail = if (thumbnailAt != null && thumbnailLength != null && thumbnailLength > 0 &&
                thumbnailAt + thumbnailLength <= tiff.size
            ) {
                tiff.copyOfRange(thumbnailAt, thumbnailAt + thumbnailLength)
            } else {
                null
            }
            // Pointers the block lays out afresh, and sub-IFDs it doesn't follow, which it drops.
            val dropped = setOf(TAG_EXIF_IFD, TAG_GPS_IFD, TAG_INTEROP_IFD, TAG_SUB_IFDS)
            return ExifBlock(
                littleEndian,
                primary.filter { it.tag !in dropped },
                exif.filter { it.tag !in dropped },
                gps,
                interop,
                thumbnailFields,
                thumbnail,
            )
        }

        /** TIFF's sub-IFDs, which hold no EXIF a JPEG keeps. */
        private const val TAG_SUB_IFDS = 0x014A
    }
}

/** One EXIF field: its tag, its type and how many of that type, and its value's raw bytes. */
internal class ExifField(
    /** The tag. */
    val tag: Int,
    /** The TIFF type. */
    val type: Int,
    /** How many values of the type it holds. */
    val count: Long,
    /** The values, as stored, in the block's byte order. */
    val value: ByteArray,
)
