package com.xlythe.camera.compose

import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.SYSTEM
import okio.buffer
import okio.use

/**
 * Marks an MP4's AAC priming as Apple's and Android's own encoders do, for a muxer that doesn't:
 * each sound track gets an edit list that starts past the encoder's priming, and the 'roll' sample
 * group Apple's encoder writes. A player that honours edit lists then skips the priming, and
 * AVFoundation, which skips 2112 samples of its own accord in a sound track without that group,
 * takes the edit list's word instead.
 */
internal object Mp4Priming {
    /**
     * Marks the sound tracks of the MP4 at [path] as starting [primingSamples] in and lasting
     * [lengthUs] at most. Rewrites only the movie box where it's last in the file, as a muxer
     * that seeks back leaves it; otherwise rewrites the file, moving its chunk offsets to suit.
     * Does nothing to a file without sound.
     *
     * @throws okio.IOException where the file can't be read or written, or isn't an MP4
     */
    fun mark(path: String, primingSamples: Long, lengthUs: Long? = null, fileSystem: FileSystem = FileSystem.SYSTEM) {
        require(primingSamples >= 0) { "Priming can't be negative" }
        val file = path.toPath()
        val (moovAt, moovSize, fileSize) = fileSystem.openReadOnly(file).use { handle ->
            val size = handle.size()
            var offset = 0L
            val header = ByteArray(16)
            var found: Pair<Long, Long>? = null
            while (offset + 8 <= size) {
                if (handle.read(offset, header, 0, 16) < 8) break
                var boxSize = header.u32(0)
                if (boxSize == 1L) boxSize = header.u64(8) else if (boxSize == 0L) boxSize = size - offset
                if (boxSize < 8) break
                if (header.decodeToString(4, 8) == "moov") found = offset to boxSize
                offset += boxSize
            }
            val (at, length) = found ?: throw okio.IOException("No movie box in $path")
            Triple(at, length, size)
        }
        if (moovSize > MAX_MOVIE_BYTES) throw okio.IOException("The movie box is too large")
        val moovBytes = ByteArray(moovSize.toInt())
        fileSystem.openReadOnly(file).use { it.read(moovAt, moovBytes, 0, moovBytes.size) }
        val headerSize = if (moovBytes.u32(0) == 1L) 16 else 8
        val moov = Box("moov", moovBytes, headerSize, moovBytes.size)
        if (!markSound(moov, primingSamples, lengthUs)) return
        val last = moovAt + moovSize == fileSize
        val delta = moov.size() - moovSize
        if (!last && delta != 0L) moveChunks(moov, after = moovAt, by = delta)
        val bytes = moov.write()
        if (last) {
            fileSystem.openReadWrite(file).use { handle ->
                handle.resize(moovAt + bytes.size)
                handle.write(moovAt, bytes, 0, bytes.size)
            }
            return
        }
        val temporary = "$path.priming".toPath()
        try {
            fileSystem.openReadOnly(file).use { handle ->
                fileSystem.sink(temporary).buffer().use { sink ->
                    handle.source(0).use { start -> copy(start, sink, moovAt) }
                    sink.write(bytes)
                    handle.source(moovAt + moovSize).use { rest -> sink.writeAll(rest) }
                }
            }
            fileSystem.atomicMove(temporary, file)
        } finally {
            fileSystem.delete(temporary, mustExist = false)
        }
    }

    /** Gives each sound track in [moov] its edit list and roll group; false where it has none. */
    private fun markSound(moov: Box, primingSamples: Long, lengthUs: Long?): Boolean {
        val mvhd = moov.child("mvhd") ?: return false
        val movieScale = if (mvhd.version == 1) mvhd.body.u32(20) else mvhd.body.u32(12)
        if (movieScale <= 0) return false
        var marked = false
        var longest = 0L
        for (trak in moov.children("trak")) {
            val tkhd = trak.child("tkhd") ?: continue
            val mdia = trak.child("mdia")
            val handler = mdia?.child("hdlr")?.body?.decodeToString(8, 12)
            val mdhd = mdia?.child("mdhd")
            val stbl = mdia?.child("minf")?.child("stbl")
            if (handler != "soun" || mdhd == null || stbl == null) {
                longest = maxOf(longest, tkhd.duration())
                continue
            }
            val trackScale = if (mdhd.version == 1) mdhd.body.u32(20) else mdhd.body.u32(12)
            val media = if (mdhd.version == 1) mdhd.body.u64(24) else mdhd.body.u32(16)
            if (trackScale <= 0) continue
            var played = (media - primingSamples).coerceAtLeast(0)
            if (lengthUs != null) played = minOf(played, lengthUs * trackScale / 1_000_000)
            val segment = played * movieScale / trackScale
            trak.replace("edts", Box.container("edts", listOf(Box.leaf("elst", elst(segment, primingSamples)))), after = "tkhd")
            tkhd.setDuration(segment)
            longest = maxOf(longest, segment)
            if (stbl.children("sgpd").none { it.body.decodeToString(4, 8) == "roll" }) {
                val samples = (stbl.child("stsz") ?: stbl.child("stz2"))?.body?.u32(8) ?: 0L
                stbl.add(Box.leaf("sgpd", Buffer().writeInt(1 shl 24).writeUtf8("roll").writeInt(2).writeInt(1).writeShort(-1).readByteArray()))
                stbl.add(Box.leaf("sbgp", Buffer().writeInt(0).writeUtf8("roll").writeInt(1).writeInt(samples.toInt()).writeInt(1).readByteArray()))
            }
            marked = true
        }
        if (marked) mvhd.setDuration(longest)
        return marked
    }

    /** An edit list of one edit: [segment] long in the movie's scale, from [mediaTime] in the track's. */
    private fun elst(segment: Long, mediaTime: Long): ByteArray {
        val buffer = Buffer()
        if (segment > 0xFFFFFFFFL || mediaTime > Int.MAX_VALUE) {
            buffer.writeInt(1 shl 24).writeInt(1).writeLong(segment).writeLong(mediaTime)
        } else {
            buffer.writeInt(0).writeInt(1).writeInt(segment.toInt()).writeInt(mediaTime.toInt())
        }
        return buffer.writeInt(0x00010000).readByteArray()
    }

    /** Moves every chunk offset in [moov] past [after] by [by] bytes, for a movie box that grew. */
    private fun moveChunks(moov: Box, after: Long, by: Long) {
        for (trak in moov.children("trak")) {
            val stbl = trak.child("mdia")?.child("minf")?.child("stbl") ?: continue
            stbl.child("stco")?.let { stco ->
                val count = stco.body.u32(4).toInt()
                for (i in 0 until count) {
                    val at = 8 + 4 * i
                    val offset = stco.body.u32(at)
                    if (offset > after) stco.body.putU32(at, offset + by)
                }
            }
            stbl.child("co64")?.let { co64 ->
                val count = co64.body.u32(4).toInt()
                for (i in 0 until count) {
                    val at = 8 + 8 * i
                    val offset = co64.body.u64(at)
                    if (offset > after) co64.body.putU64(at, offset + by)
                }
            }
        }
    }

    private fun copy(source: okio.Source, sink: okio.BufferedSink, count: Long) {
        var left = count
        val buffer = Buffer()
        while (left > 0) {
            val read = source.read(buffer, minOf(left, 64L * 1024))
            if (read < 0) throw okio.EOFException()
            sink.write(buffer, read)
            left -= read
        }
    }

    /** A box: its children where it's a container this edits within, else its body. */
    private class Box private constructor(
        /** Its four-letter type. */
        val type: String,
        /** Its body, for a box that isn't edited within. */
        val body: ByteArray,
        /** Its children, for a container, else null. */
        val kids: MutableList<Box>?,
    ) {
        /** The version byte of a full box. */
        val version: Int get() = body[0].toInt()

        fun child(type: String): Box? = kids?.firstOrNull { it.type == type }

        fun children(type: String): List<Box> = kids?.filter { it.type == type }.orEmpty()

        fun add(box: Box) {
            kids!!.add(box)
        }

        /** Puts [box] where the child of its type is, or after the first [after] where there's none. */
        fun replace(type: String, box: Box, after: String) {
            val list = kids!!
            val index = list.indexOfFirst { it.type == type }
            if (index >= 0) {
                list[index] = box
            } else {
                list.add(list.indexOfFirst { it.type == after } + 1, box)
            }
        }

        /** A movie, track or media header's duration. */
        fun duration(): Long = when (type) {
            "tkhd" -> if (version == 1) body.u64(28) else body.u32(20)
            else -> if (version == 1) body.u64(24) else body.u32(16)
        }

        fun setDuration(duration: Long) {
            when (type) {
                "tkhd" -> if (version == 1) body.putU64(28, duration) else body.putU32(20, duration)
                else -> if (version == 1) body.putU64(24, duration) else body.putU32(16, duration)
            }
        }

        fun size(): Long = 8L + (kids?.sumOf { it.size() } ?: body.size.toLong())

        fun write(): ByteArray {
            val buffer = Buffer()
            writeTo(buffer)
            return buffer.readByteArray()
        }

        private fun writeTo(buffer: Buffer) {
            buffer.writeInt(size().toInt()).writeUtf8(type)
            val children = kids
            if (children == null) buffer.write(body) else children.forEach { it.writeTo(buffer) }
        }

        companion object {
            /** The containers this edits within. */
            private val CONTAINERS = setOf("moov", "trak", "mdia", "minf", "stbl", "edts")

            fun leaf(type: String, body: ByteArray) = Box(type, body, null)

            fun container(type: String, children: List<Box>) = Box(type, ByteArray(0), children.toMutableList())

            /** The box of [type] whose body runs from [start] to [end] of [data]. */
            operator fun invoke(type: String, data: ByteArray, start: Int, end: Int): Box {
                if (type !in CONTAINERS) return Box(type, data.copyOfRange(start, end), null)
                val children = mutableListOf<Box>()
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
                    if (size < header || p + size > end) throw okio.IOException("A damaged box")
                    children += Box(data.decodeToString(p + 4, p + 8), data, p + header, (p + size).toInt())
                    p += size.toInt()
                }
                return Box(type, ByteArray(0), children)
            }
        }
    }

    /** The largest movie box this rewrites. */
    private const val MAX_MOVIE_BYTES = 64L * 1024 * 1024

    private fun ByteArray.u32(at: Int): Long =
        ((this[at].toLong() and 0xFF) shl 24) or ((this[at + 1].toLong() and 0xFF) shl 16) or
            ((this[at + 2].toLong() and 0xFF) shl 8) or (this[at + 3].toLong() and 0xFF)

    private fun ByteArray.u64(at: Int): Long = (u32(at) shl 32) or u32(at + 4)

    private fun ByteArray.putU32(at: Int, value: Long) {
        for (i in 0 until 4) this[at + i] = (value shr (24 - 8 * i)).toByte()
    }

    private fun ByteArray.putU64(at: Int, value: Long) {
        putU32(at, value ushr 32)
        putU32(at + 4, value and 0xFFFFFFFFL)
    }
}
