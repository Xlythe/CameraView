package com.xlythe.camera.compose.portrait

import com.xlythe.camera.compose.FaceEngine
import com.xlythe.camera.compose.FoundFace
import com.xlythe.camera.compose.FoundHand
import com.xlythe.camera.compose.FoundMatte
import com.xlythe.camera.compose.HandEngine
import com.xlythe.camera.compose.HandSide
import com.xlythe.camera.compose.MatteEngine
import com.xlythe.camera.compose.UprightImage
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * How a model's input is cut from a picture: input pixel (u, v) reads the picture at
 * ([a] u + [b] v + [c], [d] u + [e] v + [f]), in pixels, between pixel centres.
 */
internal class Affine(
    /** x's change for each input column. */
    val a: Float,
    /** x's change for each input row. */
    val b: Float,
    /** x at the input's top left corner. */
    val c: Float,
    /** y's change for each input column. */
    val d: Float,
    /** y's change for each input row. */
    val e: Float,
    /** y at the input's top left corner. */
    val f: Float,
) {
    /** The picture's x at input point ([u], [v]). */
    fun x(u: Float, v: Float): Float = a * u + b * v + c

    /** The picture's y at input point ([u], [v]). */
    fun y(u: Float, v: Float): Float = d * u + e * v + f

    companion object {
        /** Scales a picture by [scaleX] and [scaleY], then moves it by [left] and [top]. */
        fun scale(scaleX: Float, scaleY: Float, left: Float = 0f, top: Float = 0f): Affine =
            Affine(1f / scaleX, 0f, -left / scaleX, 0f, 1f / scaleY, -top / scaleY)
    }
}

/** How a model wants its pixels: channel order, layout and scale. */
internal class PixelLayout(
    /** Blue, green, red, where true; red, green, blue otherwise. */
    val bgr: Boolean,
    /** Each channel's plane in turn, where true; each pixel's channels together otherwise. */
    val planar: Boolean,
    /** What a channel's 0 to 255 is multiplied by. */
    val scale: Float,
    /** What's then added. */
    val bias: Float,
)

/**
 * Samples [image] into a [width] by [height] input laid out as [layout], each input pixel
 * reading the picture where [transform] puts it, blended from the four pixels around it. Black
 * outside the picture.
 */
internal fun sampleInput(
    image: UprightImage,
    transform: Affine,
    width: Int,
    height: Int,
    layout: PixelLayout,
    into: FloatArray = FloatArray(width * height * 3),
): FloatArray {
    val pixels = image.pixels
    val sourceWidth = image.width
    val sourceHeight = image.height
    val plane = width * height
    val scale = layout.scale
    val bias = layout.bias
    for (v in 0 until height) {
        for (u in 0 until width) {
            val x = transform.x(u + 0.5f, v + 0.5f) - 0.5f
            val y = transform.y(u + 0.5f, v + 0.5f) - 0.5f
            val x0 = floor(x).toInt()
            val y0 = floor(y).toInt()
            val fx = x - x0
            val fy = y - y0
            var red = 0f
            var green = 0f
            var blue = 0f
            for (corner in 0 until 4) {
                val px = x0 + (corner and 1)
                val py = y0 + (corner shr 1)
                if (px < 0 || py < 0 || px >= sourceWidth || py >= sourceHeight) continue
                val weight = (if (corner and 1 == 1) fx else 1 - fx) *
                    (if (corner shr 1 == 1) fy else 1 - fy)
                val argb = pixels[py * sourceWidth + px]
                red += weight * ((argb shr 16) and 0xFF)
                green += weight * ((argb shr 8) and 0xFF)
                blue += weight * (argb and 0xFF)
            }
            val first = (if (layout.bgr) blue else red) * scale + bias
            val second = green * scale + bias
            val third = (if (layout.bgr) red else blue) * scale + bias
            val pixel = v * width + u
            if (layout.planar) {
                into[pixel] = first
                into[plane + pixel] = second
                into[plane * 2 + pixel] = third
            } else {
                into[pixel * 3] = first
                into[pixel * 3 + 1] = second
                into[pixel * 3 + 2] = third
            }
        }
    }
    return into
}

/** Keeps the best of overlapping boxes: those that overlap a better one by [threshold] go. */
internal fun suppress(boxes: List<FloatArray>, scores: List<Float>, threshold: Float): List<Int> {
    val order = scores.indices.sortedByDescending { scores[it] }
    val kept = mutableListOf<Int>()
    for (index in order) {
        val box = boxes[index]
        if (kept.none { overlap(boxes[it], box) > threshold }) kept += index
    }
    return kept
}

/** Intersection over union of two boxes, left, top, right and bottom. */
private fun overlap(a: FloatArray, b: FloatArray): Float {
    val width = min(a[2], b[2]) - max(a[0], b[0])
    val height = min(a[3], b[3]) - max(a[1], b[1])
    if (width <= 0 || height <= 0) return 0f
    val inter = width * height
    return inter / ((a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - inter)
}

/**
 * YuNet, which finds faces in a 640 by 640 input and gives five landmarks for each: its eyes,
 * nose tip and mouth corners, the person's right of each pair first.
 */
internal class OnnxFaces(
    /** The model. */
    private val model: PortraitModel,
) : FaceEngine {
    /** The input, reused from frame to frame. */
    private val input = FloatArray(SIDE * SIDE * 3)

    override fun detect(image: UprightImage): List<FoundFace> = runNow { find(image) }

    override suspend fun find(image: UprightImage): List<FoundFace> {
        if (image.width == 0 || image.height == 0) return emptyList()
        // The picture fills the input from its top left, the rest black.
        val scale = SIDE.toFloat() / max(image.width, image.height)
        sampleInput(image, Affine.scale(scale, scale), SIDE, SIDE, YUNET_PIXELS, input)
        val outputs = model.run("input", input, longArrayOf(1, 3, SIDE.toLong(), SIDE.toLong()))
            ?: return emptyList()
        val boxes = mutableListOf<FloatArray>()
        val scores = mutableListOf<Float>()
        val points = mutableListOf<FloatArray>()
        for (stride in STRIDES) {
            val columns = SIDE / stride
            val classes = outputs.getValue("cls_$stride")
            val objects = outputs.getValue("obj_$stride")
            val bounds = outputs.getValue("bbox_$stride")
            val landmarks = outputs.getValue("kps_$stride")
            for (cell in classes.indices) {
                val score = sqrt(classes[cell].coerceIn(0f, 1f) * objects[cell].coerceIn(0f, 1f))
                if (score < MIN_SCORE) continue
                val row = cell / columns
                val column = cell % columns
                val centreX = (column + bounds[cell * 4]) * stride
                val centreY = (row + bounds[cell * 4 + 1]) * stride
                val width = exp(bounds[cell * 4 + 2]) * stride
                val height = exp(bounds[cell * 4 + 3]) * stride
                boxes += floatArrayOf(
                    centreX - width / 2, centreY - height / 2,
                    centreX + width / 2, centreY + height / 2)
                scores += score
                points += FloatArray(10) { at ->
                    val base = if (at % 2 == 0) column else row
                    (landmarks[cell * 10 + at] + base) * stride
                }
            }
        }
        // From the input's pixels to fractions of the picture.
        val toX = 1f / (scale * image.width)
        val toY = 1f / (scale * image.height)
        return suppress(boxes, scores, OVERLAP).map { index ->
            val box = boxes[index]
            val found = points[index]
            val landmarks = FloatArray(10)
            // YuNet's right eye, left eye, nose, right and left mouth corners, as FaceLandmark's
            // left eye, right eye, nose, left and right mouth corners.
            for ((to, from) in LANDMARK_ORDER.withIndex()) {
                landmarks[to * 2] = found[from * 2] * toX
                landmarks[to * 2 + 1] = found[from * 2 + 1] * toY
            }
            FoundFace(
                floatArrayOf(box[0] * toX, box[1] * toY, box[2] * toX, box[3] * toY), landmarks)
        }
    }

    override fun cancel() = model.cancel()

    override fun close() = model.close()

    private companion object {
        /** The input's side. */
        const val SIDE = 640

        /** The strides of YuNet's three grids. */
        val STRIDES = intArrayOf(8, 16, 32)

        /** The least score a face is kept at: the zoo's own threshold. */
        const val MIN_SCORE = 0.6f

        /** How much two faces may overlap before the lesser goes. */
        const val OVERLAP = 0.3f

        /** Which of YuNet's landmarks each FaceLandmark is. */
        val LANDMARK_ORDER = intArrayOf(1, 0, 2, 4, 3)

        /** YuNet's pixels: blue, green, red planes of 0 to 255. */
        val YUNET_PIXELS = PixelLayout(bgr = true, planar = true, scale = 1f, bias = 0f)
    }
}

/**
 * MediaPipe's two hand models: a palm detector that finds each hand, and a landmark model that
 * reads its 21 joints from a crop turned so the fingers point up.
 */
internal class OnnxHands(
    /** The palm detector. */
    private val palms: PortraitModel,
    /** The landmark model. */
    private val joints: PortraitModel,
    /** The most hands it finds in a picture. */
    private val maxHands: Int,
) : HandEngine {
    /** The palm detector's input, reused from frame to frame. */
    private val palmInput = FloatArray(PALM_SIDE * PALM_SIDE * 3)

    /** The landmark model's input, reused from hand to hand. */
    private val handInput = FloatArray(HAND_SIDE * HAND_SIDE * 3)

    override fun detect(image: UprightImage): List<FoundHand> = runNow { find(image) }

    override suspend fun find(image: UprightImage): List<FoundHand> {
        if (image.width == 0 || image.height == 0) return emptyList()
        val hands = mutableListOf<FoundHand>()
        for (palm in findPalms(image).take(maxHands)) {
            hands += readHand(image, palm) ?: continue
        }
        return hands
    }

    /**
     * The palms in [image], best first: each its box then seven keypoints, in the picture's
     * pixels.
     */
    private suspend fun findPalms(image: UprightImage): List<FloatArray> {
        val scale = PALM_SIDE.toFloat() / max(image.width, image.height)
        val left = (PALM_SIDE - image.width * scale) / 2
        val top = (PALM_SIDE - image.height * scale) / 2
        sampleInput(
            image, Affine.scale(scale, scale, left, top), PALM_SIDE, PALM_SIDE, MEDIAPIPE_PIXELS,
            palmInput)
        val outputs = palms.run(
            "input_1", palmInput, longArrayOf(1, PALM_SIDE.toLong(), PALM_SIDE.toLong(), 3))
            ?: return emptyList()
        val raw = outputs.getValue("Identity")
        val logits = outputs.getValue("Identity_1")
        val found = mutableListOf<FloatArray>()
        val scores = mutableListOf<Float>()
        for (anchor in logits.indices) {
            val score = 1f / (1f + exp(-logits[anchor]))
            if (score < MIN_PALM_SCORE) continue
            val anchorX = ANCHORS[anchor * 2]
            val anchorY = ANCHORS[anchor * 2 + 1]
            val at = anchor * 18
            // From the input's fractions to the picture's pixels.
            fun x(fraction: Float) = (fraction * PALM_SIDE - left) / scale
            fun y(fraction: Float) = (fraction * PALM_SIDE - top) / scale
            val centreX = raw[at] / PALM_SIDE + anchorX
            val centreY = raw[at + 1] / PALM_SIDE + anchorY
            val width = raw[at + 2] / PALM_SIDE
            val height = raw[at + 3] / PALM_SIDE
            val palm = FloatArray(18)
            palm[0] = x(centreX - width / 2)
            palm[1] = y(centreY - height / 2)
            palm[2] = x(centreX + width / 2)
            palm[3] = y(centreY + height / 2)
            for (point in 0 until 7) {
                palm[4 + point * 2] = x(raw[at + 4 + point * 2] / PALM_SIDE + anchorX)
                palm[5 + point * 2] = y(raw[at + 5 + point * 2] / PALM_SIDE + anchorY)
            }
            found += palm
            scores += score
        }
        return suppress(found, scores, OVERLAP).map { found[it] }
    }

    /** The hand around [palm], or null where the landmark model doesn't see one. */
    private suspend fun readHand(image: UprightImage, palm: FloatArray): FoundHand? {
        // The turn that points the fingers up: from the wrist to the middle finger's base.
        val wristX = palm[4]
        val wristY = palm[5]
        val middleX = palm[8]
        val middleY = palm[9]
        val angle = (PI / 2 - atan2(-(middleY - wristY), middleX - wristX)).toFloat()
        val cosine = cos(angle)
        val sine = sin(angle)
        val centreX = (palm[0] + palm[2]) / 2
        val centreY = (palm[1] + palm[3]) / 2
        // The palm's keypoints, turned about the box's centre so the fingers point up.
        var lowX = Float.MAX_VALUE
        var lowY = Float.MAX_VALUE
        var highX = -Float.MAX_VALUE
        var highY = -Float.MAX_VALUE
        for (point in 0 until 7) {
            val dx = palm[4 + point * 2] - centreX
            val dy = palm[5 + point * 2] - centreY
            val turnedX = cosine * dx - sine * dy
            val turnedY = sine * dx + cosine * dy
            lowX = min(lowX, turnedX)
            lowY = min(lowY, turnedY)
            highX = max(highX, turnedX)
            highY = max(highY, turnedY)
        }
        // The hand reaches past the palm towards the fingers, so the crop is moved up and grown.
        val cropSide = max(highX - lowX, highY - lowY) * CROP_GROWTH
        val cropX = (lowX + highX) / 2 - cropSide / 2
        val cropY = (lowY + highY) / 2 + CROP_SHIFT * (highY - lowY) - cropSide / 2
        val step = cropSide / HAND_SIDE
        // Input pixel (u, v) is the turned point (cropX + u step, cropY + v step), turned back.
        val crop = Affine(
            a = cosine * step, b = sine * step, c = cosine * cropX + sine * cropY + centreX,
            d = -sine * step, e = cosine * step, f = -sine * cropX + cosine * cropY + centreY)
        sampleInput(image, crop, HAND_SIDE, HAND_SIDE, MEDIAPIPE_PIXELS, handInput)
        val outputs = joints.run(
            "input_1", handInput, longArrayOf(1, HAND_SIDE.toLong(), HAND_SIDE.toLong(), 3))
            ?: return null
        if (outputs.getValue("Identity_1")[0] < MIN_HAND_SCORE) return null
        val landmarks = outputs.getValue("Identity")
        val found = FloatArray(42)
        for (joint in 0 until 21) {
            val u = landmarks[joint * 3]
            val v = landmarks[joint * 3 + 1]
            found[joint * 2] = crop.x(u, v) / image.width
            found[joint * 2 + 1] = crop.y(u, v) / image.height
        }
        // The model's handedness reads a picture as the camera sees it, unmirrored.
        val side = if (outputs.getValue("Identity_2")[0] > 0.5f) HandSide.RIGHT else HandSide.LEFT
        return FoundHand(found, side)
    }

    override fun cancel() {
        palms.cancel()
        joints.cancel()
    }

    override fun close() {
        palms.close()
        joints.close()
    }

    private companion object {
        /** The palm detector's input side. */
        const val PALM_SIDE = 192

        /** The landmark model's input side. */
        const val HAND_SIDE = 224

        /** The least score a palm is kept at: the zoo's own threshold. */
        const val MIN_PALM_SCORE = 0.5f

        /** The least score the landmark model gives a hand it sees. */
        const val MIN_HAND_SCORE = 0.5f

        /** How much two palms may overlap before the lesser goes. */
        const val OVERLAP = 0.3f

        /** How much bigger than the palm's keypoints the crop is: the zoo's. */
        const val CROP_GROWTH = 3f

        /** How far towards the fingers the crop moves, in the keypoints' heights: the zoo's. */
        const val CROP_SHIFT = -0.4f

        /** MediaPipe's pixels: red, green, blue, each pixel's together, from 0 to 1. */
        val MEDIAPIPE_PIXELS = PixelLayout(bgr = false, planar = false, scale = 1f / 255, bias = 0f)

        /**
         * The palm detector's anchors, x then y, as fractions of its input: two at each cell of
         * a 24 by 24 grid, then six at each of a 12 by 12 grid.
         */
        val ANCHORS: FloatArray = run {
            val anchors = FloatArray(2016 * 2)
            var at = 0
            for ((cells, each) in listOf(24 to 2, 12 to 6)) {
                for (row in 0 until cells) {
                    for (column in 0 until cells) {
                        repeat(each) {
                            anchors[at++] = (column + 0.5f) / cells
                            anchors[at++] = (row + 0.5f) / cells
                        }
                    }
                }
            }
            anchors
        }
    }
}

/** PP-HumanSeg, which tells people from their background in a 192 by 192 input. */
internal class OnnxMatte(
    /** The model. */
    private val model: PortraitModel,
) : MatteEngine {
    /** The input, reused from frame to frame. */
    private val input = FloatArray(SIDE * SIDE * 3)

    override fun segment(image: UprightImage): FoundMatte = runNow { find(image) }

    override suspend fun find(image: UprightImage): FoundMatte {
        if (image.width == 0 || image.height == 0) return FoundMatte(0, 0, FloatArray(0))
        // The picture is stretched to the square input, as the model was trained on.
        val transform = Affine.scale(SIDE.toFloat() / image.width, SIDE.toFloat() / image.height)
        sampleInput(image, transform, SIDE, SIDE, PP_PIXELS, input)
        val outputs = model.run("x", input, longArrayOf(1, 3, SIDE.toLong(), SIDE.toLong()))
            ?: return FoundMatte(0, 0, FloatArray(0))
        val logits = outputs.values.single()
        val plane = SIDE * SIDE
        // The two classes' softmax: background then person.
        val values = FloatArray(plane) { at ->
            1f / (1f + exp(logits[at] - logits[plane + at]))
        }
        return FoundMatte(SIDE, SIDE, values)
    }

    override fun cancel() = model.cancel()

    override fun close() = model.close()

    private companion object {
        /** The input's side. */
        const val SIDE = 192

        /** PP-HumanSeg's pixels: red, green, blue planes from -1 to 1. */
        val PP_PIXELS = PixelLayout(bgr = false, planar = true, scale = 2f / 255, bias = -1f)
    }
}
