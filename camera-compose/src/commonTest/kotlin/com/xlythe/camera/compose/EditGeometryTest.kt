package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ColorMatrix
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Where edits put a picture's pixels, worked out by hand, and what edits refuse. */
class EditGeometryTest {
    @Test
    fun eachOrientationTurnsTheStoredCornersUpright() {
        // Where the stored top left corner of a 4x2 picture shows, for each orientation.
        val topLeft = mapOf(
            MediaOrientation.NORMAL to Offset(0f, 0f),
            MediaOrientation.FLIP_HORIZONTAL to Offset(4f, 0f),
            MediaOrientation.ROTATE_180 to Offset(4f, 2f),
            MediaOrientation.FLIP_VERTICAL to Offset(0f, 2f),
            MediaOrientation.TRANSPOSE to Offset(0f, 0f),
            MediaOrientation.ROTATE_90 to Offset(2f, 0f),
            MediaOrientation.TRANSVERSE to Offset(2f, 4f),
            MediaOrientation.ROTATE_270 to Offset(0f, 4f),
        )
        for ((orientation, expected) in topLeft) {
            assertEquals(expected, EditGeometry.orientationMatrix(4, 2, orientation).map(Offset.Zero), "$orientation")
        }
    }

    @Test
    fun turnsAndFlipsCombineIntoTheOrientationThatShowsTheSame() {
        for (orientation in MediaOrientation.entries) {
            for (turn in listOf(0, 90, 180, 270)) {
                for (flips in 0 until 4) {
                    val edits = PictureEdits(rotationDegrees = turn, flippedHorizontally = flips and 1 != 0, flippedVertically = flips and 2 != 0)
                    val combined = EditGeometry.combine(orientation, edits)
                    val edited = EditGeometry(6, 4, orientation, edits).storedToOutput
                    val tagged = EditGeometry.orientationMatrix(6, 4, combined)
                    for (corner in listOf(Offset(0f, 0f), Offset(6f, 0f), Offset(6f, 4f), Offset(1f, 3f))) {
                        assertEquals(tagged.map(corner), edited.map(corner), "$orientation then $edits is $combined")
                    }
                }
            }
        }
    }

    @Test
    fun aCropKeepsItsShareOfTheTurnedPicture() {
        val geometry = EditGeometry(160, 120, MediaOrientation.NORMAL, PictureEdits(rotationDegrees = 90, crop = Rect(0.25f, 0.5f, 0.75f, 1f)))
        assertEquals(60 to 80, geometry.outputWidth to geometry.outputHeight)
        // The upright picture's bottom left corner turns to the top left, then the crop moves it.
        assertEquals(Offset(-30f, -80f), geometry.uprightToOutput.map(Offset(0f, 120f)))
    }

    @Test
    fun straighteningTurnsAboutTheMiddleWithinTheSameFrame() {
        val geometry = EditGeometry(160, 120, MediaOrientation.NORMAL, PictureEdits(straightenDegrees = 30f))
        assertEquals(160 to 120, geometry.outputWidth to geometry.outputHeight)
        val middle = geometry.uprightToOutput.map(Offset(80f, 60f))
        assertTrue(abs(middle.x - 80f) < 1e-3 && abs(middle.y - 60f) < 1e-3, "$middle")
    }

    @Test
    fun aPerspectiveMakesItsCornersThePictures() {
        val corners = PerspectiveCorners(Offset(0.1f, 0.2f), Offset(0.8f, 0.1f), Offset(0.9f, 0.9f), Offset(0.2f, 0.8f))
        val geometry = EditGeometry(1000, 800, MediaOrientation.NORMAL, PictureEdits(perspective = corners))
        val pixels = corners.toPixels(1000f, 800f)
        val expected = listOf(
            Offset(0f, 0f), Offset(geometry.outputWidth.toFloat(), 0f),
            Offset(geometry.outputWidth.toFloat(), geometry.outputHeight.toFloat()), Offset(0f, geometry.outputHeight.toFloat()),
        )
        for (i in 0 until 4) {
            val mapped = geometry.uprightToOutput.map(Offset(pixels[i * 2], pixels[i * 2 + 1]))
            assertTrue(abs(mapped.x - expected[i].x) < 0.01f && abs(mapped.y - expected[i].y) < 0.01f, "corner $i: $mapped")
        }
    }

    @Test
    fun aPageSeenStraightOnKeepsItsProportions() {
        // An A4 page, 210 wide and 297 high, filling the middle of a picture, straight on.
        val width = 2000f
        val height = 3000f
        val page = floatArrayOf(400f, 400f, 1450f, 400f, 1450f, 1885f, 400f, 1885f)
        val (pageWidth, pageHeight) = Perspective.outputSize(page, width, height)
        assertEquals(210.0 / 297.0, pageWidth / pageHeight.toDouble(), 0.002)
    }

    @Test
    fun aMatrixUndoesItself() {
        val matrix = Matrix3.rotate(17.0, 3.0, 4.0).then(Matrix3.scale(2.0, 0.5)).then(Matrix3.translate(5.0, -2.0))
        val inverse = assertNotNull(matrix.inverse())
        val point = Offset(12f, -7f)
        val back = inverse.map(matrix.map(point))
        assertTrue(abs(back.x - point.x) < 1e-3 && abs(back.y - point.y) < 1e-3, "$back")
        assertNull(Matrix3.scale(0.0, 1.0).inverse())
    }

    @Test
    fun editsRefuseWhatCantBeMade() {
        assertFailsWith<IllegalArgumentException> { PictureEdits(rotationDegrees = 45) }
        assertFailsWith<IllegalArgumentException> { PictureEdits(straightenDegrees = 46f) }
        assertFailsWith<IllegalArgumentException> { PictureEdits(crop = Rect(-0.1f, 0f, 1f, 1f)) }
        assertFailsWith<IllegalArgumentException> { PictureEdits(crop = Rect(0.5f, 0f, 0.5f, 1f)) }
        // Anticlockwise, crossed and thin corners can't be squared up.
        assertFailsWith<IllegalArgumentException> {
            PerspectiveCorners(Offset(0f, 0f), Offset(0f, 1f), Offset(1f, 1f), Offset(1f, 0f))
        }
        assertFailsWith<IllegalArgumentException> {
            PerspectiveCorners(Offset(0f, 0f), Offset(1f, 1f), Offset(1f, 0f), Offset(0f, 1f))
        }
        assertFailsWith<IllegalArgumentException> {
            PerspectiveCorners(Offset(0f, 0f), Offset(1f, 0f), Offset(1f, 0.0001f), Offset(0f, 0.0001f))
        }
        assertFailsWith<IllegalArgumentException> {
            PerspectiveCorners(Offset(0f, 0f), Offset(1.5f, 0f), Offset(1f, 1f), Offset(0f, 1f))
        }
    }

    @Test
    fun editsAreValuesThatKeepTheirOwnColourMatrix() {
        val matrix = ColorMatrix().apply { setToSaturation(0f) }
        val edits = PictureEdits(rotationDegrees = 90, colorMatrix = matrix)
        assertEquals(PictureEdits(rotationDegrees = 90, colorMatrix = ColorMatrix().apply { setToSaturation(0f) }), edits)
        assertEquals(edits.hashCode(), edits.copy().hashCode())
        matrix.setToSaturation(1f)
        assertNotEquals(matrix.values.toList(), edits.colorMatrix!!.values.toList())
        edits.colorMatrix!!.values[0] = 9f
        assertNotEquals(9f, edits.colorMatrix!!.values[0])
        assertNotEquals(edits, edits.copy(flippedVertically = true))
        assertTrue(PictureEdits().isEmpty)
        assertTrue(edits.copy(colorMatrix = null).changesOnlyOrientation)
        assertTrue(!edits.changesOnlyOrientation)
    }

    @Test
    fun theDrawnMatrixLeavesAlphaAlone() {
        val values = FloatArray(20) { it.toFloat() }
        val drawn = assertNotNull(PictureEdits(colorMatrix = ColorMatrix(values)).drawnColorMatrix).values
        for (row in 0 until 3) {
            assertEquals(0f, drawn[row * 5 + 3], "alpha's share of row $row")
            for (column in listOf(0, 1, 2, 4)) assertEquals(values[row * 5 + column], drawn[row * 5 + column])
        }
        assertEquals(listOf(0f, 0f, 0f, 1f, 0f), drawn.slice(15 until 20))
    }
}
