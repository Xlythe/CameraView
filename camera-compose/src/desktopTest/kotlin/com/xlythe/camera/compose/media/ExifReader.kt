package com.xlythe.camera.compose.media

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Reads EXIF's TIFF structure by the spec, written apart from [ExifWriter] so that the tests
 * check what's written against the format rather than against the writer's own idea of it. Reads
 * IFD0 and the Exif IFD, or the GPS IFD, in either byte order, and returns each tag's value as
 * text: numbers as decimals, rationals as `n/d` separated by spaces, ASCII without its NUL and
 * bytes as hex.
 */
internal object ExifReader {
    /** Every tag in IFD0 and the Exif IFD, by number. */
    fun read(tiff: ByteArray): Map<Int, String> {
        val buffer = buffer(tiff)
        val tags = mutableMapOf<Int, String>()
        readIfd(buffer, buffer.getInt(4), tags)
        tags[EXIF_POINTER]?.let { readIfd(buffer, it.toInt(), tags) }
        return tags
    }

    /** Every tag in the GPS IFD, by number, or null where IFD0 points to none. */
    fun gps(tiff: ByteArray): Map<Int, String>? {
        val buffer = buffer(tiff)
        val primary = mutableMapOf<Int, String>()
        readIfd(buffer, buffer.getInt(4), primary)
        val pointer = primary[GPS_POINTER] ?: return null
        return mutableMapOf<Int, String>().also { readIfd(buffer, pointer.toInt(), it) }
    }

    /** [tiff], read in the byte order its header says. */
    private fun buffer(tiff: ByteArray): ByteBuffer {
        val buffer = ByteBuffer.wrap(tiff)
        buffer.order(
            when (String(tiff, 0, 2, Charsets.US_ASCII)) {
                "MM" -> ByteOrder.BIG_ENDIAN
                "II" -> ByteOrder.LITTLE_ENDIAN
                else -> throw IllegalArgumentException("Not TIFF")
            },
        )
        require(buffer.getShort(2).toInt() == 42) { "Not TIFF: no 42" }
        return buffer
    }

    /** The TIFF in [jpeg]'s APP1 segment, and the markers in front of it. */
    fun fromJpeg(jpeg: ByteArray): Pair<ByteArray, List<Int>> {
        val markers = mutableListOf<Int>()
        var at = 2
        while (at + 4 <= jpeg.size) {
            check(jpeg[at].toInt() and 0xFF == 0xFF) { "Lost the markers at $at" }
            val marker = jpeg[at + 1].toInt() and 0xFF
            markers += marker
            val length = ((jpeg[at + 2].toInt() and 0xFF) shl 8) or (jpeg[at + 3].toInt() and 0xFF)
            if (marker == 0xE1 && String(jpeg, at + 4, 4, Charsets.US_ASCII) == "Exif") {
                return jpeg.copyOfRange(at + 10, at + 2 + length) to markers
            }
            at += 2 + length
        }
        throw IllegalStateException("No EXIF APP1 segment")
    }

    /** The chunk types of [png], in order, and the eXIf chunk's data, checking each CRC. */
    fun fromPng(png: ByteArray): Pair<ByteArray, List<String>> {
        val types = mutableListOf<String>()
        var exif: ByteArray? = null
        var at = 8
        val buffer = ByteBuffer.wrap(png)
        while (at + 12 <= png.size) {
            val length = buffer.getInt(at)
            val type = String(png, at + 4, 4, Charsets.US_ASCII)
            val crc = java.util.zip.CRC32().apply { update(png, at + 4, 4 + length) }.value
            check(crc == (buffer.getInt(at + 8 + length).toLong() and 0xFFFFFFFFL)) { "Bad CRC on $type" }
            types += type
            if (type == "eXIf") exif = png.copyOfRange(at + 8, at + 8 + length)
            at += 12 + length
        }
        return (exif ?: throw IllegalStateException("No eXIf chunk")) to types
    }

    private fun readIfd(buffer: ByteBuffer, offset: Int, tags: MutableMap<Int, String>) {
        val count = buffer.getShort(offset).toInt() and 0xFFFF
        var previous = -1
        for (i in 0 until count) {
            val entry = offset + 2 + i * 12
            val tag = buffer.getShort(entry).toInt() and 0xFFFF
            check(tag > previous) { "Tags out of order: $tag after $previous" }
            previous = tag
            val type = buffer.getShort(entry + 2).toInt()
            val n = buffer.getInt(entry + 4)
            val size = n * (TYPE_SIZES[type] ?: throw IllegalStateException("Type $type"))
            val at = if (size <= 4) entry + 8 else buffer.getInt(entry + 8)
            tags[tag] = when (type) {
                1, 7 -> (0 until n).joinToString("") { "%02x".format(buffer.get(at + it)) }
                2 -> String(ByteArray(n) { buffer.get(at + it) }, Charsets.US_ASCII).trimEnd('\u0000')
                3 -> (buffer.getShort(at).toInt() and 0xFFFF).toString()
                4 -> (buffer.getInt(at).toLong() and 0xFFFFFFFFL).toString()
                5 -> (0 until n).joinToString(" ") {
                    "${buffer.getInt(at + it * 8)}/${buffer.getInt(at + it * 8 + 4)}"
                }
                else -> throw IllegalStateException("Type $type")
            }
        }
    }

    /** The Exif IFD's pointer, in IFD0. */
    private const val EXIF_POINTER = 0x8769

    /** The GPS IFD's pointer, in IFD0. */
    private const val GPS_POINTER = 0x8825

    /** Bytes per value of each TIFF type read here. */
    private val TYPE_SIZES = mapOf(1 to 1, 2 to 1, 3 to 2, 4 to 4, 5 to 8, 7 to 1)
}
