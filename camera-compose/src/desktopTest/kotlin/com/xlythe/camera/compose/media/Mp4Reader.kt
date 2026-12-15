package com.xlythe.camera.compose.media

import java.io.File
import java.nio.ByteBuffer

/**
 * Reads an MP4's tracks from its boxes, as ISO/IEC 14496-12 lays them out, without GStreamer, so
 * the tests check the muxer's file with code that shares nothing with the muxer: each track's
 * kind, codec, size, timescale, edit list and every sample's decode and presentation time.
 */
internal class Mp4Reader(file: File) {
    /** The file's bytes. */
    private val bytes: ByteBuffer = ByteBuffer.wrap(file.readBytes())

    /** The tracks, in the file's order. */
    val tracks: List<Track>

    /** The movie's timescale, which edit lists count in. */
    val movieTimescale: Long

    init {
        val moov = children(0, bytes.limit()).firstOrNull { it.type == "moov" }
            ?: throw IllegalStateException("No moov box: the file wasn't finished")
        val mvhd = children(moov.body, moov.end).first { it.type == "mvhd" }
        movieTimescale = if (u8(mvhd.body) == 1) u32(mvhd.body + 20) else u32(mvhd.body + 12)
        tracks = children(moov.body, moov.end).filter { it.type == "trak" }.map(::track)
    }

    /** One track. */
    class Track(
        /** The handler: vide or soun. */
        val handler: String,
        /** The codec's sample entry: avc1, hvc1, hev1 or mp4a. */
        val codec: String,
        /**
         * Every sample entry's type, in order: one, unless the stream's parameter sets changed
         * partway, as when another encoder took over.
         */
        val sampleEntries: List<String>,
        /** The width tkhd gives, for video. */
        val width: Int,
        /** The height tkhd gives, for video. */
        val height: Int,
        /** Ticks a second in this track's times. */
        val timescale: Long,
        /** Each sample's decode time, in [timescale] ticks. */
        val decodeTimes: List<Long>,
        /** Each sample's composition offset, in ticks, from ctts; zeros where there's none. */
        val compositionOffsets: List<Long>,
        /** Each sample's size in bytes. */
        val sampleSizes: List<Long>,
        /** The edit list's entries: duration in movie ticks, then media time in track ticks. */
        val edits: List<Pair<Long, Long>>,
        /** The track's duration in [timescale] ticks, from mdhd. */
        val duration: Long,
    ) {
        /** How many samples it has. */
        val samples: Int
            get() = decodeTimes.size

        /** Each sample's presentation time in nanoseconds, in decode order, edits not applied. */
        val presentationNanos: List<Long>
            get() = decodeTimes.indices.map {
                (decodeTimes[it] + compositionOffsets[it]) * NANOS_PER_SECOND / timescale
            }
    }

    private fun track(trak: Box): Track {
        val tkhd = children(trak.body, trak.end).first { it.type == "tkhd" }
        val widthOffset = tkhd.end - 8
        val edts = children(trak.body, trak.end).firstOrNull { it.type == "edts" }
        val edits = edts?.let { e ->
            val elst = children(e.body, e.end).first { it.type == "elst" }
            val version = u8(elst.body)
            val count = u32(elst.body + 4).toInt()
            (0 until count).map {
                if (version == 1) {
                    val at = elst.body + 8 + it * 20
                    u64(at) to u64(at + 8)
                } else {
                    val at = elst.body + 8 + it * 12
                    u32(at) to bytes.getInt(at + 4).toLong()
                }
            }
        } ?: emptyList()
        val mdia = children(trak.body, trak.end).first { it.type == "mdia" }
        val mdhd = children(mdia.body, mdia.end).first { it.type == "mdhd" }
        val (timescale, duration) = if (u8(mdhd.body) == 1) {
            u32(mdhd.body + 20) to u64(mdhd.body + 24)
        } else {
            u32(mdhd.body + 12) to u32(mdhd.body + 16)
        }
        val hdlr = children(mdia.body, mdia.end).first { it.type == "hdlr" }
        val handler = type(hdlr.body + 4)
        val minf = children(mdia.body, mdia.end).first { it.type == "minf" }
        val stbl = children(minf.body, minf.end).first { it.type == "stbl" }
        val boxes = children(stbl.body, stbl.end).associateBy { it.type }
        val stsd = boxes.getValue("stsd")
        val codec = type(stsd.body + 8)
        val sampleEntries = mutableListOf<String>()
        var entry = stsd.body + 4
        repeat(u32(stsd.body).toInt()) {
            sampleEntries += type(entry + 4)
            entry += u32(entry).toInt()
        }

        val decodeTimes = mutableListOf<Long>()
        val stts = boxes.getValue("stts")
        var time = 0L
        for (i in 0 until u32(stts.body).toInt()) {
            val count = u32(stts.body + 4 + i * 8)
            val delta = u32(stts.body + 8 + i * 8)
            repeat(count.toInt()) {
                decodeTimes += time
                time += delta
            }
        }
        val offsets = MutableList(decodeTimes.size) { 0L }
        boxes["ctts"]?.let { ctts ->
            var sample = 0
            for (i in 0 until u32(ctts.body).toInt()) {
                val count = u32(ctts.body + 4 + i * 8)
                // Version 1 offsets are signed; version 0's are too, as muxers write them.
                val offset = bytes.getInt(ctts.body + 8 + i * 8).toLong()
                repeat(count.toInt()) { offsets[sample++] = offset }
            }
        }
        val stsz = boxes.getValue("stsz")
        val fixed = u32(stsz.body)
        val sizes = (0 until u32(stsz.body + 4).toInt()).map {
            if (fixed != 0L) fixed else u32(stsz.body + 8 + it * 4)
        }
        return Track(
            handler, codec, sampleEntries, u32(widthOffset).toInt() shr 16, u32(widthOffset + 4).toInt() shr 16,
            timescale, decodeTimes, offsets, sizes, edits, duration)
    }

    /** A box: its type and where its body starts and it ends. */
    private class Box(
        /** The four-character type. */
        val type: String,
        /** The first byte after its header; a full box's version comes first in it. */
        val body: Int,
        /** The byte after its last. */
        val end: Int,
    )

    /** The boxes between [from] and [to]. */
    private fun children(from: Int, to: Int): List<Box> {
        val boxes = mutableListOf<Box>()
        var at = from
        while (at + 8 <= to) {
            var size = u32(at)
            var header = 8
            if (size == 1L) {
                size = u64(at + 8)
                header = 16
            } else if (size == 0L) {
                size = (to - at).toLong()
            }
            val type = type(at + 4)
            // A full box's version and flags come before its fields; containers have neither.
            val body = at + header + if (type in FULL_BOXES) 4 else 0
            boxes += Box(type, if (type == "stsd") at + header + 4 else body, (at + size).toInt())
            at += size.toInt()
        }
        return boxes
    }

    private fun u8(at: Int): Int = bytes.get(at).toInt() and 0xFF

    private fun u32(at: Int): Long = bytes.getInt(at).toLong() and 0xFFFFFFFFL

    private fun u64(at: Int): Long = bytes.getLong(at)

    private fun type(at: Int): String = String(ByteArray(4) { bytes.get(at + it) }, Charsets.US_ASCII)

    private companion object {
        /**
         * The full boxes whose version and flags the reader skips. mvhd, mdhd and elst aren't
         * among them: their layout depends on the version, which is read; stsd is skipped apart.
         */
        val FULL_BOXES = setOf("tkhd", "hdlr", "stts", "ctts", "stsz")
    }
}
