package com.xlythe.camera.compose

import okio.Buffer
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * What a picture carries beyond its pixels and EXIF, which an edit has to carry too: its XMP
 * packet, an HDR gain map, and a motion photo's clip.
 *
 * - The gain map is a second JPEG after the first, as Ultra HDR, ISO 21496-1 and Apple's HDR
 *   pictures store it, which the MPF segment locates. Its own metadata segments say how to apply
 *   it, and an edit leaves them as they are: it moves the gain map's pixels, not their meaning.
 * - The clip is an MP4 after everything else: where Google's motion photo XMP says, where an older
 *   micro video's offset says, or in the trailer Samsung's cameras write.
 *
 * Reading never throws: a part that can't be read is left out, as if it weren't there.
 */
internal class PictureExtras(
    /** The primary picture's XMP packet, or null. */
    val xmp: XmpPacket?,
    /** The gain map, or null. */
    val gainMap: GainMapPart?,
    /** The motion photo's clip, or null. */
    val clip: ClipPart?,
) {
    /** A gain map as a JPEG holds it. */
    class GainMapPart(
        /** The gain map's own JPEG, its metadata segments included. */
        val jpeg: ByteArray,
        /** The gain map JPEG's XMP and ISO 21496-1 segments, whole, to put on a new gain map. */
        val segments: List<ByteArray>,
        /** The primary picture's ISO 21496-1 segment, whole, which says the file has a gain map, or null. */
        val primaryIso: ByteArray?,
        /** The gain map's value, for each of red, green and blue, that leaves a pixel's brightness alone. */
        val neutral: IntArray,
        /** Whether the gain map's own XMP describes it, as Ultra HDR does, beside or instead of ISO 21496-1. */
        val ultraHdr: Boolean,
    )

    /** A motion photo's clip. */
    class ClipPart(
        /** The MP4. */
        val mp4: ByteArray,
        /** Where in the clip the still was taken, in microseconds, or -1 where unknown. */
        val presentationUs: Long,
        /** Where the clip, and anything that wraps it, starts in the file: where to cut it off. */
        val cutAt: Int,
    )

    companion object {
        /** The JPEG marker of an APP1 segment, where EXIF and XMP go. */
        private const val APP1 = 0xE1

        /** The JPEG marker of an APP2 segment, where MPF and ISO 21496-1 go. */
        private const val APP2 = 0xE2

        /** What an XMP segment starts with. */
        private val XMP_ID = "http://ns.adobe.com/xap/1.0/\u0000".encodeToByteArray()

        /** What an MPF segment starts with. */
        private val MPF_ID = byteArrayOf('M'.code.toByte(), 'P'.code.toByte(), 'F'.code.toByte(), 0)

        /** What an ISO 21496-1 segment starts with. */
        private val ISO_ID = "urn:iso:std:iso:ts:21496:-1\u0000".encodeToByteArray()

        /** The most an XMP packet can take in one JPEG segment. */
        private const val MAX_XMP_BYTES = 0xFFFF - 2 - 29

        /** The record name Samsung puts in front of a motion photo's clip in its trailer. */
        private const val SAMSUNG_CLIP_NAME = "MotionPhoto_Data"

        /** The bytes of a Samsung trailer record before its name: its type, and its name's length. */
        private const val SAMSUNG_RECORD_HEADER = 8

        /** The MPF attribute of the primary picture: a baseline MP primary image. */
        private const val MPF_PRIMARY = 0x00030000

        /** The size of the box header a HEIF motion photo wraps its clip in. */
        const val HEIF_CLIP_PADDING = 8

        /** The motion photo and micro video fields of Google's camera namespace. */
        private val MOTION_FIELDS = listOf(
            "MotionPhoto", "MotionPhotoVersion", "MotionPhotoPresentationTimestampUs",
            "MicroVideo", "MicroVideoVersion", "MicroVideoOffset", "MicroVideoPresentationTimestampUs",
        )

        /** What a JPEG holds beyond its picture and EXIF; nothing for anything else. */
        fun read(picture: ByteArray): PictureExtras {
            if (!ExifBlock.isJpeg(picture)) return PictureExtras(null, null, null)
            val segments = segments(picture)
            val xmp = runCatching { xmpIn(picture, segments) }.getOrNull()
            val gainMap = runCatching { gainMapIn(picture, segments, xmp) }.getOrNull()
            val clip = runCatching { clipIn(picture, xmp) }.getOrNull()
            return PictureExtras(xmp, gainMap, clip)
        }

        /**
         * A motion photo's clip in [picture], a JPEG or a HEIF, whose XMP is [xmp]; null where it
         * has none.
         */
        fun clipIn(picture: ByteArray, xmp: XmpPacket?): ClipPart? {
            runCatching { samsungClip(picture) }.getOrNull()?.let { return it }
            if (xmp == null) return null
            val items = xmp.directory()
            val presentation = (xmp.get(XmpPacket.NS_CAMERA, "MotionPhotoPresentationTimestampUs")
                ?: xmp.get(XmpPacket.NS_CAMERA, "MicroVideoPresentationTimestampUs"))?.trim()?.toLongOrNull() ?: -1L
            val video = items.lastOrNull()?.takeIf { isClip(it) }
            if (video != null) {
                val length = video["Length"]?.trim()?.toLongOrNull() ?: return null
                val padding = video["Padding"]?.trim()?.toLongOrNull() ?: 0L
                if (length <= 0 || padding < 0 || length + padding > picture.size) return null
                return clipFrom(picture, picture.size - length.toInt(), padding.toInt(), presentation)
            }
            if (xmp.get(XmpPacket.NS_CAMERA, "MicroVideo")?.trim() == "1") {
                val offset = xmp.get(XmpPacket.NS_CAMERA, "MicroVideoOffset")?.trim()?.toLongOrNull() ?: return null
                if (offset <= 0 || offset > picture.size) return null
                return clipFrom(picture, picture.size - offset.toInt(), 0, presentation)
            }
            return null
        }

        /**
         * The clip at [start] of [picture], after [padding] bytes that wrap it, to the end or to
         * a Samsung trailer's directory after it; with the record in front of it, where Samsung
         * wrote one, cut off with it. Null where no MP4 starts there.
         */
        private fun clipFrom(picture: ByteArray, start: Int, padding: Int, presentation: Long): ClipPart? {
            if (!isMp4At(picture, start)) return null
            val end = samsungDirectory(picture)?.takeIf { it > start } ?: picture.size
            val name = SAMSUNG_CLIP_NAME.encodeToByteArray()
            val record = start - name.size - SAMSUNG_RECORD_HEADER
            val named = record >= 0 && picture.copyOfRange(start - name.size, start).contentEquals(name)
            return ClipPart(picture.copyOfRange(start, end), presentation, if (named) record else start - padding)
        }

        /** Where the directory of the trailer Samsung's cameras append starts, or null where there's none. */
        private fun samsungDirectory(picture: ByteArray): Int? {
            val length = picture.size
            if (length < 16 || picture.copyOfRange(length - 4, length).decodeToString() != "SEFT") return null
            val directory = length - 8 - le32(picture, length - 8)
            if (directory < 0 || picture.copyOfRange(directory.toInt(), directory.toInt() + 4).decodeToString() != "SEFH") return null
            return directory.toInt()
        }

        /**
         * A JPEG of [primary], a JPEG with its EXIF and nothing else of this, its XMP [xmp] and
         * after it the gain map [gainMap], given its original's metadata segments, and the clip
         * [clip], with where in it the still is in microseconds. The XMP is changed to say what
         * follows the picture: a gain map or a clip left out leaves nothing behind that claims it.
         */
        fun writeJpeg(
            primary: ByteArray,
            xmp: XmpPacket?,
            gainMap: Pair<ByteArray, GainMapPart>?,
            clip: Pair<ByteArray, Long>?,
        ): ByteArray {
            val gainMapJpeg = gainMap?.let { (jpeg, part) ->
                val bare = without(jpeg) { it.isA(jpeg, APP1, XMP_ID) || it.isA(jpeg, APP2, ISO_ID) }
                insertAfterLeading(bare, part.segments)
            }
            return assemble(
                primary = primary,
                xmp = describe(xmp, gainMapJpeg?.size, gainMap?.second?.ultraHdr == true, clip, MimeType.JPEG, 0),
                primaryIso = gainMap?.second?.primaryIso,
                gainMap = gainMapJpeg,
                clip = clip?.first,
            )
        }

        /**
         * [jpeg] with [xmp] described for [clip] as its XMP and [clip] in place of the clip it
         * had, its picture and gain map as they are: for a JPEG another encoder wrote, or one
         * whose orientation alone changed.
         */
        fun withClip(jpeg: ByteArray, xmp: XmpPacket?, clip: Pair<ByteArray, Long>?): ByteArray {
            val extras = read(jpeg)
            val end = endOfJpeg(jpeg, 0) ?: (extras.clip?.cutAt ?: jpeg.size)
            val gainMap = extras.gainMap
            return assemble(
                primary = jpeg.copyOfRange(0, end),
                xmp = describe(xmp, gainMap?.jpeg?.size, gainMap?.ultraHdr == true, clip, MimeType.JPEG, 0),
                primaryIso = gainMap?.primaryIso,
                gainMap = gainMap?.jpeg,
                clip = clip?.first,
            )
        }

        /**
         * [xmp] for a HEIF that carries [clip], with where in it the still is, or no clip, as
         * bytes; null where there's nothing to say.
         */
        fun heifXmp(xmp: XmpPacket?, clip: Pair<ByteArray, Long>?): ByteArray? =
            describe(xmp, null, false, clip, MimeType.HEIC, HEIF_CLIP_PADDING)

        /** [heif] with [clip] after it, in the box a HEIF motion photo wraps it in. */
        fun withHeifClip(heif: ByteArray, clip: ByteArray): ByteArray {
            val out = Buffer()
            out.write(heif)
            out.writeInt(clip.size + HEIF_CLIP_PADDING)
            out.writeUtf8("mpvd")
            out.write(clip)
            return out.readByteArray()
        }

        /** Whether a container directory item is a motion photo's clip. */
        private fun isClip(item: Map<String, String>): Boolean =
            item["Semantic"].equals("MotionPhoto", ignoreCase = true) || item["Mime"]?.startsWith("video/") == true

        /** The XMP segment's packet in [jpeg], or null. */
        private fun xmpIn(jpeg: ByteArray, segments: List<Segment>): XmpPacket? =
            segments.firstOrNull { it.isA(jpeg, APP1, XMP_ID) }
                ?.let { XmpPacket.parse(jpeg.copyOfRange(it.payload + XMP_ID.size, it.end)) }

        /**
         * [primary] with [xmp] and [primaryIso] after its leading segments in place of its own
         * XMP, MPF and ISO 21496-1 segments, an MPF segment pointing to [gainMap] where there is
         * one, then [gainMap] and [clip].
         */
        private fun assemble(primary: ByteArray, xmp: ByteArray?, primaryIso: ByteArray?, gainMap: ByteArray?, clip: ByteArray?): ByteArray {
            val bare = without(primary) { it.isA(primary, APP1, XMP_ID) || it.isA(primary, APP2, MPF_ID) || it.isA(primary, APP2, ISO_ID) }
            val extra = ArrayList<ByteArray>()
            xmp?.let { extra += segment(APP1, XMP_ID + it) }
            if (gainMap != null) primaryIso?.let { extra += it }
            val out = Buffer()
            if (gainMap == null) {
                out.write(insertAfterLeading(bare, extra))
            } else {
                // MPF counts from its own TIFF header, so the gain map's offset is the rest of the
                // primary picture; the placeholder is the size of the real segment.
                val sized = insertAfterLeading(bare, extra + listOf(mpfSegment(0, 0, 0)))
                val mpf = segments(sized).last { it.isA(sized, APP2, MPF_ID) }.payload + MPF_ID.size
                out.write(insertAfterLeading(bare, extra + listOf(mpfSegment(sized.size, gainMap.size, sized.size - mpf))))
                out.write(gainMap)
            }
            clip?.let { out.write(it) }
            return out.readByteArray()
        }

        /**
         * [xmp], changed to say what follows the picture, as bytes. The container directory keeps
         * what it listed but a clip, with the gain map's new length of [gainMapLength], or without
         * it where there's none; the clip, if there's one, is listed last and the motion photo
         * fields say it's there. Null where there's no XMP and nothing to say.
         */
        private fun describe(
            xmp: XmpPacket?,
            gainMapLength: Int?,
            ultraHdr: Boolean,
            clip: Pair<ByteArray, Long>?,
            primaryMime: MimeType,
            clipPadding: Int,
        ): ByteArray? {
            if (xmp == null && clip == null) return null
            val packet = xmp?.copy() ?: XmpPacket.empty()
            for (name in MOTION_FIELDS) packet.remove(XmpPacket.NS_CAMERA, name)
            val items = packet.directory().filterNot(::isClip).mapNotNull { item ->
                if (!item["Semantic"].equals("GainMap", ignoreCase = true)) item
                else gainMapLength?.let { LinkedHashMap(item).apply { put("Length", it.toString()) } }
            }.toMutableList()
            // A gain map's XMP on the primary only says the gain map follows, as Ultra HDR has it.
            if (gainMapLength == null || !ultraHdr) packet.remove(XmpPacket.NS_HDR_GAIN_MAP)
            if (gainMapLength == null) packet.remove(XmpPacket.NS_APPLE_GAIN_MAP)
            if (clip != null) {
                packet.set(XmpPacket.NS_CAMERA, "GCamera", "MotionPhoto", "1")
                packet.set(XmpPacket.NS_CAMERA, "GCamera", "MotionPhotoVersion", "1")
                if (clip.second >= 0) {
                    packet.set(XmpPacket.NS_CAMERA, "GCamera", "MotionPhotoPresentationTimestampUs", clip.second.toString())
                }
                if (items.firstOrNull()?.get("Semantic") != "Primary") {
                    items.add(0, linkedMapOf("Mime" to primaryMime.value, "Semantic" to "Primary", "Length" to "0", "Padding" to "0"))
                }
                items += linkedMapOf("Mime" to "video/mp4", "Semantic" to "MotionPhoto", "Length" to clip.first.size.toString(), "Padding" to clipPadding.toString())
            }
            // A directory that lists nothing after the primary picture says nothing.
            packet.setDirectory(if (items.size > 1) items else emptyList())
            val bytes = packet.toBytes()
            require(bytes.size <= MAX_XMP_BYTES) { "The XMP is too large for a JPEG segment" }
            return bytes
        }

        /** The gain map [picture]'s MPF segment points to, with what says how to apply it. */
        private fun gainMapIn(picture: ByteArray, segments: List<Segment>, xmp: XmpPacket?): GainMapPart? {
            val mpf = segments.firstOrNull { it.isA(picture, APP2, MPF_ID) } ?: return null
            val tiff = mpf.payload + MPF_ID.size
            val primaryIso = segments.firstOrNull { it.isA(picture, APP2, ISO_ID) }
            val primarySaysSo = primaryIso != null || (xmp != null && namesGainMap(xmp))
            for ((offset, size) in mpfEntries(picture.copyOfRange(tiff, mpf.end)).drop(1)) {
                val start = tiff + offset
                if (offset <= 0 || start + 3 > picture.size) continue
                if (picture[start] != (-1).toByte() || picture[start + 1] != 0xD8.toByte()) continue
                val end = if (size > 0 && start + size <= picture.size) start + size else endOfJpeg(picture, start) ?: continue
                val jpeg = picture.copyOfRange(start, end)
                val metadata = segments(jpeg).filter { it.isA(jpeg, APP1, XMP_ID) || it.isA(jpeg, APP2, ISO_ID) }
                // A second picture with no gain map metadata, where the primary claims none, is something else.
                if (metadata.isEmpty() && !primarySaysSo) continue
                val ownXmp = metadata.firstOrNull { it.isA(jpeg, APP1, XMP_ID) }
                    ?.let { XmpPacket.parse(jpeg.copyOfRange(it.payload + XMP_ID.size, it.end)) }
                return GainMapPart(
                    jpeg = jpeg,
                    segments = metadata.map { jpeg.copyOfRange(it.start, it.end) },
                    primaryIso = primaryIso?.let { picture.copyOfRange(it.start, it.end) },
                    neutral = neutralOf(jpeg, metadata, ownXmp),
                    ultraHdr = ownXmp?.get(XmpPacket.NS_HDR_GAIN_MAP, "Version") != null,
                )
            }
            return null
        }

        /** Whether a primary picture's XMP says it has a gain map. */
        private fun namesGainMap(xmp: XmpPacket): Boolean =
            xmp.get(XmpPacket.NS_HDR_GAIN_MAP, "Version") != null || xmp.hasAny(XmpPacket.NS_APPLE_GAIN_MAP) ||
                xmp.directory().any { it["Semantic"].equals("GainMap", ignoreCase = true) }

        /**
         * The gain map value, for each of three channels, that leaves brightness alone, from the
         * gain map's own XMP, or its ISO 21496-1 segment; zero where neither says, as for Apple's
         * gain maps, whose zero is no gain.
         */
        private fun neutralOf(jpeg: ByteArray, metadata: List<Segment>, xmp: XmpPacket?): IntArray {
            if (xmp != null) {
                val min = xmp.values(XmpPacket.NS_HDR_GAIN_MAP, "GainMapMin").mapNotNull { it.trim().toDoubleOrNull() }
                val max = xmp.values(XmpPacket.NS_HDR_GAIN_MAP, "GainMapMax").mapNotNull { it.trim().toDoubleOrNull() }
                val gamma = xmp.values(XmpPacket.NS_HDR_GAIN_MAP, "Gamma").mapNotNull { it.trim().toDoubleOrNull() }
                if (max.isNotEmpty()) {
                    // Ultra HDR leaves out a least gain of 0 and a gamma of 1.
                    return IntArray(3) { c -> neutralOf(min.channel(c, 0.0), max.channel(c, 0.0), gamma.channel(c, 1.0)) }
                }
            }
            for (segment in metadata) {
                if (segment.isA(jpeg, APP2, ISO_ID)) {
                    isoNeutral(jpeg.copyOfRange(segment.payload + ISO_ID.size, segment.end))?.let { return it }
                }
            }
            return IntArray(3)
        }

        /**
         * The neutral value for one channel whose least and greatest gains are [minLog2] and
         * [maxLog2], as powers of two: a gain of one, placed between them and raised to [gamma],
         * as a byte; zero where the range is empty.
         */
        fun neutralOf(minLog2: Double, maxLog2: Double, gamma: Double): Int {
            if (!(maxLog2 > minLog2) || !(gamma > 0)) return 0
            val position = (-minLog2 / (maxLog2 - minLog2)).coerceIn(0.0, 1.0)
            return (position.pow(gamma) * 255).roundToInt()
        }

        /**
         * The neutral values an ISO 21496-1 gain map's metadata gives: its versions, a flags byte,
         * the headrooms, then for each channel its least and greatest log2 gains, gamma and
         * offsets, as fractions over a common denominator or each over its own.
         */
        private fun isoNeutral(payload: ByteArray): IntArray? {
            if (payload.size < 5) return null
            var at = 4
            val flags = payload[at++].toInt() and 0xFF
            val channels = if (flags and 0x80 != 0) 3 else 1
            val common = flags and 0x08 != 0
            fun u32(): Long {
                require(at + 4 <= payload.size)
                var v = 0L
                repeat(4) { v = (v shl 8) or (payload[at++].toLong() and 0xFF) }
                return v
            }
            fun s32(): Long = u32().toInt().toLong()
            fun over(numerator: Long, denominator: Long): Double {
                require(denominator > 0)
                return numerator.toDouble() / denominator
            }
            return runCatching {
                val values = Array(channels) { DoubleArray(3) }
                if (common) {
                    val denominator = u32()
                    u32()
                    u32()
                    for (c in 0 until channels) {
                        values[c][0] = over(s32(), denominator)
                        values[c][1] = over(s32(), denominator)
                        values[c][2] = over(u32(), denominator)
                        s32()
                        s32()
                    }
                } else {
                    repeat(4) { u32() }
                    for (c in 0 until channels) {
                        values[c][0] = over(s32(), u32())
                        values[c][1] = over(s32(), u32())
                        values[c][2] = over(u32(), u32())
                        repeat(4) { u32() }
                    }
                }
                IntArray(3) { c -> values[minOf(c, channels - 1)].let { neutralOf(it[0], it[1], it[2]) } }
            }.getOrNull()
        }

        /** Channel [c] of a per-channel list, one value standing for all three, or [missing]. */
        private fun List<Double>.channel(c: Int, missing: Double): Double = if (isEmpty()) missing else this[minOf(c, size - 1)]

        /**
         * The clip in the trailer Samsung's cameras append: records, then a directory saying where
         * each is, then the directory's length and "SEFT".
         */
        private fun samsungClip(picture: ByteArray): ClipPart? {
            val length = picture.size
            val directory = samsungDirectory(picture)?.toLong() ?: return null
            if (directory + 12 > length) return null
            val count = le32(picture, directory.toInt() + 8)
            var firstRecord = directory
            var found: Pair<Long, Long>? = null
            for (i in 0 until count.toInt().coerceAtMost(1024)) {
                val entry = directory.toInt() + 12 + i * 12
                if (entry + 12 > length) break
                val record = directory - le32(picture, entry + 4)
                val size = le32(picture, entry + 8)
                if (record < 0 || size < 8 || record + size > directory) continue
                firstRecord = minOf(firstRecord, record)
                val nameLength = le32(picture, record.toInt() + 4)
                if (nameLength > 64 || 8 + nameLength > size) continue
                val name = picture.copyOfRange(record.toInt() + 8, (record + 8 + nameLength).toInt()).decodeToString()
                if (name == SAMSUNG_CLIP_NAME) found = (record + 8 + nameLength) to (size - 8 - nameLength)
            }
            val (start, size) = found ?: return null
            if (!isMp4At(picture, start.toInt())) return null
            return ClipPart(picture.copyOfRange(start.toInt(), (start + size).toInt()), -1, firstRecord.toInt())
        }

        /** Whether an MP4's first box, `ftyp`, starts at [at]. */
        private fun isMp4At(bytes: ByteArray, at: Int): Boolean =
            at >= 0 && at + 8 <= bytes.size && bytes.copyOfRange(at + 4, at + 8).decodeToString() == "ftyp"

        /** A little-endian unsigned 32-bit number. */
        private fun le32(bytes: ByteArray, at: Int): Long =
            (0 until 4).fold(0L) { value, i -> value or ((bytes[at + i].toLong() and 0xFF) shl (8 * i)) }

        /** A big- or little-endian unsigned number of [size] bytes. */
        private fun number(bytes: ByteArray, at: Int, size: Int, little: Boolean): Long =
            (0 until size).fold(0L) { value, i -> (value shl 8) or (bytes[at + if (little) size - 1 - i else i].toLong() and 0xFF) }

        /** The offset, from its TIFF header, and size of each picture MPF lists. */
        private fun mpfEntries(tiff: ByteArray): List<Pair<Int, Int>> {
            if (tiff.size < 8) return emptyList()
            val little = tiff[0] == 'I'.code.toByte()
            val ifd = number(tiff, 4, 4, little).toInt()
            if (ifd < 8 || ifd + 2 > tiff.size) return emptyList()
            val count = number(tiff, ifd, 2, little).toInt()
            for (i in 0 until count) {
                val entry = ifd + 2 + i * 12
                if (entry + 12 > tiff.size) break
                if (number(tiff, entry, 2, little).toInt() != 0xB002) continue
                val size = number(tiff, entry + 4, 4, little).toInt()
                val at = number(tiff, entry + 8, 4, little).toInt()
                return (0 until size / 16).mapNotNull { image ->
                    val e = at + image * 16
                    if (e < 0 || e + 16 > tiff.size) null
                    else number(tiff, e + 8, 4, little).toInt() to number(tiff, e + 4, 4, little).toInt()
                }
            }
            return emptyList()
        }

        /**
         * An MPF segment listing a primary picture of [primary] bytes and a gain map of [gainMap]
         * bytes at [offset] from its TIFF header: a version, the count of pictures, and an entry
         * for each, as Ultra HDR writes it.
         */
        private fun mpfSegment(primary: Int, gainMap: Int, offset: Int): ByteArray {
            val out = Buffer()
            out.write(MPF_ID)
            out.write(byteArrayOf('M'.code.toByte(), 'M'.code.toByte(), 0, 42))
            out.writeInt(8)
            out.writeShort(3)
            out.writeShort(0xB000); out.writeShort(7); out.writeInt(4); out.writeUtf8("0100")
            out.writeShort(0xB001); out.writeShort(4); out.writeInt(1); out.writeInt(2)
            out.writeShort(0xB002); out.writeShort(7); out.writeInt(32); out.writeInt(8 + 2 + 3 * 12 + 4)
            out.writeInt(0)
            out.writeInt(MPF_PRIMARY); out.writeInt(primary); out.writeInt(0); out.writeInt(0)
            out.writeInt(0); out.writeInt(gainMap); out.writeInt(offset); out.writeInt(0)
            return segment(APP2, out.readByteArray())
        }

        /** A JPEG segment of [marker] holding [payload]. */
        private fun segment(marker: Int, payload: ByteArray): ByteArray {
            val length = payload.size + 2
            require(length <= 0xFFFF) { "A JPEG segment holds at most 64 KiB" }
            return byteArrayOf(-1, marker.toByte(), (length shr 8).toByte(), length.toByte()) + payload
        }

        /** [jpeg] with [extra] after its leading JFIF APP0 and EXIF segments, ahead of the rest. */
        private fun insertAfterLeading(jpeg: ByteArray, extra: List<ByteArray>): ByteArray {
            if (extra.isEmpty()) return jpeg
            var at = 2
            for (segment in segments(jpeg)) {
                val leading = segment.marker == 0xE0 || segment.isA(jpeg, APP1, ExifBlock.EXIF_PREFIX)
                if (!leading || segment.start != at) break
                at = segment.end
            }
            val out = Buffer()
            out.write(jpeg, 0, at)
            extra.forEach { out.write(it) }
            out.write(jpeg, at, jpeg.size - at)
            return out.readByteArray()
        }

        /** [jpeg] without the segments [drop] picks. */
        private fun without(jpeg: ByteArray, drop: (Segment) -> Boolean): ByteArray {
            val dropped = segments(jpeg).filter(drop)
            if (dropped.isEmpty()) return jpeg
            val out = Buffer()
            var at = 0
            for (segment in dropped) {
                out.write(jpeg, at, segment.start - at)
                at = segment.end
            }
            out.write(jpeg, at, jpeg.size - at)
            return out.readByteArray()
        }

        /** Where the JPEG starting at [start] ends, after its EOI, found by reading past its scans. */
        private fun endOfJpeg(bytes: ByteArray, start: Int): Int? {
            var at = start + 2
            while (at + 2 <= bytes.size) {
                if (bytes[at] != (-1).toByte()) return null
                val marker = bytes[at + 1].toInt() and 0xFF
                when {
                    marker == 0xD9 -> return at + 2
                    marker == 0xFF -> at++
                    marker == 0x01 || marker in 0xD0..0xD7 -> at += 2
                    else -> {
                        if (at + 4 > bytes.size) return null
                        at += 2 + (((bytes[at + 2].toInt() and 0xFF) shl 8) or (bytes[at + 3].toInt() and 0xFF))
                        if (marker == 0xDA) {
                            // Entropy-coded data, up to a marker that isn't a stuffed zero or a restart.
                            while (at + 1 < bytes.size) {
                                if (bytes[at] == (-1).toByte()) {
                                    val next = bytes[at + 1].toInt() and 0xFF
                                    if (next != 0 && next !in 0xD0..0xD7) break
                                }
                                at++
                            }
                        }
                    }
                }
            }
            return null
        }

        /** A JPEG's segments before its first scan. */
        private fun segments(jpeg: ByteArray): List<Segment> {
            val segments = ArrayList<Segment>()
            var at = 2
            while (at + 4 <= jpeg.size) {
                if (jpeg[at] != (-1).toByte()) break
                val marker = jpeg[at + 1].toInt() and 0xFF
                if (marker == 0xDA || marker == 0xD9) break
                if (marker == 0x01 || marker in 0xD0..0xD7) {
                    at += 2
                    continue
                }
                val length = ((jpeg[at + 2].toInt() and 0xFF) shl 8) or (jpeg[at + 3].toInt() and 0xFF)
                if (length < 2 || at + 2 + length > jpeg.size) break
                segments += Segment(marker, at, at + 2 + length)
                at += 2 + length
            }
            return segments
        }
    }

    /** A JPEG segment: its marker, and where it starts, at its 0xFF, and ends. */
    private class Segment(
        /** The marker, without its 0xFF. */
        val marker: Int,
        /** Where its 0xFF is. */
        val start: Int,
        /** One past its end. */
        val end: Int,
    ) {
        /** Where its payload starts, after the marker and length. */
        val payload: Int get() = start + 4

        /** Whether it's a [marker] segment whose payload starts with [id]. */
        fun isA(jpeg: ByteArray, marker: Int, id: ByteArray): Boolean =
            this.marker == marker && end - payload >= id.size && jpeg.copyOfRange(payload, payload + id.size).contentEquals(id)
    }
}
