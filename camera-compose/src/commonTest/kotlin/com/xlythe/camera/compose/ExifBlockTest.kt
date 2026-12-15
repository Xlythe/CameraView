package com.xlythe.camera.compose

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** EXIF read whole and written again, as an edited picture carries its original's. */
class ExifBlockTest {
    @Test
    fun readsEveryIfdOfTheCorpus() {
        val exif = assertNotNull(ExifBlock.fromPicture(EditCorpus.JPEG))
        assertEquals("CameraView", exif.field(exif.primary, 0x010F)?.let(exif::textOf))
        assertEquals(1L, exif.number(exif.primary, ExifBlock.TAG_ORIENTATION))
        assertEquals(20, exif.exif.size)
        assertEquals(9, exif.gps.size)
        assertEquals(160L, exif.number(exif.exif, ExifBlock.TAG_PIXEL_X_DIMENSION))
        val thumbnail = assertNotNull(exif.thumbnail)
        assertEquals(40 to 30, ExifBlock.jpegSize(thumbnail))
        assertEquals(160 to 120, ExifBlock.jpegSize(EditCorpus.JPEG))
        // The PNG carries the same block in its eXIf chunk.
        assertContentEquals(ExifBlock.tiffIn(EditCorpus.JPEG), ExifBlock.tiffIn(EditCorpus.PNG))
    }

    @Test
    fun anEditedBlockKeepsEveryFieldButItsOrientationSizeAndThumbnail() {
        val exif = assertNotNull(ExifBlock.fromPicture(EditCorpus.ORIENTED[5]))
        assertEquals(6L, exif.number(exif.primary, ExifBlock.TAG_ORIENTATION))
        val thumbnail = byteArrayOf(-1, -40, -1, -39)
        val edited = assertNotNull(ExifBlock.read(exif.edited(90, 50, thumbnail)))
        assertEquals(1L, edited.number(edited.primary, ExifBlock.TAG_ORIENTATION))
        assertEquals(90L, edited.number(edited.exif, ExifBlock.TAG_PIXEL_X_DIMENSION))
        assertEquals(50L, edited.number(edited.exif, ExifBlock.TAG_PIXEL_Y_DIMENSION))
        assertContentEquals(thumbnail, edited.thumbnail)
        assertSameFields(exif.primary, edited.primary, except = setOf(ExifBlock.TAG_ORIENTATION))
        assertSameFields(exif.exif, edited.exif, except = setOf(ExifBlock.TAG_PIXEL_X_DIMENSION, ExifBlock.TAG_PIXEL_Y_DIMENSION))
        assertSameFields(exif.gps, edited.gps, except = emptySet())

        // A picture that had no thumbnail gets none.
        val bare = assertNotNull(ExifBlock.read(assertNotNull(ExifBlock.read(exif.edited(90, 50, null))).edited(10, 10, thumbnail)))
        assertNull(bare.thumbnail)
    }

    @Test
    fun aReorientedBlockChangesItsOrientationAlone() {
        val exif = assertNotNull(ExifBlock.fromPicture(EditCorpus.JPEG))
        val turned = assertNotNull(ExifBlock.read(exif.reoriented(MediaOrientation.ROTATE_270)))
        assertEquals(8L, turned.number(turned.primary, ExifBlock.TAG_ORIENTATION))
        assertSameFields(exif.primary, turned.primary, except = setOf(ExifBlock.TAG_ORIENTATION))
        assertSameFields(exif.exif, turned.exif, except = emptySet())
        assertContentEquals(exif.thumbnail, turned.thumbnail)
        val fresh = assertNotNull(ExifBlock.read(ExifBlock.empty().reoriented(MediaOrientation.TRANSPOSE)))
        assertEquals(5L, fresh.number(fresh.primary, ExifBlock.TAG_ORIENTATION))
    }

    @Test
    fun aLittleEndianBlockStaysLittleEndian() {
        // II, 42, the IFD at 8: Orientation 6, and Make "Test", which is too long for its entry.
        val tiff = byteArrayOf(
            0x49, 0x49, 42, 0, 8, 0, 0, 0,
            2, 0,
            0x0F, 0x01, 2, 0, 5, 0, 0, 0, 38, 0, 0, 0,
            0x12, 0x01, 3, 0, 1, 0, 0, 0, 6, 0, 0, 0,
            0, 0, 0, 0,
            0x54, 0x65, 0x73, 0x74, 0,
        )
        val exif = assertNotNull(ExifBlock.read(tiff))
        assertEquals(6L, exif.number(exif.primary, ExifBlock.TAG_ORIENTATION))
        val written = exif.reoriented(MediaOrientation.NORMAL)
        assertEquals(0x49, written[0].toInt())
        val back = assertNotNull(ExifBlock.read(written))
        assertEquals(1L, back.number(back.primary, ExifBlock.TAG_ORIENTATION))
        assertEquals("Test", back.field(back.primary, 0x010F)?.let(back::textOf))
    }

    @Test
    fun aJpegGetsOneExifSegmentInPlaceOfItsOld() {
        val exif = assertNotNull(ExifBlock.fromPicture(EditCorpus.JPEG))
        val tiff = exif.reoriented(MediaOrientation.ROTATE_90)
        val jpeg = ExifBlock.withExif(EditCorpus.JPEG, tiff)
        assertContentEquals(tiff, ExifBlock.tiffIn(jpeg))
        assertEquals(1, occurrences(jpeg, ExifBlock.EXIF_PREFIX))
        assertEquals(160 to 120, ExifBlock.jpegSize(jpeg))
        // Everything after the old segment is as it was.
        val oldEnd = EditCorpus.JPEG.size - indexAfterExif(EditCorpus.JPEG)
        assertContentEquals(EditCorpus.JPEG.copyOfRange(EditCorpus.JPEG.size - oldEnd, EditCorpus.JPEG.size), jpeg.copyOfRange(jpeg.size - oldEnd, jpeg.size))
    }

    @Test
    fun aPngGetsOneCheckedExifChunkBeforeItsPixels() {
        val tiff = assertNotNull(ExifBlock.fromPicture(EditCorpus.PNG)).reoriented(MediaOrientation.ROTATE_180)
        val png = ExifBlock.withExif(EditCorpus.PNG, tiff)
        assertContentEquals(tiff, ExifBlock.tiffIn(png))
        assertEquals(1, occurrences(png, "eXIf".encodeToByteArray()))
        val exifAt = indexOf(png, "eXIf".encodeToByteArray())
        assertTrue(exifAt < indexOf(png, "IDAT".encodeToByteArray()))
        val crcAt = exifAt + 4 + tiff.size
        val crc = (0 until 4).fold(0L) { value, i -> (value shl 8) or (png[crcAt + i].toLong() and 0xFF) }
        assertEquals(ExifBlock.crc32(png.copyOfRange(exifAt, crcAt)), crc)
    }

    @Test
    fun damagedBlocksReadAsNone() {
        val random = Random(11)
        repeat(200) { assertNull(ExifBlock.read(random.nextBytes(random.nextInt(0, 300)).also { if (it.size > 1) it[0] = 0x4D })) }
        val tiff = assertNotNull(ExifBlock.tiffIn(EditCorpus.JPEG))
        // Cut short, or with its IFD pointing past its end, a block is read as far as it holds or not at all.
        for (size in listOf(4, 9, 40, 200, tiff.size - 1)) ExifBlock.read(tiff.copyOf(size))
        val pointingAway = tiff.copyOf().also { it[4] = 0x7F }
        assertNull(ExifBlock.read(pointingAway))
        assertNull(ExifBlock.fromPicture(byteArrayOf(1, 2, 3)))
    }

    /** Checks [after] holds the same fields as [before], other than [except]. */
    private fun assertSameFields(before: List<ExifField>, after: List<ExifField>, except: Set<Int>) {
        val kept = before.filter { it.tag !in except }
        for (field in kept) {
            val written = assertNotNull(after.firstOrNull { it.tag == field.tag }, "tag ${field.tag.toString(16)} went")
            assertEquals(field.type, written.type)
            assertEquals(field.count, written.count)
            assertContentEquals(field.value, written.value, "tag ${field.tag.toString(16)}")
        }
        assertEquals(kept.size, after.count { it.tag !in except })
    }

    private fun indexOf(bytes: ByteArray, part: ByteArray): Int =
        (0..bytes.size - part.size).first { at -> part.indices.all { bytes[at + it] == part[it] } }

    private fun occurrences(bytes: ByteArray, part: ByteArray): Int =
        (0..bytes.size - part.size).count { at -> part.indices.all { bytes[at + it] == part[it] } }

    /** Where the JPEG's EXIF segment ends. */
    private fun indexAfterExif(jpeg: ByteArray): Int {
        val at = indexOf(jpeg, ExifBlock.EXIF_PREFIX) - 4
        val length = ((jpeg[at + 2].toInt() and 0xFF) shl 8) or (jpeg[at + 3].toInt() and 0xFF)
        return at + 2 + length
    }
}
