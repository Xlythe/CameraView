package com.xlythe.camera.compose

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap

/**
 * The changes to make to a picture, which [EditedPicture] shows and [PictureExporter] writes.
 *
 * They apply to the picture as it's meant to be seen, already turned upright as its
 * [MediaOrientation] says, in this order: the [perspective], then the quarter turn, then the
 * flips, then the straightening, then the [crop]. Each is described as it looks after the ones
 * before it, as an editing screen shows them: a horizontal flip mirrors the turned picture left to
 * right, and the crop is a part of the turned, flipped and straightened picture.
 *
 * The [colorMatrix] applies to the picture alone unless [overlayFiltered]. The [overlay] is drawn
 * over the picture before any of the geometry, so a drawing on it stays where it was drawn when
 * the picture is turned or cropped.
 */
@Immutable
public class PictureEdits(
    /** How far the picture is turned clockwise: 0, 90, 180 or 270 degrees. */
    public val rotationDegrees: Int = 0,
    /** Whether the turned picture is mirrored left to right. */
    public val flippedHorizontally: Boolean = false,
    /** Whether the turned picture is mirrored top to bottom. */
    public val flippedVertically: Boolean = false,
    /**
     * How far the picture is turned clockwise beneath the crop, about its middle, in degrees from
     * -45 to 45, to level a horizon. What it turns out of the frame is lost, and what it turns in
     * is empty: transparent where the format keeps transparency, white where it doesn't.
     */
    public val straightenDegrees: Float = 0f,
    /**
     * The part to keep, as fractions of the turned, flipped and straightened picture, with (0, 0)
     * at its top left and (1, 1) at its bottom right; or null to keep all of it.
     */
    crop: Rect? = null,
    /**
     * Four corners of the upright picture that become the edited picture's corners, squaring up
     * something photographed at an angle, such as a page; or null to leave the perspective.
     */
    public val perspective: PerspectiveCorners? = null,
    /**
     * Recolours the picture, as Compose's 4x5 [ColorMatrix] does, with offsets from 0 to 255. Its
     * red, green and blue rows apply; alpha is left as it is, so its row and the alpha column are
     * ignored. Null leaves the colours alone.
     */
    colorMatrix: ColorMatrix? = null,
    /**
     * What's drawn over the picture before it's turned or cropped, such as a drawing or stickers,
     * stretched to cover the upright picture: give it the picture's own proportions. Null for
     * nothing.
     */
    public val overlay: ImageBitmap? = null,
    /** Whether the [colorMatrix] recolours the [overlay] as well as the picture. */
    public val overlayFiltered: Boolean = false,
) {
    /** The part to keep, or null for all of it. */
    public val crop: Rect? = crop

    /** The colour matrix's own copy, so a matrix changed after this is made changes nothing. */
    private val colorValues: FloatArray? = colorMatrix?.values?.copyOf()

    /** The colour matrix, or null to leave the colours alone. Each read is a copy of its own. */
    public val colorMatrix: ColorMatrix? get() = colorValues?.let { ColorMatrix(it.copyOf()) }

    init {
        require(rotationDegrees == 0 || rotationDegrees == 90 || rotationDegrees == 180 || rotationDegrees == 270) {
            "A quarter turn is 0, 90, 180 or 270 degrees, not $rotationDegrees"
        }
        require(straightenDegrees in -45f..45f) { "Straightening is -45 to 45 degrees, not $straightenDegrees" }
        if (crop != null) {
            require(crop.left >= 0f && crop.top >= 0f && crop.right <= 1f && crop.bottom <= 1f) {
                "A crop is fractions of the picture, from 0 to 1: $crop"
            }
            require(crop.left < crop.right && crop.top < crop.bottom) { "A crop keeps something: $crop" }
        }
        require(colorValues == null || colorValues.size == 20) { "A colour matrix is 20 values" }
    }

    /** The colour matrix's red, green and blue rows alone, with alpha passed through: what's drawn. */
    internal val drawnColorMatrix: ColorMatrix?
        get() = colorValues?.let { values ->
            ColorMatrix(FloatArray(20) { index ->
                val row = index / 5
                val column = index % 5
                when {
                    row == 3 -> if (column == 3) 1f else 0f
                    column == 3 -> 0f
                    else -> values[index]
                }
            })
        }

    /** Whether these only turn or flip the picture, which its orientation alone can say. */
    internal val changesOnlyOrientation: Boolean
        get() = straightenDegrees == 0f && crop == null && perspective == null && colorValues == null && overlay == null

    /** Whether these change nothing. */
    internal val isEmpty: Boolean
        get() = rotationDegrees == 0 && !flippedHorizontally && !flippedVertically && straightenDegrees == 0f &&
            crop == null && perspective == null && colorValues == null && overlay == null

    /** These edits with some of them changed. */
    public fun copy(
        rotationDegrees: Int = this.rotationDegrees,
        flippedHorizontally: Boolean = this.flippedHorizontally,
        flippedVertically: Boolean = this.flippedVertically,
        straightenDegrees: Float = this.straightenDegrees,
        crop: Rect? = this.crop,
        perspective: PerspectiveCorners? = this.perspective,
        colorMatrix: ColorMatrix? = this.colorMatrix,
        overlay: ImageBitmap? = this.overlay,
        overlayFiltered: Boolean = this.overlayFiltered,
    ): PictureEdits = PictureEdits(
        rotationDegrees, flippedHorizontally, flippedVertically, straightenDegrees, crop, perspective,
        colorMatrix, overlay, overlayFiltered,
    )

    override fun equals(other: Any?): Boolean =
        other is PictureEdits && rotationDegrees == other.rotationDegrees &&
            flippedHorizontally == other.flippedHorizontally && flippedVertically == other.flippedVertically &&
            straightenDegrees == other.straightenDegrees && crop == other.crop && perspective == other.perspective &&
            colorValues.contentEquals(other.colorValues) && overlay == other.overlay &&
            overlayFiltered == other.overlayFiltered

    override fun hashCode(): Int {
        var result = rotationDegrees
        result = 31 * result + flippedHorizontally.hashCode()
        result = 31 * result + flippedVertically.hashCode()
        result = 31 * result + straightenDegrees.hashCode()
        result = 31 * result + crop.hashCode()
        result = 31 * result + perspective.hashCode()
        result = 31 * result + colorValues.contentHashCode()
        result = 31 * result + overlay.hashCode()
        result = 31 * result + overlayFiltered.hashCode()
        return result
    }

    override fun toString(): String =
        "PictureEdits(rotationDegrees=$rotationDegrees, flippedHorizontally=$flippedHorizontally, " +
            "flippedVertically=$flippedVertically, straightenDegrees=$straightenDegrees, crop=$crop, " +
            "perspective=$perspective, colorMatrix=${colorValues?.contentToString()}, overlay=$overlay, " +
            "overlayFiltered=$overlayFiltered)"
}

/**
 * Four corners of an upright picture, as fractions of it with (0, 0) at its top left: the corners
 * of something photographed at an angle, which a perspective edit makes the picture's own. They
 * go clockwise and make a convex shape that isn't too thin to square up.
 */
@Immutable
public class PerspectiveCorners(
    /** The top left corner. */
    public val topLeft: Offset,
    /** The top right corner. */
    public val topRight: Offset,
    /** The bottom right corner. */
    public val bottomRight: Offset,
    /** The bottom left corner. */
    public val bottomLeft: Offset,
) {
    init {
        val corners = listOf(topLeft, topRight, bottomRight, bottomLeft)
        require(corners.all { it.x in 0f..1f && it.y in 0f..1f }) { "Corners are fractions of the picture: $this" }
        var area = 0.0
        for (i in 0 until 4) {
            val a = corners[i]
            val b = corners[(i + 1) % 4]
            val c = corners[(i + 2) % 4]
            val cross = (b.x - a.x).toDouble() * (c.y - b.y) - (b.y - a.y).toDouble() * (c.x - b.x)
            require(cross > 0) { "Corners go clockwise and make a convex shape: $this" }
            area += a.x.toDouble() * b.y - b.x.toDouble() * a.y
        }
        require(area / 2 > 1e-4) { "Corners make a shape too thin to square up: $this" }
    }

    /** The corners in pixels of a picture of a size, x then y, clockwise from the top left. */
    internal fun toPixels(width: Float, height: Float): FloatArray = floatArrayOf(
        topLeft.x * width, topLeft.y * height, topRight.x * width, topRight.y * height,
        bottomRight.x * width, bottomRight.y * height, bottomLeft.x * width, bottomLeft.y * height,
    )

    override fun equals(other: Any?): Boolean =
        other is PerspectiveCorners && topLeft == other.topLeft && topRight == other.topRight &&
            bottomRight == other.bottomRight && bottomLeft == other.bottomLeft

    override fun hashCode(): Int =
        ((topLeft.hashCode() * 31 + topRight.hashCode()) * 31 + bottomRight.hashCode()) * 31 + bottomLeft.hashCode()

    override fun toString(): String =
        "PerspectiveCorners(topLeft=$topLeft, topRight=$topRight, bottomRight=$bottomRight, bottomLeft=$bottomLeft)"
}
