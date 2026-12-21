package com.xlythe.camera.compose.web

import com.xlythe.camera.compose.GeoLocation
import com.xlythe.camera.compose.iso6709
import com.xlythe.camera.compose.platformFileSystem
import okio.Buffer
import okio.FileHandle
import okio.Path.Companion.toPath
import kotlin.math.roundToLong

/**
 * Writes an MP4 from encoded samples as they come, as the other platforms' muxers write theirs:
 * the file type, then each sample appended to the media data, and once it's finished, the movie
 * box indexing them, with where it was recorded as QuickTime's `©xyz` user data. Each track's
 * samples come in decode order, stamped with when they show, in microseconds from the recording's
 * start; a track that starts later than another waits for it through its edit list.
 */
internal class Mp4Writer(
    /** The page's file it writes, which it makes or empties. */
    path: String,
    /** Where it was recorded, or null for nowhere. */
    private val location: GeoLocation?,
) {
    /** The file, open while it's written. */
    private val handle: FileHandle = platformFileSystem.openReadWrite(path.toPath()).also { it.resize(0) }

    /** Where the next sample goes in the file. */
    private var position = 0L

    /** The tracks, in the order they were added. */
    private val tracks = mutableListOf<Track>()

    /** Whether the movie box is written. */
    private var finished = false

    /** The bytes the samples take so far. */
    val sampleBytes: Long
        get() = position - MDAT_START - MDAT_HEADER

    init {
        val head = Buffer()
        box(head, "ftyp") {
            it.writeUtf8("isom").writeInt(0x200)
            for (brand in listOf("isom", "iso2", "avc1", "mp41")) it.writeUtf8(brand)
        }
        check(head.size == MDAT_START) { "The file type box is ${head.size} bytes" }
        // The media data's size is a 64-bit one, patched once the samples are in.
        head.writeInt(1).writeUtf8("mdat").writeLong(0)
        write(head.readByteArray())
    }

    /** Adds a track of [entry]'s samples, and returns it. */
    fun add(entry: SampleEntry): Track = Track(tracks.size + 1, entry).also { tracks += it }

    /**
     * Appends [bytes], a sample of [track], shown [ptsUs] after the recording starts for
     * [durationUs], or 0 where the encoder didn't say; [key] where a decoder may start at it.
     */
    fun write(track: Track, bytes: ByteArray, ptsUs: Long, durationUs: Long, key: Boolean) {
        check(!finished) { "The movie is finished" }
        track.offsets += position
        track.sizes += bytes.size
        track.pts += (ptsUs * track.timescale.toDouble() / MICROS).roundToLong()
        track.durations += (durationUs * track.timescale.toDouble() / MICROS).roundToLong()
        track.keys += key
        write(bytes)
    }

    /** Writes the movie box and closes the file, which then plays. */
    fun finish() {
        if (finished) return
        finished = true
        try {
            val mdatSize = position - MDAT_START
            val patch = Buffer().writeLong(mdatSize)
            handle.write(MDAT_START + 8, patch.readByteArray(), 0, 8)
            val moov = Buffer()
            moov(moov)
            write(moov.readByteArray())
            handle.flush()
        } finally {
            handle.close()
        }
    }

    /** Closes the file as it is, for the caller to delete. */
    fun abandon() {
        if (finished) return
        finished = true
        handle.close()
    }

    /** Appends [bytes] to the file. */
    private fun write(bytes: ByteArray) {
        handle.write(position, bytes, 0, bytes.size)
        position += bytes.size
    }

    /** The movie box: its header, each track that has samples, and where it was recorded. */
    private fun moov(out: Buffer) {
        val written = tracks.filter { it.sizes.isNotEmpty() }
        val start = written.minOfOrNull { it.firstPtsUs() } ?: 0L
        val durationMs = written.maxOfOrNull { (it.firstPtsUs() - start + it.durationUs()) / 1000 } ?: 0L
        val now = macTime()
        box(out, "moov") { moov ->
            fullBox(moov, "mvhd", 0, 0) {
                it.writeInt(now).writeInt(now).writeInt(MOVIE_TIMESCALE).writeInt(durationMs.toInt())
                it.writeInt(0x00010000).writeShort(0x0100).writeShort(0).writeLong(0)
                matrix(it)
                repeat(6) { _ -> it.writeInt(0) }
                it.writeInt(tracks.size + 1)
            }
            for (track in written) track.trak(moov, track.firstPtsUs() - start, now)
            location?.let { place ->
                box(moov, "udta") { udta ->
                    val text = iso6709(place).encodeToByteArray()
                    udta.writeInt(8 + 4 + text.size).writeInt(XYZ)
                    udta.writeShort(text.size).writeShort(LANGUAGE_UNDETERMINED_QUICKTIME).write(text)
                }
            }
        }
    }

    /** What a track's samples are, as its sample description says. */
    sealed class SampleEntry {
        /** Video [width] by [height], [fourcc] with its decoder's [config] in a [configType] box. */
        class Video(
            /** The sample entry's type: avc1 or hvc1. */
            val fourcc: String,
            /** The type of the box carrying [config]: avcC or hvcC. */
            val configType: String,
            /** The decoder configuration record, as the encoder describes it. */
            val config: ByteArray,
            /** The frames' width. */
            val width: Int,
            /** The frames' height. */
            val height: Int,
        ) : SampleEntry()

        /** AAC at [sampleRate] in [channels], with its AudioSpecificConfig, [config]. */
        class Aac(
            /** Samples a second. */
            val sampleRate: Int,
            /** Channels. */
            val channels: Int,
            /** The AudioSpecificConfig. */
            val config: ByteArray,
        ) : SampleEntry()

        /** Opus in [channels], skipping [preSkip] samples at 48 kHz at its start. */
        class Opus(
            /** Channels. */
            val channels: Int,
            /** The samples the decoder drops at the start, at 48 kHz. */
            val preSkip: Int,
            /** The rate the sound was recorded at. */
            val inputRate: Int,
        ) : SampleEntry()
    }

    /** A track's samples, as they're written. */
    inner class Track internal constructor(
        /** Its track ID, from 1. */
        private val id: Int,
        /** What its samples are. */
        private val entry: SampleEntry,
    ) {
        /** Its media's units a second. */
        val timescale: Int = when (entry) {
            is SampleEntry.Video -> VIDEO_TIMESCALE
            is SampleEntry.Aac -> entry.sampleRate
            is SampleEntry.Opus -> OPUS_RATE
        }

        /** Where each sample is in the file. */
        internal val offsets = mutableListOf<Long>()

        /** Each sample's size. */
        internal val sizes = mutableListOf<Int>()

        /** When each sample shows, in [timescale]'s units from the recording's start. */
        internal val pts = mutableListOf<Long>()

        /** How long each sample shows, as the encoder said, or 0. */
        internal val durations = mutableListOf<Long>()

        /** Whether each sample is one a decoder may start at. */
        internal val keys = mutableListOf<Boolean>()

        /** How many samples it has. */
        val count: Int
            get() = sizes.size

        /** Whether it's video. */
        private val video: Boolean
            get() = entry is SampleEntry.Video

        /** When its first sample shows, in microseconds from the recording's start. */
        internal fun firstPtsUs(): Long = (pts.minOrNull() ?: 0L) * MICROS / timescale

        /** How long it plays, in microseconds. */
        internal fun durationUs(): Long = mediaDuration() * MICROS / timescale

        /** When each sample decodes: the times they show, in order, from 0. */
        private fun dts(): List<Long> {
            val sorted = pts.sorted()
            return sorted.map { it - sorted.first() }
        }

        /** How long each sample lasts in decode order, the last as the encoder said or as the one before. */
        private fun sampleDurations(): List<Long> {
            val dts = dts()
            return dts.indices.map { i ->
                when {
                    i + 1 < dts.size -> dts[i + 1] - dts[i]
                    durations[i] > 0 -> durations[i]
                    i > 0 -> dts[i] - dts[i - 1]
                    else -> (timescale / DEFAULT_RATE).toLong()
                }
            }
        }

        /** The media's length in [timescale]'s units. */
        private fun mediaDuration(): Long = sampleDurations().sum()

        /** Its trak box, starting [delayUs] after the movie does. */
        internal fun trak(out: Buffer, delayUs: Long, now: Int) {
            val durationMs = durationUs() / 1000
            box(out, "trak") { trak ->
                fullBox(trak, "tkhd", 0, 3) {
                    it.writeInt(now).writeInt(now).writeInt(id).writeInt(0)
                    it.writeInt(((delayUs + durationUs()) / 1000).toInt())
                    it.writeLong(0).writeShort(0).writeShort(if (video) 0 else 1)
                    it.writeShort(if (video) 0 else 0x0100).writeShort(0)
                    matrix(it)
                    val (width, height) = (entry as? SampleEntry.Video)?.let { v -> v.width to v.height } ?: (0 to 0)
                    it.writeInt(width shl 16).writeInt(height shl 16)
                }
                box(trak, "edts") { edts ->
                    val edits = if (delayUs > 0) 2 else 1
                    fullBox(edts, "elst", 0, 0) {
                        it.writeInt(edits)
                        // A track that starts later waits that long, showing nothing.
                        if (delayUs > 0) it.writeInt((delayUs / 1000).toInt()).writeInt(-1).writeInt(0x00010000)
                        // The media shows from its first sample, which decodes at 0.
                        it.writeInt(durationMs.toInt()).writeInt(0).writeInt(0x00010000)
                    }
                }
                box(trak, "mdia") { mdia ->
                    fullBox(mdia, "mdhd", 0, 0) {
                        it.writeInt(now).writeInt(now).writeInt(timescale).writeInt(mediaDuration().toInt())
                        it.writeShort(LANGUAGE_UNDETERMINED).writeShort(0)
                    }
                    fullBox(mdia, "hdlr", 0, 0) {
                        it.writeInt(0).writeUtf8(if (video) "vide" else "soun").writeInt(0).writeInt(0).writeInt(0)
                        it.writeUtf8(if (video) "VideoHandler" else "SoundHandler").writeByte(0)
                    }
                    box(mdia, "minf") { minf ->
                        if (video) {
                            fullBox(minf, "vmhd", 0, 1) { it.writeLong(0) }
                        } else {
                            fullBox(minf, "smhd", 0, 0) { it.writeInt(0) }
                        }
                        box(minf, "dinf") { dinf ->
                            fullBox(dinf, "dref", 0, 0) { dref ->
                                dref.writeInt(1)
                                fullBox(dref, "url ", 0, 1) {}
                            }
                        }
                        box(minf, "stbl") { stbl(it) }
                    }
                }
            }
        }

        /** The sample table: the description, times, sync samples, sizes and where they are. */
        private fun stbl(out: Buffer) {
            fullBox(out, "stsd", 0, 0) { stsd ->
                stsd.writeInt(1)
                sampleEntry(stsd)
            }
            val durations = sampleDurations()
            fullBox(out, "stts", 0, 0) {
                val runs = runs(durations)
                it.writeInt(runs.size)
                for ((count, value) in runs) it.writeInt(count).writeInt(value.toInt())
            }
            val dts = dts()
            val first = pts.sorted().firstOrNull() ?: 0L
            val shown = pts.indices.map { pts[it] - first - dts[it] }
            if (shown.any { it != 0L }) {
                // Version 1: frames shown before they decode have negative offsets.
                fullBox(out, "ctts", 1, 0) {
                    val runs = runs(shown)
                    it.writeInt(runs.size)
                    for ((count, value) in runs) it.writeInt(count).writeInt(value.toInt())
                }
            }
            if (video && keys.any { !it }) {
                fullBox(out, "stss", 0, 0) {
                    val synced = keys.indices.filter { keys[it] }
                    it.writeInt(synced.size)
                    for (index in synced) it.writeInt(index + 1)
                }
            }
            fullBox(out, "stsc", 0, 0) { it.writeInt(1).writeInt(1).writeInt(1).writeInt(1) }
            fullBox(out, "stsz", 0, 0) {
                it.writeInt(0).writeInt(sizes.size)
                for (size in sizes) it.writeInt(size)
            }
            fullBox(out, "co64", 0, 0) {
                it.writeInt(offsets.size)
                for (offset in offsets) it.writeLong(offset)
            }
        }

        /** The sample description's one entry. */
        private fun sampleEntry(out: Buffer) {
            when (entry) {
                is SampleEntry.Video -> box(out, entry.fourcc) {
                    it.write(ByteArray(6)).writeShort(1)
                    it.write(ByteArray(16)).writeShort(entry.width).writeShort(entry.height)
                    it.writeInt(0x00480000).writeInt(0x00480000).writeInt(0).writeShort(1)
                    it.write(ByteArray(32)).writeShort(0x0018).writeShort(-1)
                    box(it, entry.configType) { config -> config.write(entry.config) }
                }
                is SampleEntry.Aac -> box(out, "mp4a") {
                    audioEntry(it, entry.channels, entry.sampleRate)
                    fullBox(it, "esds", 0, 0) { esds -> esds.write(esDescriptor(entry.config)) }
                }
                is SampleEntry.Opus -> box(out, "Opus") {
                    audioEntry(it, entry.channels, OPUS_RATE)
                    box(it, "dOps") { dops ->
                        dops.writeByte(0).writeByte(entry.channels).writeShort(entry.preSkip)
                        dops.writeInt(entry.inputRate).writeShort(0).writeByte(0)
                    }
                }
            }
        }
    }

    private companion object {
        /** Where the media data box starts: after the 32-byte file type box. */
        const val MDAT_START = 32L

        /** The media data box's header: a 64-bit size. */
        const val MDAT_HEADER = 16L

        /** The movie's units a second. */
        const val MOVIE_TIMESCALE = 1000

        /** A video track's units a second, as most cameras' MP4s have. */
        const val VIDEO_TIMESCALE = 90_000

        /** Opus's rate in an MP4, whatever it was recorded at. */
        const val OPUS_RATE = 48_000

        /** The rate a lone frame is taken to last for. */
        const val DEFAULT_RATE = 30

        /** Microseconds in a second. */
        const val MICROS = 1_000_000L

        /** ISO 639-2's "und" packed into 15 bits, as mdhd keeps a language. */
        const val LANGUAGE_UNDETERMINED = 0x55C4

        /** QuickTime's code for an undetermined language in user data text. */
        const val LANGUAGE_UNDETERMINED_QUICKTIME = 0x15C7

        /** `©xyz`: where it was recorded. */
        const val XYZ = 0xA978797A.toInt()

        /** Seconds from 1904, as MP4 keeps times, to 1970. */
        const val MAC_EPOCH_OFFSET = 2_082_844_800L

        /** Now, in seconds from 1904, wrapped to 32 bits as version 0's boxes keep it. */
        fun macTime(): Int = (nowMillis().toLong() / 1000 + MAC_EPOCH_OFFSET).toInt()

        /** Writes a box of [type] holding what [body] writes. */
        inline fun box(out: Buffer, type: String, body: (Buffer) -> Unit) {
            val inner = Buffer()
            body(inner)
            out.writeInt((8 + inner.size).toInt()).writeUtf8(type)
            out.writeAll(inner)
        }

        /** Writes a full box of [type], [version] and [flags], holding what [body] writes. */
        inline fun fullBox(out: Buffer, type: String, version: Int, flags: Int, body: (Buffer) -> Unit) =
            box(out, type) {
                it.writeInt((version shl 24) or flags)
                body(it)
            }

        /** The identity matrix, as tkhd and mvhd keep it. */
        fun matrix(out: Buffer) {
            for (value in intArrayOf(0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000)) out.writeInt(value)
        }

        /** An audio sample entry's fields before its own boxes. */
        fun audioEntry(out: Buffer, channels: Int, rate: Int) {
            out.write(ByteArray(6)).writeShort(1).writeLong(0)
            out.writeShort(channels).writeShort(16).writeShort(0).writeShort(0)
            out.writeInt(minOf(rate, 0xFFFF) shl 16)
        }

        /** MPEG-4's ES descriptor for AAC with [config], its AudioSpecificConfig. */
        fun esDescriptor(config: ByteArray): ByteArray {
            val specific = descriptor(0x05, config)
            val decoder = descriptor(
                0x04,
                byteArrayOf(0x40, 0x15, 0, 0, 0) + int(0) + int(0) + specific,
            )
            val sl = descriptor(0x06, byteArrayOf(0x02))
            return descriptor(0x03, byteArrayOf(0, 1, 0) + decoder + sl)
        }

        /** A descriptor of [tag] holding [body], its size in four bytes of seven bits. */
        fun descriptor(tag: Int, body: ByteArray): ByteArray {
            val size = body.size
            return byteArrayOf(
                tag.toByte(),
                (0x80 or (size shr 21 and 0x7F)).toByte(),
                (0x80 or (size shr 14 and 0x7F)).toByte(),
                (0x80 or (size shr 7 and 0x7F)).toByte(),
                (size and 0x7F).toByte(),
            ) + body
        }

        /** [value] as four big-endian bytes. */
        fun int(value: Int): ByteArray =
            byteArrayOf((value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte())

        /** [values] as runs of equal values: how many, and the value. */
        fun runs(values: List<Long>): List<Pair<Int, Long>> {
            val runs = mutableListOf<Pair<Int, Long>>()
            for (value in values) {
                val last = runs.lastOrNull()
                if (last != null && last.second == value) runs[runs.size - 1] = last.first + 1 to value
                else runs += 1 to value
            }
            return runs
        }
    }
}

/** Milliseconds since 1970, as the page's clock says. */
private fun nowMillis(): Double = js("Date.now()")
