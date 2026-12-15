package com.xlythe.camera.compose

import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.IntSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The preview of an edit, composed over a platform whose pictures are drawn by the test. */
@OptIn(ExperimentalTestApi::class)
class EditedPictureTest : PlatformTest() {
    @Test
    fun decodesOnlyTheDetailItsSpaceAndCropNeed() = runComposeUiTest {
        val platform = FakePictures(IntSize(4000, 3000))
        var edits by mutableStateOf(PictureEdits())
        setContent {
            CompositionLocalProvider(LocalPicturePlatform provides platform) {
                EditedPicture(platform.media, edits, Modifier.pixels(IntSize(400, 300)))
            }
        }
        waitForIdle()
        assertEquals(listOf(IntSize(400, 300)), platform.decodes)

        // A quarter of the picture fills the same space, so it needs twice the detail.
        edits = PictureEdits(crop = Rect(0.25f, 0.25f, 0.75f, 0.75f))
        waitForIdle()
        assertEquals(IntSize(800, 600), platform.decodes.last())

        // Turning it needs no more, so nothing's decoded again.
        edits = PictureEdits(rotationDegrees = 90)
        waitForIdle()
        assertEquals(2, platform.decodes.size)
    }

    @Test
    fun drawsTheEditedPictureWhereContentScaleSays() = runComposeUiTest {
        val platform = FakePictures(IntSize(40, 30))
        setContent {
            CompositionLocalProvider(LocalPicturePlatform provides platform) {
                EditedPicture(
                    platform.media,
                    PictureEdits(rotationDegrees = 90),
                    Modifier.pixels(IntSize(60, 40)).testTag(PICTURE),
                    contentScale = ContentScale.Fit,
                )
            }
        }
        waitForIdle()
        if (!composeDrawsPixels) return@runComposeUiTest
        val pixels = onNodeWithTag(PICTURE).captureToImage().toPixelMap()
        // Turned, the 40x30 picture is 30x40, fitted into the middle of 60x40: x from 15 to 45.
        assertEquals(Color.Transparent.toArgb(), pixels[5, 20].toArgb() and 0xFF000000.toInt())
        assertEquals(Color.Transparent.toArgb(), pixels[55, 20].toArgb() and 0xFF000000.toInt())
        // The picture's top left, red, turns to its top right; its top right, green, to its bottom right.
        assertClose(Color.Red, pixels[40, 5])
        assertClose(Color.Green, pixels[40, 35])
        assertClose(Color.Blue, pixels[20, 5])
        assertClose(Color.Yellow, pixels[20, 35])
    }

    private fun assertClose(expected: Color, actual: Color) {
        assertTrue(
            listOf(expected.red - actual.red, expected.green - actual.green, expected.blue - actual.blue).all { kotlin.math.abs(it) < 0.1f },
            "$actual, not $expected",
        )
    }

    private companion object {
        /** The preview's test tag. */
        const val PICTURE = "picture"
    }
}

/**
 * Pictures of a size, whose quarters are red at the top left, green at the top right, blue at the
 * bottom left and yellow at the bottom right, decoded at whatever size is asked.
 */
internal class FakePictures(
    /** The stored picture's size. */
    private val stored: IntSize,
) : PicturePlatform {
    override val io: MediaIo = MediaIo()

    /** A picture's media, whose file is never read. */
    val media: Media = Media(MediaSource.File("picture.jpg"), MimeType.JPEG, MediaOrientation.NORMAL, release = null)

    /** The sizes asked for, in order. */
    val decodes = mutableListOf<IntSize>()

    override suspend fun storedSize(path: String, mimeType: MimeType): IntSize = stored

    override suspend fun decode(path: String, mimeType: MimeType, size: IntSize?): ImageBitmap {
        val decoded = size ?: stored
        decodes += decoded
        val picture = clearPicture(decoded.width, decoded.height)
        if (!composeDrawsPixels) return picture
        val canvas = Canvas(picture)
        val halfWidth = decoded.width / 2f
        val halfHeight = decoded.height / 2f
        for ((rect, colour) in listOf(
            Rect(0f, 0f, halfWidth, halfHeight) to Color.Red,
            Rect(halfWidth, 0f, decoded.width.toFloat(), halfHeight) to Color.Green,
            Rect(0f, halfHeight, halfWidth, decoded.height.toFloat()) to Color.Blue,
            Rect(halfWidth, halfHeight, decoded.width.toFloat(), decoded.height.toFloat()) to Color.Yellow,
        )) {
            canvas.drawRect(rect, Paint().apply { color = colour })
        }
        return picture
    }

    override suspend fun formats(): Set<MimeType> = setOf(MimeType.JPEG)

    override suspend fun export(
        path: String,
        mimeType: MimeType,
        orientation: MediaOrientation,
        edits: PictureEdits,
        destination: MediaDestination,
        format: MimeType,
        quality: Int,
    ): Media = throw MediaException(MediaFailure.NotImplemented)
}

/** Exactly [size] pixels. */
@androidx.compose.runtime.Composable
private fun Modifier.pixels(size: IntSize): Modifier = with(LocalDensity.current) {
    requiredSize(size.width.toDp(), size.height.toDp())
}
