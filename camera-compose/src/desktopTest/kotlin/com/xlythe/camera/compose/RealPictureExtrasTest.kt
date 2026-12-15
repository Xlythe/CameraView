package com.xlythe.camera.compose

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [PictureExtras] on pictures other software wrote, which camera-view's own tests read too: a
 * Pixel's and a Samsung's motion photos, and gain maps from libultrahdr, libavif and Skia,
 * Apple's among them.
 */
class RealPictureExtrasTest {
    @Test
    fun aPixelsMotionPhotoHasItsClip() {
        val file = media("androidx_pixel-motion-photo-without-exif-shortened.jpg")
        val extras = PictureExtras.read(file)
        val clip = assertNotNull(extras.clip)
        assertEquals("ftyp", clip.mp4.copyOfRange(4, 8).decodeToString())
        assertEquals(extras.xmp?.directory()?.last()?.get("Length"), clip.mp4.size.toString())
        assertEquals(file.size - clip.mp4.size, clip.cutAt)
        assertEquals(0, EditedExtras.rotationOf(clip.mp4)?.rem(90))
    }

    @Test
    fun aMotionPhotoWhoseClipWasCutOffHasNone() {
        assertNull(PictureExtras.read(media("androidx_pixel-motion-photo-video-removed-shortened.jpg")).clip)
    }

    @Test
    fun aSamsungMotionPhotoHasItsClipInItsTrailer() {
        // Shortened, so its trailer's directory no longer points to its records; its XMP still
        // says where the clip is.
        val file = media("androidx_ss-motion-photo-shortened.jpg")
        val clip = assertNotNull(PictureExtras.read(file).clip)
        assertEquals("ftyp", clip.mp4.copyOfRange(4, 8).decodeToString())
        val start = file.size - 2582
        assertEquals(start, file.indexOf("ftyp") - 4)
        assertEquals(file.indexOf("SEFH") - start, clip.mp4.size, "the clip ends where the trailer's directory starts")
        assertEquals(file.indexOf("MotionPhoto_Data") - 8, clip.cutAt, "the record in front of the clip is cut off with it")
    }

    /** Where [text] first is in this, or -1. */
    private fun ByteArray.indexOf(text: String): Int {
        val bytes = text.encodeToByteArray()
        return (0..size - bytes.size).firstOrNull { at -> bytes.indices.all { this[at + it] == bytes[it] } } ?: -1
    }

    @Test
    fun gainMapsAreFoundWhoeverWroteThem() {
        for ((name, ultraHdr) in listOf(
            "libavif_paris_exif_xmp_gainmap_littleendian.jpg" to true,
            "skia_gainmap_iso21496_1.jpg" to false,
            // Adobe's gain map XMP beside ISO 21496-1's, as Ultra HDR writes both.
            "skia_gainmap_iso21496_1_adobe_gcontainer.jpg" to true,
            "libultrahdr_apple_gainmap_new.jpg" to false,
            "libultrahdr_apple_gainmap_old.jpg" to false,
            // Adobe's gain map XMP in the gain map's own, under a prefix of Apple's.
            "libavif_apple_gainmap_v3.jpg" to true,
        )) {
            val gainMap = assertNotNull(PictureExtras.read(media(name)).gainMap, name)
            assertTrue(ExifBlock.isJpeg(gainMap.jpeg), name)
            assertEquals(ultraHdr, gainMap.ultraHdr, name)
        }
        assertNull(PictureExtras.read(media("skia_orientation_exif.jpg")).gainMap)
    }

    @Test
    fun aGainMapWrittenAgainIsTheOneThatWasRead() {
        for (name in listOf("libavif_paris_exif_xmp_gainmap_littleendian.jpg", "libultrahdr_apple_gainmap_new.jpg", "skia_gainmap_iso21496_1.jpg")) {
            val file = media(name)
            val extras = PictureExtras.read(file)
            val gainMap = assertNotNull(extras.gainMap, name)
            val clip = media("androidx_pixel-motion-photo-without-exif-shortened.jpg").let { assertNotNull(PictureExtras.read(it).clip).mp4 }
            val written = PictureExtras.withClip(file, extras.xmp, clip to 0L)
            val again = PictureExtras.read(written)
            assertContentEquals(gainMap.jpeg, assertNotNull(again.gainMap, name).jpeg, name)
            assertContentEquals(clip, assertNotNull(again.clip, name).mp4, name)
            assertFalse(PictureExtras.read(PictureExtras.withClip(written, again.xmp, null)).clip != null, name)
        }
    }

    /** A file of camera-view's test media. */
    private fun media(name: String): ByteArray = File("../camera-view/src/test/resources/media/$name").readBytes()
}
