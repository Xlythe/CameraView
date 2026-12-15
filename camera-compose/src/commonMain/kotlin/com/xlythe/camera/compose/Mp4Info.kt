package com.xlythe.camera.compose

import okio.FileSystem
import okio.IOException
import okio.Path.Companion.toPath
import okio.SYSTEM
import okio.use

/**
 * What an MP4 or QuickTime file says about its tracks, read from its movie box alone: enough to
 * plan an edit of it, and for tests to check one, without decoding anything.
 */
internal class Mp4Info(
    /** The movie's timescale: its units a second. */
    val timescale: Long,
    /** How long the movie lasts, in [timescale] units. */
    val duration: Long,
    /** Its tracks, in the order the file lists them. */
    val tracks: List<Track>,
) {
    /** The first video track, or null for none. */
    val video: Track? get() = tracks.firstOrNull { it.handler == "vide" }

    /** The first sound track, or null for none. */
    val audio: Track? get() = tracks.firstOrNull { it.handler == "soun" }

    /** How long the movie lasts, in microseconds. */
    val durationUs: Long get() = if (timescale > 0) duration * MICROS / timescale else 0

    /** A track. */
    class Track(
        /** Its handler: "vide" for video, "soun" for sound. */
        val handler: String,
        /** Its sample entry's type, such as "avc1", "hvc1" or "mp4a". */
        val format: String,
        /** Its media's timescale: its units a second. */
        val timescale: Long,
        /** How long its media lasts, in [timescale] units. */
        val duration: Long,
        /** How many samples (frames, for video) it has. */
        val sampleCount: Long,
        /** Its width, as its header shows it, before any turn, in pixels. */
        val width: Int,
        /** Its height, likewise. */
        val height: Int,
        /** How far its header turns it clockwise to show it: 0, 90, 180 or 270. */
        val rotationDegrees: Int,
        /** Whether its header mirrors it. */
        val mirrored: Boolean,
        /** Its edit list: where each part of the movie's timeline comes from in its media. */
        val edits: List<Edit>,
        /** For video, the frames' width as its sample entry gives it, or 0. */
        val codedWidth: Int = 0,
        /** For video, the frames' height likewise, or 0. */
        val codedHeight: Int = 0,
    ) {
        /** The frames' width before any turn: the sample entry's, else the header's. */
        val storedWidth: Int get() = if (codedWidth > 0) codedWidth else width

        /** The frames' height before any turn, likewise. */
        val storedHeight: Int get() = if (codedHeight > 0) codedHeight else height

        /** How long its media lasts, in microseconds. */
        val durationUs: Long get() = if (timescale > 0) duration * MICROS / timescale else 0

        /** Its average frame rate, for video, in frames a second. */
        val framesPerSecond: Double get() = if (duration > 0) sampleCount.toDouble() * timescale / duration else 0.0
    }

    /** One entry in a track's edit list. */
    class Edit(
        /** How long it lasts, in the movie's timescale units. */
        val duration: Long,
        /** Where it starts in the track's media, in the track's units, or -1 for a gap. */
        val mediaTime: Long,
    )

    companion object {
        /** Microseconds in a second. */
        private const val MICROS = 1_000_000L

        /** The largest movie box read, beyond which a file is taken as damaged. */
        private const val MAX_MOVIE_BYTES = 64L * 1024 * 1024

        /**
         * Reads the file at [path], or null where it isn't an MP4 or QuickTime file with a movie
         * box this can read.
         */
        fun read(path: String, fileSystem: FileSystem = FileSystem.SYSTEM): Mp4Info? = try {
            fileSystem.openReadOnly(path.toPath()).use { handle ->
                val size = handle.size()
                var offset = 0L
                var movie: ByteArray? = null
                val header = ByteArray(16)
                while (offset + 8 <= size && movie == null) {
                    if (handle.read(offset, header, 0, 16) < 8) break
                    var boxSize = header.u32(0)
                    val type = header.decodeToString(4, 8)
                    var headerSize = 8
                    if (boxSize == 1L) {
                        boxSize = header.u64(8)
                        headerSize = 16
                    } else if (boxSize == 0L) {
                        boxSize = size - offset
                    }
                    if (boxSize < headerSize) break
                    if (type == "moov") {
                        val bodySize = boxSize - headerSize
                        if (bodySize > MAX_MOVIE_BYTES) return null
                        val body = ByteArray(bodySize.toInt())
                        if (handle.read(offset + headerSize, body, 0, body.size) < body.size) return null
                        movie = body
                    }
                    offset += boxSize
                }
                movie?.let { parseMovie(it) }
            }
        } catch (e: IOException) {
            null
        } catch (e: IndexOutOfBoundsException) {
            null
        }

        /** Reads a movie box's body. */
        fun parseMovie(movie: ByteArray): Mp4Info? {
            var timescale = 0L
            var duration = 0L
            val tracks = mutableListOf<Track>()
            for ((type, start, end) in boxes(movie, 0, movie.size)) {
                when (type) {
                    "mvhd" -> {
                        val version = movie[start].toInt()
                        if (version == 1) {
                            timescale = movie.u32(start + 20)
                            duration = movie.u64(start + 24)
                        } else {
                            timescale = movie.u32(start + 12)
                            duration = movie.u32(start + 16)
                        }
                    }
                    "trak" -> parseTrack(movie, start, end)?.let { tracks += it }
                }
            }
            return if (timescale > 0) Mp4Info(timescale, duration, tracks) else null
        }

        private fun parseTrack(data: ByteArray, start: Int, end: Int): Track? {
            var width = 0
            var height = 0
            var rotation = 0
            var mirrored = false
            var handler = ""
            var format = ""
            var timescale = 0L
            var duration = 0L
            var samples = 0L
            var codedWidth = 0
            var codedHeight = 0
            val edits = mutableListOf<Edit>()
            fun walk(from: Int, to: Int) {
                for ((type, s, e) in boxes(data, from, to)) {
                    when (type) {
                        "tkhd" -> {
                            val version = data[s].toInt()
                            val matrix = s + if (version == 1) 52 else 40
                            val a = data.s32(matrix)
                            val b = data.s32(matrix + 4)
                            val c = data.s32(matrix + 12)
                            val d = data.s32(matrix + 16)
                            mirrored = a.toLong() * d - b.toLong() * c < 0
                            rotation = when {
                                a > 0 && d > 0 -> 0
                                b > 0 && c < 0 -> 90
                                a < 0 && d < 0 -> 180
                                b < 0 && c > 0 -> 270
                                // A mirrored matrix: the turn that's left once the mirror is undone.
                                a < 0 && d > 0 -> 0
                                a > 0 && d < 0 -> 180
                                b > 0 && c > 0 -> 90
                                b < 0 && c < 0 -> 270
                                else -> 0
                            }
                            width = (data.u32(matrix + 36) shr 16).toInt()
                            height = (data.u32(matrix + 40) shr 16).toInt()
                        }
                        "mdhd" -> {
                            val version = data[s].toInt()
                            if (version == 1) {
                                timescale = data.u32(s + 20)
                                duration = data.u64(s + 24)
                            } else {
                                timescale = data.u32(s + 12)
                                duration = data.u32(s + 16)
                            }
                        }
                        "hdlr" -> handler = data.decodeToString(s + 8, s + 12)
                        "elst" -> {
                            val version = data[s].toInt()
                            val count = data.u32(s + 4).toInt()
                            var p = s + 8
                            repeat(count) {
                                if (version == 1) {
                                    edits += Edit(data.u64(p), data.u64(p + 8))
                                    p += 20
                                } else {
                                    edits += Edit(data.u32(p), data.s32(p + 4).toLong())
                                    p += 12
                                }
                            }
                        }
                        "stsd" -> if (data.u32(s + 4) > 0) {
                            format = data.decodeToString(s + 12, s + 16)
                            if (handler == "vide" && s + 44 <= e) {
                                codedWidth = data.u16(s + 40)
                                codedHeight = data.u16(s + 42)
                            }
                        }
                        "stsz" -> samples = data.u32(s + 8)
                        "stz2" -> samples = data.u32(s + 8)
                        "edts", "mdia", "minf", "stbl" -> walk(s, e)
                    }
                }
            }
            walk(start, end)
            if (handler.isEmpty()) return null
            return Track(handler, format, timescale, duration, samples, width, height, rotation, mirrored, edits, codedWidth, codedHeight)
        }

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
