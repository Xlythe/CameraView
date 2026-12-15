package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import kotlin.math.roundToInt

/**
 * What an edit does to a picture's XMP and motion photo clip, as camera-view's editor does on
 * Android, so every platform's exports carry the same:
 *
 * - The clip is kept while it still matches the picture: a quarter turn turns it too, through
 *   its MP4's rotation, but a crop, a straightening, a perspective or a flip, which a clip can't
 *   follow, leaves it out. A clip whose rotation can't be changed is left out too.
 * - The XMP's copies of the orientation and size say what the edited picture is; a photo sphere's
 *   GPano fields follow a crop and go with any other change to the framing; and the extended XMP,
 *   which holds a depth map or another picture that no longer lines up, is left behind.
 */
internal object EditedExtras {
    /** One in the 16.16 fixed point of an MP4's matrix. */
    private const val ONE = 0x10000

    /**
     * How far the clip turns for [edits], clockwise in degrees, or -1 where it's left out: the
     * edits' own turn, as the clip already turns as the camera held it.
     */
    fun clipTurn(edits: PictureEdits): Int {
        if (edits.crop != null || edits.straightenDegrees != 0f || edits.perspective != null) return -1
        val net = EditGeometry.combine(MediaOrientation.NORMAL, edits)
        return if (net.isMirrored) -1 else net.rotationDegrees
    }

    /** [clip] as the picture edited by [edits] carries it, with where in it the still is, or null where it's left out. */
    fun keptClip(clip: PictureExtras.ClipPart?, edits: PictureEdits): Pair<ByteArray, Long>? {
        if (clip == null) return null
        val turn = clipTurn(edits)
        if (turn < 0) return null
        val turned = if (turn == 0) clip.mp4 else turned(clip.mp4, turn) ?: return null
        return turned to clip.presentationUs
    }

    /**
     * [mp4] turned a further [degrees] clockwise, through its video track's matrix, or null
     * where it has no video track or one that's mirrored, which a turn can't be added to.
     */
    fun turned(mp4: ByteArray, degrees: Int): ByteArray? {
        val matrix = videoMatrix(mp4) ?: return null
        val a = readInt(mp4, matrix)
        val b = readInt(mp4, matrix + 4)
        val c = readInt(mp4, matrix + 12)
        val d = readInt(mp4, matrix + 16)
        if (a.toLong() * d - b.toLong() * c < 0) return null
        val current = rotationOf(a, b)
        val out = mp4.copyOf()
        val abcd = rotationMatrix((current + degrees) % 360)
        writeInt(out, matrix, abcd[0])
        writeInt(out, matrix + 4, abcd[1])
        writeInt(out, matrix + 12, abcd[2])
        writeInt(out, matrix + 16, abcd[3])
        return out
    }

    /** How far [mp4]'s video turns clockwise, in degrees, or null where it has no video track. */
    fun rotationOf(mp4: ByteArray): Int? = videoMatrix(mp4)?.let { rotationOf(readInt(mp4, it), readInt(mp4, it + 4)) }

    /** The clockwise turn of an unmirrored matrix whose first row is [a] and [b]. */
    private fun rotationOf(a: Int, b: Int): Int = when {
        a > 0 -> 0
        a < 0 -> 180
        b > 0 -> 90
        else -> 270
    }

    /** The a, b, c and d of a matrix that turns a picture clockwise by a right angle. */
    private fun rotationMatrix(degrees: Int): IntArray = when (degrees) {
        90 -> intArrayOf(0, ONE, -ONE, 0)
        180 -> intArrayOf(-ONE, 0, 0, -ONE)
        270 -> intArrayOf(0, -ONE, ONE, 0)
        else -> intArrayOf(ONE, 0, 0, ONE)
    }

    /** Where the matrix of [mp4]'s first video track's header starts, or null. */
    private fun videoMatrix(mp4: ByteArray): Int? {
        val moov = boxes(mp4, 0, mp4.size).firstOrNull { it.type == "moov" } ?: return null
        for (trak in boxes(mp4, moov.body, moov.end).filter { it.type == "trak" }) {
            val children = boxes(mp4, trak.body, trak.end)
            val mdia = children.firstOrNull { it.type == "mdia" } ?: continue
            val hdlr = boxes(mp4, mdia.body, mdia.end).firstOrNull { it.type == "hdlr" } ?: continue
            // Version and flags, a reserved word, then the handler's type.
            if (hdlr.body + 12 > hdlr.end || mp4.copyOfRange(hdlr.body + 8, hdlr.body + 12).decodeToString() != "vide") continue
            val tkhd = children.firstOrNull { it.type == "tkhd" } ?: continue
            val matrix = tkhd.body + if (mp4[tkhd.body].toInt() == 1) 52 else 40
            return matrix.takeIf { it + 36 <= tkhd.end }
        }
        return null
    }

    /** An MP4 box: its type, where its contents start, and where it ends. */
    private class Box(
        /** The four-letter type. */
        val type: String,
        /** Where its contents start, after its header. */
        val body: Int,
        /** One past its end. */
        val end: Int,
    )

    /** The boxes from [start] to [end]. */
    private fun boxes(bytes: ByteArray, start: Int, end: Int): List<Box> {
        val boxes = ArrayList<Box>()
        var at = start
        while (at + 8 <= end) {
            var size = readInt(bytes, at).toLong() and 0xFFFFFFFFL
            var header = 8
            if (size == 1L) {
                if (at + 16 > end) break
                size = (readInt(bytes, at + 8).toLong() shl 32) or (readInt(bytes, at + 12).toLong() and 0xFFFFFFFFL)
                header = 16
            } else if (size == 0L) {
                size = (end - at).toLong()
            }
            if (size < header || at + size > end) break
            boxes += Box(bytes.copyOfRange(at + 4, at + 8).decodeToString(), at + header, (at + size).toInt())
            at += size.toInt()
        }
        return boxes
    }

    /** The big-endian 32-bit number at [at]. */
    private fun readInt(bytes: ByteArray, at: Int): Int =
        ((bytes[at].toInt() and 0xFF) shl 24) or ((bytes[at + 1].toInt() and 0xFF) shl 16) or
            ((bytes[at + 2].toInt() and 0xFF) shl 8) or (bytes[at + 3].toInt() and 0xFF)

    /** Writes [value] big-endian at [at]. */
    private fun writeInt(bytes: ByteArray, at: Int, value: Int) {
        bytes[at] = (value ushr 24).toByte()
        bytes[at + 1] = (value ushr 16).toByte()
        bytes[at + 2] = (value ushr 8).toByte()
        bytes[at + 3] = value.toByte()
    }

    /**
     * A copy of [xmp] for the picture edited by [edits] into [width] by [height] pixels from one
     * [uprightWidth] by [uprightHeight] upright: upright, its new size, its photo sphere fields
     * cropped or gone, and nothing that points to extended XMP.
     */
    fun editedXmp(xmp: XmpPacket, edits: PictureEdits, uprightWidth: Int, uprightHeight: Int, width: Int, height: Int): XmpPacket {
        val edited = xmp.copy()
        if (edited.get(XmpPacket.NS_TIFF, "Orientation") != null) edited.set(XmpPacket.NS_TIFF, "tiff", "Orientation", "1")
        if (edited.get(XmpPacket.NS_TIFF, "ImageWidth") != null) edited.set(XmpPacket.NS_TIFF, "tiff", "ImageWidth", width.toString())
        if (edited.get(XmpPacket.NS_TIFF, "ImageLength") != null) edited.set(XmpPacket.NS_TIFF, "tiff", "ImageLength", height.toString())
        if (edited.get(XmpPacket.NS_EXIF, "PixelXDimension") != null) edited.set(XmpPacket.NS_EXIF, "exif", "PixelXDimension", width.toString())
        if (edited.get(XmpPacket.NS_EXIF, "PixelYDimension") != null) edited.set(XmpPacket.NS_EXIF, "exif", "PixelYDimension", height.toString())
        edited.remove(XmpPacket.NS_XMP_NOTE, "HasExtendedXMP")
        edited.remove(XmpPacket.NS_GDEPTH)
        edited.remove(XmpPacket.NS_GIMAGE)
        if (edited.hasAny(XmpPacket.NS_GPANO)) editPanorama(edited, edits, uprightWidth, uprightHeight, width, height)
        return edited
    }

    /**
     * Crops a photo sphere's GPano fields with the picture, or takes them out for any other
     * change to its framing, after which the picture no longer sits on the sphere as they say.
     */
    private fun editPanorama(xmp: XmpPacket, edits: PictureEdits, uprightWidth: Int, uprightHeight: Int, width: Int, height: Int) {
        val net = EditGeometry.combine(MediaOrientation.NORMAL, edits)
        if (net != MediaOrientation.NORMAL || edits.straightenDegrees != 0f || edits.perspective != null) {
            xmp.remove(XmpPacket.NS_GPANO)
            return
        }
        fun value(name: String): Double? = xmp.get(XmpPacket.NS_GPANO, name)?.trim()?.toDoubleOrNull()?.takeIf { it > 0 }
        fun put(name: String, value: Double) = xmp.set(XmpPacket.NS_GPANO, "GPano", name, value.roundToInt().toString())
        val crop = edits.crop ?: Rect(0f, 0f, 1f, 1f)
        val imageWidth = value("CroppedAreaImageWidthPixels") ?: uprightWidth.toDouble()
        val imageHeight = value("CroppedAreaImageHeightPixels") ?: uprightHeight.toDouble()
        val fullWidth = value("FullPanoWidthPixels") ?: imageWidth
        val fullHeight = value("FullPanoHeightPixels") ?: imageHeight
        val left = value("CroppedAreaLeftPixels") ?: ((fullWidth - imageWidth) / 2)
        val top = value("CroppedAreaTopPixels") ?: ((fullHeight - imageHeight) / 2)
        // From the metadata's pixels to the edited picture's.
        val scaleX = width / (imageWidth * crop.width)
        val scaleY = height / (imageHeight * crop.height)
        put("FullPanoWidthPixels", fullWidth * scaleX)
        put("FullPanoHeightPixels", fullHeight * scaleY)
        put("CroppedAreaLeftPixels", (left + crop.left * imageWidth) * scaleX)
        put("CroppedAreaTopPixels", (top + crop.top * imageHeight) * scaleY)
        put("CroppedAreaImageWidthPixels", width.toDouble())
        put("CroppedAreaImageHeightPixels", height.toDouble())
        val validNames = listOf("LargestValidInteriorRectLeft", "LargestValidInteriorRectTop", "LargestValidInteriorRectWidth", "LargestValidInteriorRectHeight")
        val valid = validNames.map { xmp.get(XmpPacket.NS_GPANO, it)?.trim()?.toDoubleOrNull() }
        if (valid.all { it != null }) {
            // The rectangle is in the stored picture's pixels, so it's cropped with it.
            val (vl, vt, vw, vh) = valid.map { it!! }
            val keptLeft = crop.left * imageWidth
            val keptTop = crop.top * imageHeight
            val l = maxOf(vl, keptLeft)
            val t = maxOf(vt, keptTop)
            val r = minOf(vl + vw, crop.right * imageWidth)
            val b = minOf(vt + vh, crop.bottom * imageHeight)
            if (r > l && b > t) {
                put("LargestValidInteriorRectLeft", (l - keptLeft) * scaleX)
                put("LargestValidInteriorRectTop", (t - keptTop) * scaleY)
                put("LargestValidInteriorRectWidth", (r - l) * scaleX)
                put("LargestValidInteriorRectHeight", (b - t) * scaleY)
            } else {
                validNames.forEach { xmp.remove(XmpPacket.NS_GPANO, it) }
            }
        }
    }
}
