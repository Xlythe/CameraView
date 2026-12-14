package com.xlythe.camera.compose.media

import com.xlythe.camera.compose.MediaOrientation
import kotlin.math.roundToInt

/** A region of a frame, in its pixels. */
internal data class CropRect(
    /** The left edge. */
    val left: Int,
    /** The top edge. */
    val top: Int,
    /** The width. */
    val width: Int,
    /** The height. */
    val height: Int,
) {
    init {
        require(left >= 0 && top >= 0 && width > 0 && height > 0) { "A crop is a region: $this" }
    }
}

/**
 * How a capture lies relative to the frames it's made from, as the preview shows them: the part
 * of each frame that's seen, the quarter turns that stand it upright, and whether it shows
 * mirrored once turned. A capture applies exactly what the preview applies, so a person who moves
 * to their left in the preview moves to their left in the picture or video too.
 */
internal data class CaptureGeometry(
    /** Degrees clockwise each frame turns to stand upright: 0, 90, 180 or 270. */
    val rotationDegrees: Int = 0,
    /** Whether the frame shows mirrored left to right after the turn. */
    val mirrored: Boolean = false,
    /** The part of each frame that's seen, or null for all of it. */
    val crop: CropRect? = null,
    /**
     * The most lines the capture keeps along its shorter side, shrinking to them and keeping its
     * shape, or null to keep the camera's.
     */
    val lines: Int? = null,
) {
    init {
        require(rotationDegrees in ROTATIONS) { "Frames turn in quarter turns: $rotationDegrees" }
        require(lines == null || lines > 0) { "A capture keeps some lines: $lines" }
    }

    /** The EXIF orientation that shows stored pixels as this geometry does. */
    val orientation: MediaOrientation
        get() = MediaOrientation.entries.first {
            it.rotationDegrees == rotationDegrees && it.isMirrored == mirrored
        }

    /**
     * How to turn and mirror the pixels themselves as this geometry does, as GStreamer's video
     * orientation method names it for videoflip's and d3d11convert's `video-direction`.
     */
    val direction: String
        get() = when (rotationDegrees) {
            0 -> if (mirrored) "horiz" else IDENTITY
            90 -> if (mirrored) "ul-lr" else "90r"
            180 -> if (mirrored) "vert" else "180"
            else -> if (mirrored) "ur-ll" else "90l"
        }

    /**
     * The region of a [width] x [height] frame that's kept: the crop, held inside the frame, and
     * with an even size and position where [even], as video encoders need for 4:2:0 chroma.
     */
    fun cropIn(width: Int, height: Int, even: Boolean): CropRect {
        val wanted = crop ?: CropRect(0, 0, width, height)
        var left = wanted.left.coerceIn(0, width - 1)
        var top = wanted.top.coerceIn(0, height - 1)
        var right = (wanted.left + wanted.width).coerceIn(left + 1, width)
        var bottom = (wanted.top + wanted.height).coerceIn(top + 1, height)
        if (even) {
            left -= left % 2
            top -= top % 2
            right -= (right - left) % 2
            bottom -= (bottom - top) % 2
            if (right == left) right = minOf(left + 2, width)
            if (bottom == top) bottom = minOf(top + 2, height)
        }
        return CropRect(left, top, right - left, bottom - top)
    }

    /** The size of [crop] once turned upright: its sides swap on a quarter turn. */
    fun uprightSize(crop: CropRect): Pair<Int, Int> = upright(crop.width to crop.height)

    /** [size] once turned upright: its sides swap on a quarter turn. */
    fun upright(size: Pair<Int, Int>): Pair<Int, Int> =
        if (rotationDegrees % 180 == 0) size else size.second to size.first

    /**
     * The size [crop] is shrunk to before it's turned: its own where its shorter side is within
     * [lines], and otherwise that side at [lines] and the other in proportion, both even where
     * [even].
     */
    fun scaledSize(crop: CropRect, even: Boolean): Pair<Int, Int> {
        val limit = lines ?: return crop.width to crop.height
        val shorter = minOf(crop.width, crop.height)
        if (shorter <= limit) return crop.width to crop.height
        val scale = limit.toDouble() / shorter
        fun side(length: Int): Int {
            val scaled = (length * scale).roundToInt()
            return if (even) maxOf(2, scaled - scaled % 2) else maxOf(1, scaled)
        }
        return side(crop.width) to side(crop.height)
    }

    /**
     * videoscale's part of a pipeline description, shrinking [crop] to [size], or nothing where
     * they're the same size. Its pixels stay square, as the camera's are.
     */
    fun videoscale(crop: CropRect, size: Pair<Int, Int>): String =
        if (size == crop.width to crop.height) {
            ""
        } else {
            " ! videoscale add-borders=false ! " +
                "video/x-raw,width=${size.first},height=${size.second},pixel-aspect-ratio=1/1"
        }

    /**
     * videocrop's arguments for keeping [crop] of a [width] x [height] frame, for a pipeline
     * description.
     */
    fun videocrop(crop: CropRect, width: Int, height: Int): String =
        "videocrop left=${crop.left} top=${crop.top} " +
            "right=${width - crop.left - crop.width} bottom=${height - crop.top - crop.height}"

    companion object {
        /** The video orientation method that leaves the pixels as they are. */
        const val IDENTITY = "identity"

        /** The turns a frame takes. */
        private val ROTATIONS = setOf(0, 90, 180, 270)
    }
}

/** What a raw video buffer's caps say about its frames. */
internal data class VideoFormat(
    /** GStreamer's name for the pixel format, such as BGRA or NV12. */
    val format: String,
    /** The width in pixels. */
    val width: Int,
    /** The height in pixels. */
    val height: Int,
    /** Frames a second, or null where the caps say the rate varies or don't say. */
    val framesPerSecond: Double?,
) {
    companion object {
        /** Reads [caps], GStreamer's string form, or null where it isn't raw video with a size. */
        fun parse(caps: String): VideoFormat? {
            if (!caps.startsWith("video/x-raw")) return null
            val width = INT_FIELD.format("width").toRegex().find(caps)?.groupValues?.get(1)
            val height = INT_FIELD.format("height").toRegex().find(caps)?.groupValues?.get(1)
            val format = FORMAT.find(caps)?.groupValues?.get(1)
            if (width == null || height == null || format == null) return null
            val rate = RATE.find(caps)?.let {
                val numerator = it.groupValues[1].toDouble()
                val denominator = it.groupValues[2].toDouble()
                if (numerator > 0 && denominator > 0) numerator / denominator else null
            }
            return VideoFormat(format, width.toInt(), height.toInt(), rate)
        }

        /** An int field, with its type as gst_caps_to_string writes it. */
        private const val INT_FIELD = "\\b%s=\\(int\\)(\\d+)"

        /** The pixel format. */
        private val FORMAT = Regex("\\bformat=\\(string\\)([A-Za-z0-9_]+)")

        /** The frame rate, a fraction. */
        private val RATE = Regex("\\bframerate=\\(fraction\\)(\\d+)/(\\d+)")
    }
}
