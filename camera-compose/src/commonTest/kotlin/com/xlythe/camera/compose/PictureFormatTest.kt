package com.xlythe.camera.compose

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** What each picture format is written as, and what a phone's PNG keeps of its JPEG. */
class PictureFormatTest {
    @Test
    fun eachFormatIsWrittenAsItsOwnType() {
        assertEquals(
            listOf(MimeType.JPEG, MimeType.HEIC, MimeType.PNG, MimeType.DNG, MimeType.JPEG),
            PictureFormat.entries.map { it.mimeType })
    }

    @Test
    fun anUprightPngMadeFromATurnedJpegKeepsItsExifMarkedUpright() {
        val turned = ExifBlock.withExif(
            EditCorpus.JPEG,
            assertNotNull(ExifBlock.fromPicture(EditCorpus.JPEG)).reoriented(MediaOrientation.ROTATE_90))
        assertEquals(6, exifOrientationOf(turned))
        // A PNG whose own EXIF says something else, which the JPEG's replaces.
        val other = assertNotNull(ExifBlock.fromPicture(EditCorpus.PNG)).reoriented(MediaOrientation.ROTATE_180)
        val png = uprightPngWithExifOf(turned, ExifBlock.withExif(EditCorpus.PNG, other), 120, 160)
        val exif = assertNotNull(ExifBlock.fromPicture(png))
        val before = assertNotNull(ExifBlock.fromPicture(turned))
        assertEquals(before.gps.map { it.tag to it.value.toList() }, exif.gps.map { it.tag to it.value.toList() })
        assertEquals(1L, exif.number(exif.primary, ExifBlock.TAG_ORIENTATION))
        assertEquals(120L, exif.number(exif.exif, ExifBlock.TAG_PIXEL_X_DIMENSION))
        assertEquals(160L, exif.number(exif.exif, ExifBlock.TAG_PIXEL_Y_DIMENSION))
        assertEquals(1, exifOrientationOf(ByteArray(0)), "none said is upright")
    }
}
