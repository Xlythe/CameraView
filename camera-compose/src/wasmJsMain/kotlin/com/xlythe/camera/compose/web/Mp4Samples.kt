package com.xlythe.camera.compose.web

import com.xlythe.camera.compose.platformFileSystem
import okio.FileHandle
import okio.IOException
import okio.Path.Companion.toPath
import okio.use

/**
 * An MP4's tracks as WebCodecs decodes them: each one's codec string and decoder configuration,
 * and where each of its samples is in the file and when it shows, for an export to read.
 */
internal class Mp4Samples private constructor(
    /** The tracks with a codec this reads. */
    val tracks: List<Track>,
) {
    /** The first video track, or null. */
    val video: Track? get() = tracks.firstOrNull { it.video }

    /** The first sound track, or null. */
    val audio: Track? get() = tracks.firstOrNull { !it.video }

    /** One track. */
    class Track(
        /** Whether it's video; otherwise it's sound. */
        val video: Boolean,
        /** Its WebCodecs codec string, such as `avc1.640028` or `mp4a.40.2`. */
        val codec: String,
        /** Its decoder configuration: an avcC, hvcC, AudioSpecificConfig or OpusHead; or null. */
        val description: ByteArray?,
        /** Its frames' width as stored, for video. */
        val width: Int,
        /** Its frames' height as stored, for video. */
        val height: Int,
        /** Its sound's samples a second, for sound. */
        val sampleRate: Int,
        /** Its sound's channels, for sound. */
        val channels: Int,
        /** Its samples, in the order they're decoded. */
        val samples: List<Sample>,
        /** Where it stops playing, in microseconds, as its edit list says; or its samples' end. */
        val endUs: Long,
    )

    /** One sample: an encoded frame, or a packet of sound. */
    class Sample(
        /** Where it starts in the file. */
        val offset: Long,
        /** How many bytes it has. */
        val size: Int,
        /** When it shows, in microseconds from the start of the video as its edit list plays it. */
        val presentationUs: Long,
        /** How long it lasts, in microseconds. */
        val durationUs: Long,
        /** Whether a decoder may start at it. */
        val key: Boolean,
    )

    companion object {
        /** The largest movie box read, beyond which a file is taken as damaged. */
        private const val MAX_MOVIE_BYTES = 64L * 1024 * 1024

        /** Reads the file at [path], or null where it isn't an MP4 this can read. */
        fun read(path: String): Mp4Samples? = try {
            platformFileSystem.openReadOnly(path.toPath()).use { handle ->
                val movie = movieOf(handle) ?: return null
                var movieScale = 0L
                val tracks = mutableListOf<Track>()
                for ((type, s, e) in boxes(movie, 0, movie.size)) {
                    when (type) {
                        "mvhd" -> movieScale = movie.u32(s + if (movie[s].toInt() == 1) 20 else 12)
                        "trak" -> trackOf(movie, s, e, movieScale)?.let { tracks += it }
                    }
                }
                Mp4Samples(tracks)
            }
        } catch (e: IOException) {
            null
        } catch (e: IndexOutOfBoundsException) {
            null
        }

        /** Reads [sample]'s bytes from [handle]. */
        fun bytesOf(handle: FileHandle, sample: Sample): ByteArray {
            val bytes = ByteArray(sample.size)
            if (handle.read(sample.offset, bytes, 0, bytes.size) < bytes.size) throw IOException("The file ends early")
            return bytes
        }

        /** The movie box's body, or null where there's none. */
        private fun movieOf(handle: FileHandle): ByteArray? {
            val size = handle.size()
            var offset = 0L
            val header = ByteArray(16)
            while (offset + 8 <= size) {
                if (handle.read(offset, header, 0, 16) < 8) return null
                var boxSize = header.u32(0)
                var headerSize = 8
                if (boxSize == 1L) {
                    boxSize = header.u64(8)
                    headerSize = 16
                } else if (boxSize == 0L) {
                    boxSize = size - offset
                }
                if (boxSize < headerSize) return null
                if (header.decodeToString(4, 8) == "moov") {
                    val bodySize = boxSize - headerSize
                    if (bodySize > MAX_MOVIE_BYTES) return null
                    val body = ByteArray(bodySize.toInt())
                    if (handle.read(offset + headerSize, body, 0, body.size) < body.size) return null
                    return body
                }
                offset += boxSize
            }
            return null
        }

        /** The track in [data] from [start] to [end], or null where its codec isn't one this reads. */
        private fun trackOf(data: ByteArray, start: Int, end: Int, movieScale: Long): Track? {
            var handler = ""
            var timescale = 0L
            // The edit list: time before the media starts, in the movie's units, and where it starts.
            var emptyTicks = 0L
            var mediaStart = -1L
            var editTicks = -1L
            var entry: Triple<String, Int, Int>? = null
            var deltas: List<Pair<Long, Long>> = emptyList()
            var offsets: List<Pair<Long, Long>> = emptyList()
            var keys: Set<Long>? = null
            var sizes: List<Int> = emptyList()
            var chunks: List<Pair<Long, Long>> = emptyList()
            var chunkOffsets: List<Long> = emptyList()
            fun walk(from: Int, to: Int) {
                for ((type, s, e) in boxes(data, from, to)) {
                    when (type) {
                        "mdhd" -> timescale = data.u32(s + if (data[s].toInt() == 1) 20 else 12)
                        "hdlr" -> handler = data.decodeToString(s + 8, s + 12)
                        "elst" -> {
                            val version = data[s].toInt()
                            var p = s + 8
                            repeat(data.u32(s + 4).toInt()) {
                                val duration = if (version == 1) data.u64(p) else data.u32(p)
                                val time = if (version == 1) data.u64(p + 8) else data.s32(p + 4).toLong()
                                p += if (version == 1) 20 else 12
                                if (mediaStart < 0) {
                                    if (time < 0) {
                                        emptyTicks += duration
                                    } else {
                                        mediaStart = time
                                        editTicks = duration
                                    }
                                }
                            }
                        }
                        "stsd" -> if (data.u32(s + 4) > 0) {
                            val size = data.u32(s + 8).toInt()
                            entry = Triple(data.decodeToString(s + 12, s + 16), s + 16, s + 8 + size)
                        }
                        "stts" -> deltas = pairs(data, s)
                        "ctts" -> offsets = pairs(data, s, signed = data[s].toInt() == 1)
                        "stss" -> keys = (0 until data.u32(s + 4).toInt()).mapTo(HashSet()) { data.u32(s + 8 + it * 4) - 1 }
                        "stsz" -> {
                            val uniform = data.u32(s + 4).toInt()
                            val count = data.u32(s + 8).toInt()
                            sizes = List(count) { if (uniform != 0) uniform else data.u32(s + 12 + it * 4).toInt() }
                        }
                        "stsc" -> chunks = (0 until data.u32(s + 4).toInt()).map {
                            data.u32(s + 8 + it * 12) to data.u32(s + 12 + it * 12)
                        }
                        "stco" -> chunkOffsets = List(data.u32(s + 4).toInt()) { data.u32(s + 8 + it * 4) }
                        "co64" -> chunkOffsets = List(data.u32(s + 4).toInt()) { data.u64(s + 8 + it * 8) }
                        "edts", "mdia", "minf", "stbl" -> walk(s, e)
                    }
                }
            }
            walk(start, end)
            val (format, entryStart, entryEnd) = entry ?: return null
            if (timescale <= 0 || handler !in setOf("vide", "soun")) return null
            val video = handler == "vide"
            val config = if (video) videoConfig(data, format, entryStart, entryEnd) else audioConfig(data, format, entryStart, entryEnd)
            config ?: return null
            // Each sample's place: chunk by chunk, as many as the chunk table says.
            val places = LongArray(sizes.size)
            var sample = 0
            for ((i, chunkOffset) in chunkOffsets.withIndex()) {
                val run = chunks.lastOrNull { it.first <= i + 1 } ?: break
                var at = chunkOffset
                repeat(run.second.toInt()) {
                    if (sample < places.size) {
                        places[sample] = at
                        at += sizes[sample]
                        sample++
                    }
                }
            }
            val emptyUs = if (movieScale > 0) emptyTicks * 1_000_000 / movieScale else 0L
            val skipped = maxOf(mediaStart, 0L)
            val durations = expand(deltas, sizes.size)
            val shifts = expand(offsets, sizes.size)
            var decodeTime = 0L
            val samples = List(sizes.size) { i ->
                Sample(
                    offset = places[i],
                    size = sizes[i],
                    presentationUs = emptyUs + (decodeTime + shifts[i] - skipped) * 1_000_000 / timescale,
                    durationUs = durations[i] * 1_000_000 / timescale,
                    key = keys?.contains(i.toLong()) ?: true,
                ).also { decodeTime += durations[i] }
            }
            val endUs = if (editTicks > 0 && movieScale > 0) {
                emptyUs + editTicks * 1_000_000 / movieScale
            } else {
                emptyUs + (decodeTime - skipped) * 1_000_000 / timescale
            }
            return Track(video, config.codec, config.description, config.width, config.height, config.rate, config.channels, samples, endUs)
        }

        /** A run-length table, one value a sample for [count] samples. */
        private fun expand(runs: List<Pair<Long, Long>>, count: Int): LongArray {
            val values = LongArray(count)
            var i = 0
            for ((times, value) in runs) {
                repeat(times.toInt()) { if (i < count) values[i++] = value }
            }
            return values
        }

        /** The (count, value) pairs of an stts or ctts box. */
        private fun pairs(data: ByteArray, s: Int, signed: Boolean = false): List<Pair<Long, Long>> =
            (0 until data.u32(s + 4).toInt()).map {
                val value = if (signed) data.s32(s + 12 + it * 8).toLong() else data.u32(s + 12 + it * 8)
                data.u32(s + 8 + it * 8) to value
            }

        /** A track's codec, decoder configuration and format. */
        private class Config(
            val codec: String,
            val description: ByteArray?,
            val width: Int = 0,
            val height: Int = 0,
            val rate: Int = 0,
            val channels: Int = 0,
        )

        /** A visual sample entry's codec, or null for one WebCodecs isn't given here. */
        private fun videoConfig(data: ByteArray, format: String, start: Int, end: Int): Config? {
            val width = data.u16(start + 24)
            val height = data.u16(start + 26)
            val children = boxes(data, start + 78, end)
            fun body(type: String) = children.firstOrNull { it.first == type }?.let { data.copyOfRange(it.second, it.third) }
            return when (format) {
                "avc1", "avc3" -> body("avcC")?.let { avcc ->
                    Config(format + "." + hex(avcc[1]) + hex(avcc[2]) + hex(avcc[3]), avcc, width, height)
                }
                "hvc1", "hev1" -> body("hvcC")?.let { hvcc -> Config(hevcCodec(format, hvcc), hvcc, width, height) }
                else -> null
            }
        }

        /** An audio sample entry's codec, or null for one WebCodecs isn't given here. */
        private fun audioConfig(data: ByteArray, format: String, start: Int, end: Int): Config? {
            val version = data.u16(start + 8)
            val channels = data.u16(start + 16)
            val rate = (data.u32(start + 24) shr 16).toInt()
            val children = boxes(data, start + 28 + if (version == 1) 16 else if (version == 2) 36 else 0, end)
            fun body(type: String) = children.firstOrNull { it.first == type }?.let { data.copyOfRange(it.second, it.third) }
            return when (format) {
                "mp4a" -> body("esds")?.let { esds ->
                    val specific = aacConfig(esds) ?: return null
                    var objectType = (specific[0].toInt() and 0xFF) shr 3
                    if (objectType == 31) objectType = 32 + (((specific[0].toInt() and 0x07) shl 3) or ((specific[1].toInt() and 0xFF) shr 5))
                    Config("mp4a.40.$objectType", specific, rate = rate, channels = channels)
                }
                "Opus" -> body("dOps")?.let { dops ->
                    // WebCodecs takes Ogg's OpusHead: dOps's fields, little-endian, after its magic.
                    val head = ByteArray(19 + maxOf(0, dops.size - 11))
                    "OpusHead".encodeToByteArray().copyInto(head)
                    head[8] = 1
                    head[9] = dops[1]
                    head[10] = dops[3]; head[11] = dops[2]
                    head[12] = dops[7]; head[13] = dops[6]; head[14] = dops[5]; head[15] = dops[4]
                    head[16] = dops[9]; head[17] = dops[8]
                    head[18] = dops[10]
                    dops.copyInto(head, 19, 11)
                    Config("opus", head, rate = 48_000, channels = dops[1].toInt() and 0xFF)
                }
                else -> null
            }
        }

        /** The AudioSpecificConfig in an esds box's descriptors, or null. */
        private fun aacConfig(esds: ByteArray): ByteArray? {
            var p = 4
            while (p < esds.size) {
                val tag = esds[p++].toInt() and 0xFF
                // The length: seven bits a byte, while the top bit says more follow.
                var length = 0
                var more = true
                var read = 0
                while (more && read < 4) {
                    if (p >= esds.size) return null
                    val b = esds[p++].toInt() and 0xFF
                    length = (length shl 7) or (b and 0x7F)
                    more = b and 0x80 != 0
                    read++
                }
                when (tag) {
                    // The elementary stream descriptor: an id and flags, then what's inside.
                    0x03 -> {
                        val flags = esds[p + 2].toInt() and 0xFF
                        p += 3
                        if (flags and 0x80 != 0) p += 2
                        if (flags and 0x40 != 0) p += 1 + (esds[p].toInt() and 0xFF)
                        if (flags and 0x20 != 0) p += 2
                    }
                    // The decoder configuration: its fixed fields, then the specific information.
                    0x04 -> p += 13
                    0x05 -> return esds.copyOfRange(p, minOf(esds.size, p + length))
                    else -> p += length
                }
            }
            return null
        }

        /** HEVC's codec string, from its hvcC: profile, compatibility, tier and level, and constraints. */
        private fun hevcCodec(format: String, hvcc: ByteArray): String {
            val first = hvcc[1].toInt() and 0xFF
            val space = listOf("", "A", "B", "C")[first shr 6]
            val tier = if (first and 0x20 != 0) "H" else "L"
            val profile = first and 0x1F
            var compatibility = hvcc.u32(2)
            // The compatibility flags, bit-reversed, as the codec string writes them.
            var reversed = 0L
            repeat(32) {
                reversed = (reversed shl 1) or (compatibility and 1)
                compatibility = compatibility shr 1
            }
            val level = hvcc[12].toInt() and 0xFF
            val constraints = (6 until 12).map { hvcc[it].toInt() and 0xFF }.dropLastWhile { it == 0 }
            return buildString {
                append(format).append('.').append(space).append(profile).append('.')
                append(reversed.toString(16).uppercase()).append('.').append(tier).append(level)
                constraints.forEach { append('.').append(it.toString(16).uppercase()) }
            }
        }

        private fun hex(byte: Byte): String = (byte.toInt() and 0xFF).toString(16).padStart(2, '0')

        /** The boxes from [start] to [end] of [data]: each one's type and body. */
        private fun boxes(data: ByteArray, start: Int, end: Int): List<Triple<String, Int, Int>> {
            val found = mutableListOf<Triple<String, Int, Int>>()
            var p = start
            while (p + 8 <= end) {
                var size = data.u32(p)
                var header = 8
                if (size == 1L) {
                    size = data.u64(p + 8)
                    header = 16
                } else if (size == 0L) {
                    size = (end - p).toLong()
                }
                if (size < header || p + size > end) break
                found += Triple(data.decodeToString(p + 4, p + 8), p + header, (p + size).toInt())
                p += size.toInt()
            }
            return found
        }

        private fun ByteArray.u32(at: Int): Long =
            ((this[at].toLong() and 0xFF) shl 24) or ((this[at + 1].toLong() and 0xFF) shl 16) or
                ((this[at + 2].toLong() and 0xFF) shl 8) or (this[at + 3].toLong() and 0xFF)

        private fun ByteArray.s32(at: Int): Int = u32(at).toInt()

        private fun ByteArray.u16(at: Int): Int = ((this[at].toInt() and 0xFF) shl 8) or (this[at + 1].toInt() and 0xFF)

        private fun ByteArray.u64(at: Int): Long = (u32(at) shl 32) or u32(at + 4)
    }
}
