package com.xlythe.camera.compose.photo

import com.xlythe.camera.compose.MediaOrientation
import com.xlythe.camera.compose.PhotoMode
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A picture's pixels, packed ARGB, row by row, as it was stored. */
internal class ArgbPicture(
    /** Its width in pixels. */
    val width: Int,
    /** Its height in pixels. */
    val height: Int,
    /** Its pixels, [width] to a row. */
    val pixels: IntArray,
) {
    init {
        require(width > 0 && height > 0 && pixels.size >= width * height) {
            "A ${width}x$height picture needs that many pixels"
        }
    }

    /** A rectangle of the pixels, [w] to a row. */
    fun region(left: Int, top: Int, w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        for (row in 0 until h) pixels.copyInto(out, row * w, (top + row) * width + left, (top + row) * width + left + w)
        return out
    }
}

/** The eyes of a face found in an upright picture, in its pixels. */
internal class Eyes(
    /** The point between the eyes, across. */
    val x: Float,
    /** The point between the eyes, down. */
    val y: Float,
    /** The distance between the eyes. */
    val distance: Float,
)

/** Finds faces in an upright picture, for face retouch and auto. Any thread. */
internal fun interface FaceFinder {
    /** The faces in [upright], by their eyes, in its pixels. */
    suspend fun find(upright: ArgbPicture): List<Eyes>
}

/**
 * Finds the subject of an upright picture, for background blur. Any thread.
 */
internal fun interface SubjectFinder {
    /**
     * How sure it is that each pixel of [upright] is the subject, from 0 to 1, as a grid in its
     * shape, or null where it found nothing.
     */
    suspend fun segment(upright: ArgbPicture): Matte?
}

/** A segmenter's confidence over an upright picture, [width] by [height], row by row. */
internal class Matte(
    /** Its width. */
    val width: Int,
    /** Its height. */
    val height: Int,
    /** From 0 for background to 1 for the subject, row by row. */
    val confidence: FloatArray,
)

/** A burst merged into one picture, as [PhotoModeProcessor.merge] makes it. */
internal class MergedPicture(
    /** The merged pixels, in the frames' own orientation. */
    val picture: ArgbPicture,
    /** The frame the others were lined up on, whose metadata the picture takes. */
    val reference: Int,
    /** The look the picture took: auto's choice, or the mode's own; null for none. */
    val look: PhotoMode?,
)

/**
 * The library's own processing for each photo mode, a port of camera-view's, so a mode's
 * pictures come out the same on every platform: night, HDR and auto take a short burst, lined up
 * and averaged by [StackedFrames], which cuts the noise, and then brightened or evened out by
 * [ToneMapping]; auto picks between the two by the scene, and retouches the faces of a portrait.
 * Face retouch smooths the skin of the faces in one picture with [SkinSmoothing], and background
 * blur blurs one picture behind the subject with [StillBlur].
 *
 * @param faces finds faces, or null where nothing can, so retouching leaves pictures as they are
 * @param subjects finds the subject, or null where nothing can
 */
internal class PhotoModeProcessor(
    /** Finds faces, for face retouch and auto. */
    private val faces: FaceFinder?,
    /** Finds the subject, for background blur. */
    private val subjects: SubjectFinder?,
) {
    /**
     * Merges a burst into one picture, in [mode]'s way.
     *
     * @param frames the burst's pictures, of one size and [orientation]
     * @return the merged picture, or null where no frame could be used
     */
    suspend fun merge(frames: List<ArgbPicture>, mode: PhotoMode, orientation: MediaOrientation): MergedPicture? {
        if (frames.isEmpty()) return null
        val width = frames[0].width
        val height = frames[0].height
        val usable = frames.filter { it.width == width && it.height == height }
        val reduced = usable.map { reducedLuma(it) }
        val reference = StackedFrames.sharpest(reduced)
        val scale = width / reduced[reference].width.toFloat()

        // How far each frame moved from the reference, refined on full-size crops.
        val region = StackedFrames.refineRegion(reduced[reference], scale, width, height)
        val referenceCrop = lumaOf(usable[reference], region[0], region[1], region[2], region[3])
        val shifts = Array(usable.size) { i ->
            if (i == reference) {
                intArrayOf(0, 0)
            } else {
                val coarse = StackedFrames.shift(reduced[reference], reduced[i], StackedFrames.MAX_SHIFT)
                refine(
                    usable[i], referenceCrop, region, (coarse[0] * scale).roundToInt(),
                    (coarse[1] * scale).roundToInt(), ceil(scale).toInt() + 1, width, height)
            }
        }

        val scene = ToneMapping.measure(reduced[reference])
        val look = if (mode == PhotoMode.AUTO) ToneMapping.chooseForAuto(scene) else mode
        val gain = if (look == PhotoMode.NIGHT) ToneMapping.nightGain(scene) else 1f
        val toneMap = if (look == PhotoMode.HDR) ToneMapping.LocalToneMap(reduced[reference]) else null

        val merged = IntArray(width * height)
        var top = 0
        while (top < height) {
            val rows = min(STRIP_ROWS, height - top)
            val strip = mergeStrip(usable, reference, shifts, top, rows, width, height)
            if (gain > 1f) {
                ToneMapping.brighten(strip, 0, strip.size, gain)
            } else {
                toneMap?.apply(strip, width, top, rows, height)
            }
            strip.copyInto(merged, top * width)
            top += STRIP_ROWS
        }
        val picture = ArgbPicture(width, height, merged)
        if (mode == PhotoMode.AUTO) retouch(picture, orientation, AUTO_RETOUCH, PORTRAIT_EYES)
        return MergedPicture(picture, frames.indexOf(usable[reference]), look)
    }

    /**
     * Processes one picture in place, in a mode that takes one: face retouch, or background blur.
     *
     * @return whether it changed: false where there was no face, or no subject, to work on
     */
    suspend fun process(picture: ArgbPicture, mode: PhotoMode, orientation: MediaOrientation): Boolean = when (mode) {
        PhotoMode.FACE_RETOUCH -> retouch(picture, orientation, 1f, 0f)
        PhotoMode.BACKGROUND_BLUR -> blurBackground(picture, orientation)
        else -> false
    }

    /**
     * Smooths the skin of the faces in a picture, in place.
     *
     * @param strength how much of the smoothing the faces get, against face retouch's own
     * @param minEyes the least distance between a face's eyes, as a share of the picture's
     *  shorter side, for it to be retouched
     * @return whether there was a face to retouch
     */
    suspend fun retouch(picture: ArgbPicture, orientation: MediaOrientation, strength: Float, minEyes: Float): Boolean {
        val finder = faces ?: return false
        val upright = uprightCopy(picture, orientation)
        val found = finder.find(upright)
        val width = picture.width
        val height = picture.height
        val uprightWidth = if (orientation.swapsSides) height else width
        val uprightHeight = if (orientation.swapsSides) width else height
        val toFull = max(uprightWidth, uprightHeight) / max(upright.width, upright.height).toFloat()
        var changed = false
        for (eyes in found) {
            val face = toStored(eyes, orientation, upright.width, upright.height, width, height, toFull)
            if (face.eyeDistance < minEyes * min(width, height)) continue
            val bounds = face.bounds()
            val left = max(0, bounds[0])
            val top = max(0, bounds[1])
            val right = min(width, bounds[2])
            val bottom = min(height, bounds[3])
            if (right - left < 2 || bottom - top < 2) continue
            val pixels = picture.region(left, top, right - left, bottom - top)
            val original = if (strength < 1f) pixels.copyOf() else null
            SkinSmoothing.smooth(pixels, right - left, bottom - top, left, top, face)
            if (original != null) {
                for (i in pixels.indices) pixels[i] = StillBlur.mix(original[i], pixels[i], strength)
            }
            for (row in 0 until bottom - top) {
                pixels.copyInto(
                    picture.pixels, (top + row) * width + left, row * (right - left),
                    (row + 1) * (right - left))
            }
            changed = true
        }
        return changed
    }

    /**
     * Blurs the background of a picture behind the subject, in place.
     *
     * @return whether there was a subject to blur behind
     */
    private suspend fun blurBackground(picture: ArgbPicture, orientation: MediaOrientation): Boolean {
        val finder = subjects ?: return false
        val upright = uprightCopy(picture, orientation)
        val matte = finder.segment(upright) ?: return false
        val mask = StillBlur.Mask(matte.width, matte.height, matte.confidence, orientation)
        val width = picture.width
        val height = picture.height
        val size = StillBlur.reducedSize(width, height)
        val blurred = StillBlur.blur(scaled(picture, size[0], size[1]), size[0], size[1])
        var top = 0
        while (top < height) {
            val rows = min(STRIP_ROWS, height - top)
            val strip = picture.region(0, top, width, rows)
            StillBlur.composite(strip, width, top, rows, height, blurred, size[0], size[1], mask)
            strip.copyInto(picture.pixels, top * width)
            top += STRIP_ROWS
        }
        return true
    }

    /** One strip of the burst's average, in the reference's place. */
    private fun mergeStrip(
        frames: List<ArgbPicture>,
        reference: Int,
        shifts: Array<IntArray>,
        top: Int,
        rows: Int,
        width: Int,
        height: Int,
    ): IntArray {
        val average = StackedFrames.Accumulator(frames[reference].region(0, top, width, rows), width, rows)
        val frame = IntArray(width * rows)
        val valid = BooleanArray(width * rows)
        for (i in frames.indices) {
            if (i == reference) continue
            val dx = shifts[i][0]
            val dy = shifts[i][1]
            val left = max(0, dx)
            val right = min(width, width + dx)
            val sourceTop = max(0, top + dy)
            val sourceBottom = min(height, top + rows + dy)
            if (right <= left || sourceBottom <= sourceTop) continue
            val source = frames[i].pixels
            valid.fill(false)
            for (sy in sourceTop until sourceBottom) {
                val row = sy - dy - top
                for (sx in left until right) {
                    val at = row * width + sx - dx
                    frame[at] = source[sy * width + sx]
                    valid[at] = true
                }
            }
            average.add(frame, valid)
        }
        return average.average()
    }

    /**
     * A shift refined on full-size crops: the reference's, and the frame's around where the
     * reduced copies put it, searched a reduced pixel or so either way.
     */
    private fun refine(
        frame: ArgbPicture,
        referenceCrop: StackedFrames.Luma,
        region: IntArray,
        coarseX: Int,
        coarseY: Int,
        margin: Int,
        width: Int,
        height: Int,
    ): IntArray {
        val left = max(0, region[0] + coarseX - margin)
        val top = max(0, region[1] + coarseY - margin)
        val right = min(width, region[0] + region[2] + coarseX + margin)
        val bottom = min(height, region[1] + region[3] + coarseY + margin)
        if (right - left < region[2] / 2 || bottom - top < region[3] / 2) {
            return intArrayOf(coarseX, coarseY)
        }
        val frameCrop = lumaOf(frame, left, top, right - left, bottom - top)
        // The reference crop's pixel (x, y) against the frame crop's (x + offset + d): the offset
        // is where the coarse shift puts it in the frame's crop.
        val offsetX = region[0] + coarseX - left
        val offsetY = region[1] + coarseY - top
        val best = StackedFrames.search(referenceCrop, frameCrop, offsetX, offsetY, margin, 2)
        return intArrayOf(best[0] - region[0] + left, best[1] - region[1] + top)
    }

    internal companion object {
        /** How many frames night averages: noise falls by the square root, to about 40%. */
        const val NIGHT_FRAMES = 6

        /** How many frames HDR averages, so its lifted shadows are clean. */
        const val HDR_FRAMES = 4

        /** How many frames auto averages, enough for whichever mode it picks. */
        const val AUTO_FRAMES = 4

        /** How many rows of the full picture are merged at a time, as camera-view merges them. */
        const val STRIP_ROWS = 256

        /** The longest side of the upright copy faces and the subject are found on, in pixels. */
        const val DETECTION_SIDE = 640

        /**
         * The least distance between a face's eyes, as a share of the picture's shorter side, for
         * auto to take the picture as a portrait and retouch it.
         */
        const val PORTRAIT_EYES = 0.06f

        /** What auto retouches a portrait's faces by, against face retouch's own. */
        const val AUTO_RETOUCH = 0.6f

        /** How many frames [mode] takes: one for a mode that processes one picture. */
        fun frameCount(mode: PhotoMode?): Int = when (mode) {
            PhotoMode.NIGHT -> NIGHT_FRAMES
            PhotoMode.HDR -> HDR_FRAMES
            PhotoMode.AUTO -> AUTO_FRAMES
            else -> 1
        }

        /** A full-size crop of a picture as grey values. */
        fun lumaOf(picture: ArgbPicture, left: Int, top: Int, width: Int, height: Int): StackedFrames.Luma =
            StackedFrames.luma(picture.region(left, top, width, height), width, height)

        /**
         * A reduced grey copy of a picture, under twice [StackedFrames.ALIGN_SIDE] on its longer
         * side, as camera-view decodes one smaller and halves it.
         */
        fun reducedLuma(picture: ArgbPicture): StackedFrames.Luma {
            var luma = StackedFrames.luma(picture.pixels, picture.width, picture.height)
            while (max(luma.width, luma.height) >= 2 * StackedFrames.ALIGN_SIDE) {
                luma = StackedFrames.half(luma)
            }
            return luma
        }

        /**
         * A face found upright, placed in the stored picture: its eyes moved there, and the way
         * down it found from where a point below the eyes lands.
         */
        fun toStored(
            eyes: Eyes,
            orientation: MediaOrientation,
            uprightWidth: Int,
            uprightHeight: Int,
            width: Int,
            height: Int,
            toFull: Float,
        ): SkinSmoothing.Face {
            val centre = orientation.toStored(eyes.x / uprightWidth, eyes.y / uprightHeight)
            val below = orientation.toStored(
                eyes.x / uprightWidth, (eyes.y + eyes.distance) / uprightHeight)
            val dx = (below.x - centre.x) * width
            val dy = (below.y - centre.y) * height
            val down = if (kotlin.math.abs(dy) >= kotlin.math.abs(dx)) {
                if (dy >= 0) 0 else 180
            } else {
                if (dx >= 0) 270 else 90
            }
            return SkinSmoothing.Face(centre.x * width, centre.y * height, eyes.distance * toFull, down)
        }

        /**
         * A copy of a picture shown upright, no more than [DETECTION_SIDE] on a side, each pixel
         * the nearest of the stored picture's.
         */
        fun uprightCopy(picture: ArgbPicture, orientation: MediaOrientation): ArgbPicture {
            val scale = min(1f, DETECTION_SIDE / max(picture.width, picture.height).toFloat())
            val uprightWidth = if (orientation.swapsSides) picture.height else picture.width
            val uprightHeight = if (orientation.swapsSides) picture.width else picture.height
            val width = max(1, (uprightWidth * scale).roundToInt())
            val height = max(1, (uprightHeight * scale).roundToInt())
            val pixels = IntArray(width * height)
            for (y in 0 until height) {
                val v = (y + 0.5f) / height
                for (x in 0 until width) {
                    val stored = orientation.toStored((x + 0.5f) / width, v)
                    val sx = (stored.x * picture.width).toInt().coerceIn(0, picture.width - 1)
                    val sy = (stored.y * picture.height).toInt().coerceIn(0, picture.height - 1)
                    pixels[y * width + x] = picture.pixels[sy * picture.width + sx]
                }
            }
            return ArgbPicture(width, height, pixels)
        }

        /** A copy of a picture at [width] by [height], each pixel the mean of those it covers. */
        fun scaled(picture: ArgbPicture, width: Int, height: Int): IntArray {
            val out = IntArray(width * height)
            for (y in 0 until height) {
                val y0 = y * picture.height / height
                val y1 = max(y0 + 1, (y + 1) * picture.height / height)
                for (x in 0 until width) {
                    val x0 = x * picture.width / width
                    val x1 = max(x0 + 1, (x + 1) * picture.width / width)
                    var r = 0L
                    var g = 0L
                    var b = 0L
                    for (sy in y0 until y1) {
                        for (sx in x0 until x1) {
                            val p = picture.pixels[sy * picture.width + sx]
                            r += (p shr 16) and 0xFF
                            g += (p shr 8) and 0xFF
                            b += p and 0xFF
                        }
                    }
                    val n = (x1 - x0) * (y1 - y0)
                    out[y * width + x] = (0xFF shl 24) or ((r / n).toInt() shl 16) or
                        ((g / n).toInt() shl 8) or (b / n).toInt()
                }
            }
            return out
        }
    }
}
