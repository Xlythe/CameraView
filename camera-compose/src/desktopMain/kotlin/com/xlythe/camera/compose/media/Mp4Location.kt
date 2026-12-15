package com.xlythe.camera.compose.media

import com.xlythe.camera.compose.GeoLocation
import com.xlythe.camera.compose.iso6709
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Writes where a finished MP4 was recorded as the movie's `©xyz` user data, an ISO 6709 string,
 * as Android's recorder writes it and players, galleries and ffprobe read it. The muxer has no
 * field for it, so it goes in once the file is finished.
 *
 * The movie's index grows by the box. Where the index ends the file, it grows in place; anywhere
 * else, the old index becomes free space and the new one ends the file, so no sample moves and
 * no chunk offset changes.
 */
internal object Mp4Location {
    /**
     * How many bytes [tag] adds for [location], at most, to a file whose index ends it, as the
     * muxer writes it.
     */
    fun bytesFor(location: GeoLocation): Int = udta(location).size

    /**
     * Writes [location] into the movie at [file].
     *
     * @throws IOException where it can't be read or written, or isn't an MP4 with an index
     */
    fun tag(file: File, location: GeoLocation) {
        RandomAccessFile(file, "rw").use { movie ->
            val length = movie.length()
            var offset = 0L
            var moov: LongRange? = null
            while (offset + HEADER <= length) {
                movie.seek(offset)
                var size = movie.readInt().toLong() and 0xFFFFFFFFL
                val type = movie.readInt()
                when (size) {
                    0L -> size = length - offset
                    1L -> size = movie.readLong()
                }
                if (size < HEADER || offset + size > length) throw IOException("A broken box at $offset")
                if (type == MOOV) moov = offset until offset + size
                offset += size
            }
            val index = moov ?: throw IOException("No movie index")
            if (index.last + 1 - index.first > Int.MAX_VALUE) throw IOException("An index too large")
            val old = ByteArray((index.last + 1 - index.first).toInt())
            movie.seek(index.first)
            movie.readFully(old)
            val tagged = withLocation(old, location)
            if (index.last + 1 == length) {
                movie.seek(index.first)
                movie.write(tagged)
                // Shorter where it replaced a longer location.
                movie.setLength(index.first + tagged.size)
            } else {
                // The old index's box becomes free space, of the same size.
                movie.seek(index.first + 4)
                movie.writeInt(FREE)
                movie.seek(length)
                movie.write(tagged)
            }
        }
    }

    /** [moov], a whole `moov` box, with [location] added to its user data, replacing any. */
    internal fun withLocation(moov: ByteArray, location: GeoLocation): ByteArray {
        val children = mutableListOf<ByteArray>()
        var userData: ByteArray? = null
        var offset = HEADER
        while (offset + HEADER <= moov.size) {
            val size = int32(moov, offset)
            if (size < HEADER || offset + size > moov.size) throw IOException("A broken box in the index")
            val box = moov.copyOfRange(offset, offset + size)
            if (int32(box, 4) == UDTA) userData = box else children += box
            offset += size
        }
        val keep = userData?.let { udta ->
            // Every user data box but a location already there.
            val kept = mutableListOf<ByteArray>()
            var at = HEADER
            while (at + HEADER <= udta.size) {
                val size = int32(udta, at)
                if (size < HEADER || at + size > udta.size) break
                if (int32(udta, at + 4) != XYZ) kept += udta.copyOfRange(at, at + size)
                at += size
            }
            kept
        } ?: emptyList()
        children += box(UDTA, keep + listOf(xyz(location)))
        return box(MOOV, children)
    }

    /** A `udta` box holding only [location]'s `©xyz`. */
    private fun udta(location: GeoLocation): ByteArray = box(UDTA, listOf(xyz(location)))

    /**
     * The `©xyz` box: QuickTime's user data text, its length and language before it, with the
     * language Android's recorder writes.
     */
    private fun xyz(location: GeoLocation): ByteArray {
        val text = iso6709(location).toByteArray(Charsets.US_ASCII)
        val body = ByteArray(4 + text.size)
        body[0] = (text.size shr 8).toByte()
        body[1] = text.size.toByte()
        body[2] = (LANGUAGE shr 8).toByte()
        body[3] = LANGUAGE.toByte()
        text.copyInto(body, 4)
        return box(XYZ, listOf(body))
    }

    /** A box of [type] holding [contents] one after another. */
    private fun box(type: Int, contents: List<ByteArray>): ByteArray {
        val size = HEADER + contents.sumOf { it.size }
        val out = ByteArray(size)
        putInt32(out, 0, size)
        putInt32(out, 4, type)
        var at = HEADER
        for (content in contents) {
            content.copyInto(out, at)
            at += content.size
        }
        return out
    }

    private fun int32(bytes: ByteArray, at: Int): Int =
        ((bytes[at].toInt() and 0xFF) shl 24) or ((bytes[at + 1].toInt() and 0xFF) shl 16) or
            ((bytes[at + 2].toInt() and 0xFF) shl 8) or (bytes[at + 3].toInt() and 0xFF)

    private fun putInt32(bytes: ByteArray, at: Int, value: Int) {
        bytes[at] = (value shr 24).toByte()
        bytes[at + 1] = (value shr 16).toByte()
        bytes[at + 2] = (value shr 8).toByte()
        bytes[at + 3] = value.toByte()
    }

    /** A box's size and type. */
    private const val HEADER = 8

    /** `moov`: the movie's index. */
    private const val MOOV = 0x6D6F6F76

    /** `udta`: user data. */
    private const val UDTA = 0x75647461

    /** `free`: space nothing reads. */
    private const val FREE = 0x66726565

    /** `©xyz`: where it was recorded. */
    private const val XYZ = 0xA978797A.toInt()

    /** The language Android's recorder gives the location: 0x15C7, packed ISO 639-2 "eng". */
    private const val LANGUAGE = 0x15C7
}
