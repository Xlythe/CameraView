package com.xlythe.camera.compose

import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAbsoluteAlignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * How an open camera's frames lie, as its platform reports them: what the viewfinder needs to
 * place them on the screen, and to place anything the camera reports about them.
 */
internal data class PreviewGeometry(
    /** The size of each frame, in the sensor's orientation, before any turn for the display. */
    val buffer: Resolution,
    /**
     * Degrees clockwise each frame turns to stand upright on the display, in quarter turns. A
     * platform works it out with [relativeRotation] from the sensor's mounting and the display's
     * turn, unless its frames arrive already turned.
     */
    val rotationDegrees: Int,
    /** Whether the frames show mirrored once turned, as [mirrorsPreview] says for the camera. */
    val mirrored: Boolean,
    /**
     * The part of each frame the camera means to be seen, in buffer pixels: all of it, or a
     * region of it where the platform crops, as a view port does.
     */
    val crop: Rect = Rect(0f, 0f, buffer.width.toFloat(), buffer.height.toFloat()),
) {
    init {
        require(buffer.width > 0 && buffer.height > 0) { "A frame has a size" }
        require(rotationDegrees % 90 == 0) { "Frames turn in quarter turns" }
        require(!crop.isEmpty && crop.left >= 0f && crop.top >= 0f &&
            crop.right <= buffer.width && crop.bottom <= buffer.height) {
            "The crop is a region of the frame"
        }
    }
}

/**
 * Where a camera's frames land on a viewfinder: from buffer pixels to the viewfinder's pixels,
 * and back. The preview, a focus tap and anything drawn over the preview all go through this one
 * mapping, so a point the camera reports lands on the part of the scene it means.
 */
internal class PreviewTransform(
    /** How the frames lie. */
    val geometry: PreviewGeometry,
    /** The viewfinder's size, in pixels. */
    val viewSize: Size,
    /** Each buffer pixel's place on the viewfinder. */
    val bufferToView: Affine,
) {
    /**
     * Each viewfinder pixel's place on the buffer. Null where a content scale shrinks the frame
     * to nothing, so no point of the viewfinder shows any of it.
     */
    val viewToBuffer: Affine? = bufferToView.inverse()

    /** Where the crop lands on the viewfinder: past its edges where the viewfinder crops it. */
    val shown: Rect = bufferToView.map(geometry.crop)

    /**
     * The part of the frame the viewfinder shows, in frame coordinates: the whole crop where it
     * shows all of it, as a fitted frame does, and less where it crops further. A capture keeps
     * to this. Null where the viewfinder shows none of the frame.
     */
    val visibleFrame: Rect? = viewToBuffer?.let { inverse ->
        val inBuffer = inverse.map(Rect(0f, 0f, viewSize.width, viewSize.height))
            .intersect(geometry.crop)
        if (inBuffer.width <= 0f || inBuffer.height <= 0f) {
            null
        } else {
            val width = geometry.buffer.width.toFloat()
            val height = geometry.buffer.height.toFloat()
            Rect(
                inBuffer.left / width, inBuffer.top / height,
                inBuffer.right / width, inBuffer.bottom / height)
        }
    }

    /**
     * A point in frame coordinates, from (0, 0) at the top left of the buffer as the sensor
     * reads it to (1, 1) at its bottom right, on the viewfinder.
     */
    fun frameToView(point: Offset): Offset = bufferToView.map(
        point.x.toDouble() * geometry.buffer.width, point.y.toDouble() * geometry.buffer.height)

    /** A region in frame coordinates on the viewfinder, as the bounds of its turned corners. */
    fun frameToView(rect: Rect): Rect = bufferToView.map(
        Rect(
            rect.left * geometry.buffer.width, rect.top * geometry.buffer.height,
            rect.right * geometry.buffer.width, rect.bottom * geometry.buffer.height))

    /**
     * The point of the frame a viewfinder point shows, in frame coordinates, or null where it
     * shows none: beside a frame fitted inside the viewfinder, or outside the crop.
     */
    fun viewToFrame(point: Offset): Offset? {
        val inverse = viewToBuffer ?: return null
        val x = inverse.mapX(point.x.toDouble(), point.y.toDouble())
        val y = inverse.mapY(point.x.toDouble(), point.y.toDouble())
        val crop = geometry.crop
        // Arithmetic leaves an edge of the crop a hair outside it once mapped and mapped back.
        if (x < crop.left - EDGE || x > crop.right + EDGE ||
            y < crop.top - EDGE || y > crop.bottom + EDGE) {
            return null
        }
        return Offset(
            (x.coerceIn(crop.left.toDouble(), crop.right.toDouble()) /
                geometry.buffer.width).toFloat(),
            (y.coerceIn(crop.top.toDouble(), crop.bottom.toDouble()) /
                geometry.buffer.height).toFloat())
    }

    private companion object {
        /** How far outside the crop, in buffer pixels, a mapped point still counts as on it. */
        const val EDGE = 1e-3
    }
}

/**
 * Places [geometry]'s crop on a viewfinder of [viewSize]: turned by its rotation about its
 * centre, mirrored left to right where it mirrors, scaled by [contentScale] and placed by
 * [alignment], as Compose's Image places a picture of the turned crop's size.
 *
 * This is camera-view's TransformMath, which every one of its backends' focus areas and overlays
 * go through: [ContentScale.Crop] at [Alignment.Center] is its centerCrop, the preview's own
 * mapping, and [ContentScale.Fit] at [Alignment.Center] its centerInside.
 *
 * @return the transform, or null when the viewfinder has no size yet
 */
internal fun previewTransform(
    geometry: PreviewGeometry,
    viewSize: Size,
    contentScale: ContentScale,
    alignment: Alignment,
    layoutDirection: LayoutDirection,
): PreviewTransform? {
    if (viewSize.width <= 0f || viewSize.height <= 0f) return null
    val crop = geometry.crop
    val turns = within360(geometry.rotationDegrees) / 90
    var toView = Affine.translate(-crop.center.x.toDouble(), -crop.center.y.toDouble())
        .then(Affine.quarterTurns(turns))
    if (geometry.mirrored) {
        // About the crop's centre, after the turn, so mirroring never moves the frame.
        toView = toView.then(Affine.scale(-1.0, 1.0))
    }
    val upright =
        if (turns % 2 == 0) Size(crop.width, crop.height) else Size(crop.height, crop.width)
    toView = toView.then(Affine.translate(upright.width / 2.0, upright.height / 2.0))

    val scale = contentScale.computeScaleFactor(upright, viewSize)
    val placed = Size(upright.width * scale.scaleX, upright.height * scale.scaleY)
    toView = toView.then(Affine.scale(scale.scaleX.toDouble(), scale.scaleY.toDouble()))
    val (x, y) = alignmentOffset(alignment, placed, viewSize, layoutDirection)
    return PreviewTransform(geometry, viewSize, toView.then(Affine.translate(x, y)))
}

/**
 * Where [alignment] puts content of [size] in [space], in pixels. A bias alignment, which every
 * one of Compose's own is, places it exactly, as camera-view centres a preview; another
 * alignment places it in whole pixels through its own [Alignment.align], as Compose's Image does.
 */
private fun alignmentOffset(
    alignment: Alignment,
    size: Size,
    space: Size,
    layoutDirection: LayoutDirection,
): Pair<Double, Double> {
    val spareX = (space.width - size.width) / 2.0
    val spareY = (space.height - size.height) / 2.0
    return when (alignment) {
        is BiasAlignment -> {
            val horizontal = if (layoutDirection == LayoutDirection.Ltr) {
                alignment.horizontalBias
            } else {
                -alignment.horizontalBias
            }
            spareX * (1 + horizontal) to spareY * (1 + alignment.verticalBias)
        }
        is BiasAbsoluteAlignment ->
            spareX * (1 + alignment.horizontalBias) to spareY * (1 + alignment.verticalBias)
        else -> {
            val offset = alignment.align(
                IntSize(size.width.roundToInt(), size.height.roundToInt()),
                IntSize(space.width.roundToInt(), space.height.roundToInt()),
                layoutDirection)
            offset.x.toDouble() to offset.y.toDouble()
        }
    }
}

/** Normalizes any rotation, negative ones included, into [0, 360). */
internal fun within360(degrees: Int): Int = ((degrees % 360) + 360) % 360

/**
 * Degrees clockwise a camera's frames turn to stand upright on a display turned
 * [displayRotation] degrees from its natural orientation, for a sensor mounted
 * [sensorOrientation] degrees from it: camera-view's ICameraModule.getRelativeImageOrientation,
 * not compensated for mirroring, which is the turn its preview and focus areas use. A front
 * camera's turn runs with the display's, since its preview is mirrored after the turn.
 */
internal fun relativeRotation(
    sensorOrientation: Int,
    displayRotation: Int,
    facing: CameraFacing,
): Int =
    if (facing == CameraFacing.FRONT) {
        within360(sensorOrientation + displayRotation)
    } else {
        within360(sensorOrientation - displayRotation)
    }

/**
 * Whether a camera's preview shows mirrored: a front camera's does, like a mirror, as every one
 * of camera-view's backends shows it. An external camera's isn't, since nothing says it faces the
 * user. The same rule decides whether a capture is mirrored, so it shows what the preview did.
 */
internal fun mirrorsPreview(facing: CameraFacing): Boolean = facing == CameraFacing.FRONT

/**
 * A 2D affine transform, taking (x, y) to (a·x + c·y + tx, b·x + d·y + ty). In doubles, so a
 * chain of them over a frame thousands of pixels across stays well within a hundredth of a pixel.
 */
internal class Affine(
    /** How far x moves per unit of x. */
    val a: Double,
    /** How far y moves per unit of x. */
    val b: Double,
    /** How far x moves per unit of y. */
    val c: Double,
    /** How far y moves per unit of y. */
    val d: Double,
    /** How far x moves regardless. */
    val tx: Double,
    /** How far y moves regardless. */
    val ty: Double,
) {
    /** This, then [next]. */
    fun then(next: Affine): Affine = Affine(
        a = next.a * a + next.c * b,
        b = next.b * a + next.d * b,
        c = next.a * c + next.c * d,
        d = next.b * c + next.d * d,
        tx = next.a * tx + next.c * ty + next.tx,
        ty = next.b * tx + next.d * ty + next.ty,
    )

    /** The transform that undoes this one, or null where this one collapses the plane. */
    fun inverse(): Affine? {
        val determinant = a * d - b * c
        if (abs(determinant) < 1e-12) return null
        return Affine(
            a = d / determinant,
            b = -b / determinant,
            c = -c / determinant,
            d = a / determinant,
            tx = (c * ty - d * tx) / determinant,
            ty = (b * tx - a * ty) / determinant,
        )
    }

    /** Where x goes. */
    fun mapX(x: Double, y: Double): Double = a * x + c * y + tx

    /** Where y goes. */
    fun mapY(x: Double, y: Double): Double = b * x + d * y + ty

    /** Where a point goes. */
    fun map(x: Double, y: Double): Offset = Offset(mapX(x, y).toFloat(), mapY(x, y).toFloat())

    /** Where a point goes. */
    fun map(point: Offset): Offset = map(point.x.toDouble(), point.y.toDouble())

    /** The bounds of a rectangle's corners once mapped, which a turn or a flip reorders. */
    fun map(rect: Rect): Rect {
        val xs = listOf(
            mapX(rect.left.toDouble(), rect.top.toDouble()),
            mapX(rect.right.toDouble(), rect.top.toDouble()),
            mapX(rect.left.toDouble(), rect.bottom.toDouble()),
            mapX(rect.right.toDouble(), rect.bottom.toDouble()))
        val ys = listOf(
            mapY(rect.left.toDouble(), rect.top.toDouble()),
            mapY(rect.right.toDouble(), rect.top.toDouble()),
            mapY(rect.left.toDouble(), rect.bottom.toDouble()),
            mapY(rect.right.toDouble(), rect.bottom.toDouble()))
        return Rect(
            xs.min().toFloat(), ys.min().toFloat(), xs.max().toFloat(), ys.max().toFloat())
    }

    /** As Compose's [Matrix], for a renderer to draw frames through. */
    fun toMatrix(): Matrix = Matrix().apply {
        values[Matrix.ScaleX] = a.toFloat()
        values[Matrix.SkewY] = b.toFloat()
        values[Matrix.SkewX] = c.toFloat()
        values[Matrix.ScaleY] = d.toFloat()
        values[Matrix.TranslateX] = tx.toFloat()
        values[Matrix.TranslateY] = ty.toFloat()
    }

    override fun toString(): String = "Affine(a=$a, b=$b, c=$c, d=$d, tx=$tx, ty=$ty)"

    companion object {
        /** Moves by ([x], [y]). */
        fun translate(x: Double, y: Double): Affine = Affine(1.0, 0.0, 0.0, 1.0, x, y)

        /** Scales by [x] across and [y] down. */
        fun scale(x: Double, y: Double): Affine = Affine(x, 0.0, 0.0, y, 0.0, 0.0)

        /**
         * Turns clockwise on the screen, where y runs down, by [turns] quarter turns. Exact,
         * where a turn through sines and cosines would leave 90 degrees a hair off.
         */
        fun quarterTurns(turns: Int): Affine = when (((turns % 4) + 4) % 4) {
            1 -> Affine(0.0, 1.0, -1.0, 0.0, 0.0, 0.0)
            2 -> Affine(-1.0, 0.0, 0.0, -1.0, 0.0, 0.0)
            3 -> Affine(0.0, -1.0, 1.0, 0.0, 0.0, 0.0)
            else -> Affine(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
        }
    }
}
