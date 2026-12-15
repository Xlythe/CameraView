package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import okio.Buffer
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * What every platform's exports do with an HDR gain map and a motion photo's clip, the same on
 * each: the gain map is cut, turned, flipped and straightened as the picture is and is neutral
 * where the picture shows what the original didn't; the clip turns with the picture and is left
 * out of a crop, a flip, a straightening or a perspective. Each is read back by the platform's own
 * reader where it has one: ImageIO on iOS, and Android's decoder and camera-view's on Android.
 */
abstract class ExtrasContract {
    /** Runs [test] with this platform's pictures, in a folder of the test's own that goes after. */
    internal abstract fun withExtras(test: suspend ExtrasScene.() -> Unit)

    @Test
    fun aGainMapMovesWithThePicture() = withExtras {
        if (!readsGainMaps) return@withExtras
        val source = write("ultrahdr.jpg", ultraHdr())
        for ((name, edits) in EditContract.GEOMETRY + ("recoloured" to PictureEdits(colorMatrix = EditContract.SWAP_RED_AND_BLUE_AND_LIFT_GREEN))) {
            val started = TimeSource.Monotonic.markNow()
            val media = export(source, edits, "gain-${name.replace(' ', '-')}.jpg", MimeType.JPEG)
            report("gain map $name", "${started.elapsedNow().inWholeMilliseconds} ms")
            assertGainMap(media, edits, name)
        }
    }

    @Test
    fun whatTheOverlayCoversIsNeutral() = withExtras {
        if (!readsGainMaps) return@withExtras
        val source = write("ultrahdr.jpg", ultraHdr())
        val edits = PictureEdits(rotationDegrees = 90, overlay = overlay())
        assertGainMap(export(source, edits, "gain-overlay.jpg", MimeType.JPEG), edits, "overlaid")
    }

    @Test
    fun turnsAloneKeepTheGainMapAsItWas() = withExtras {
        if (!readsGainMaps) return@withExtras
        val source = write("ultrahdr.jpg", ultraHdr())
        for ((name, edits) in listOf("turned" to PictureEdits(rotationDegrees = 90), "flipped" to PictureEdits(flippedHorizontally = true))) {
            val media = export(source, edits, "gain-$name.jpg", MimeType.JPEG)
            assertGainMap(media, edits, name)
        }
    }

    @Test
    fun aFormatWithNoPlaceForThemHasNeither() = withExtras {
        val source = write("both.jpg", ultraHdrMotionPhoto())
        val media = export(source, PictureEdits(rotationDegrees = 90), "neither.png", MimeType.PNG)
        if (readsGainMaps) assertNull(gainMapOf(pathOf(media)), "a PNG's gain map")
        assertNull(clipOf(pathOf(media)), "a PNG's clip")
    }

    @Test
    fun aHeifKeepsTheGainMapWherePlatformWritesOne() = withExtras {
        if (!readsGainMaps || MimeType.HEIC !in platform.formats()) return@withExtras
        val source = write("ultrahdr.jpg", ultraHdr())
        val edits = PictureEdits(rotationDegrees = 90, crop = Rect(0f, 0f, 0.5f, 1f))
        val media = export(source, edits, "gain.heic", MimeType.HEIC)
        if (heifKeepsGainMap) assertGainMap(media, edits, "HEIF") else assertNull(gainMapOf(pathOf(media)), "a HEIF's gain map")
    }

    @Test
    fun aMotionPhotosClipTurnsWithThePicture() = withExtras {
        val source = write("motion.jpg", motionPhoto())
        for ((name, edits) in listOf(
            "drawn again" to PictureEdits(rotationDegrees = 90, colorMatrix = EditContract.SWAP_RED_AND_BLUE_AND_LIFT_GREEN),
            "tagged" to PictureEdits(rotationDegrees = 270),
            "recoloured" to PictureEdits(colorMatrix = EditContract.SWAP_RED_AND_BLUE_AND_LIFT_GREEN),
            "overlaid" to PictureEdits(overlay = overlay()),
        )) {
            val media = export(source, edits, "motion-${name.replace(' ', '-')}.jpg", MimeType.JPEG)
            val clip = assertNotNull(clipOf(pathOf(media)), "$name: no clip")
            assertEquals(edits.rotationDegrees, EditedExtras.rotationOf(clip), "$name: the clip's turn")
            if (exactClips) assertEquals(ExtrasCorpus.CLIP.size, clip.size, "$name: the clip's size")
            assertEquals(PRESENTATION_US, PictureExtras.read(read(pathOf(media))).clip?.presentationUs, "$name: where the still is")
            assertTrue(platform.decode(pathOf(media), MimeType.JPEG, null).width > 0, "$name: the picture decodes")
        }
    }

    @Test
    fun aClipThatCantFollowTheEditIsLeftOut() = withExtras {
        val source = write("motion.jpg", motionPhoto())
        for ((name, edits) in listOf(
            "cropped" to PictureEdits(crop = Rect(0f, 0f, 0.5f, 1f)),
            "flipped" to PictureEdits(flippedHorizontally = true),
            "flipped and turned" to PictureEdits(rotationDegrees = 90, flippedVertically = true),
            "straightened" to PictureEdits(straightenDegrees = 5f),
            "squared up" to PictureEdits(perspective = EditContract.EVERYTHING.perspective),
        )) {
            val media = export(source, edits, "no-motion-${name.replace(' ', '-')}.jpg", MimeType.JPEG)
            val written = read(pathOf(media))
            assertNull(clipOf(pathOf(media)), "$name: a clip")
            val xmp = PictureExtras.read(written).xmp
            assertNull(xmp?.get(XmpPacket.NS_CAMERA, "MotionPhoto"), "$name: the XMP still claims a clip")
            assertTrue(xmp == null || xmp.directory().none { it["Semantic"] == "MotionPhoto" }, "$name: the directory still lists a clip")
            assertFalse(written.contains(ExtrasCorpus.CLIP.copyOfRange(0, CLIP_SIGNATURE_BYTES)), "$name: the clip's still in the file")
        }
    }

    @Test
    fun aHeifMotionPhotoKeepsItsClip() = withExtras {
        if (MimeType.HEIC !in platform.formats()) return@withExtras
        val source = write("motion.jpg", motionPhoto())
        val media = export(source, PictureEdits(rotationDegrees = 90), "motion.heic", MimeType.HEIC)
        val clip = assertNotNull(clipOf(pathOf(media)), "no clip in the HEIF")
        assertEquals(90, EditedExtras.rotationOf(clip), "the clip's turn")
        assertTrue(platform.decode(pathOf(media), MimeType.HEIC, null).width > 0, "the HEIF decodes")
        val exif = assertNotNull(heifExif(read(pathOf(media))), "the HEIF's EXIF")
        assertNotNull(exif.field(exif.gps, 2), "the HEIF's latitude")
    }

    @Test
    fun anUltraHdrMotionPhotoKeepsBoth() = withExtras {
        val source = write("both.jpg", ultraHdrMotionPhoto())
        val edits = PictureEdits(rotationDegrees = 90, colorMatrix = EditContract.SWAP_RED_AND_BLUE_AND_LIFT_GREEN)
        val media = export(source, edits, "both-out.jpg", MimeType.JPEG)
        val clip = assertNotNull(clipOf(pathOf(media)), "no clip")
        assertEquals(90, EditedExtras.rotationOf(clip), "the clip's turn")
        if (readsGainMaps) assertGainMap(media, edits, "with a clip")
        val exif = assertNotNull(ExifBlock.fromPicture(read(pathOf(media))), "no EXIF")
        assertNotNull(exif.field(exif.gps, 2), "the latitude")
        if (exactClips) assertContentEquals(EditedExtras.turned(ExtrasCorpus.CLIP, 90), clip, "the clip, turned and otherwise as it was")
    }

    @Test
    fun aLargeUltraHdrPictureExportsWithItsGainMap() = withExtras {
        val large = largeUltraHdr()
        for ((name, edits) in listOf("turned" to PictureEdits(rotationDegrees = 90), "everything" to EditContract.EVERYTHING)) {
            val started = TimeSource.Monotonic.markNow()
            val media = export(large, edits, "large-$name.jpg", MimeType.JPEG)
            report("export 12 MP Ultra HDR $name", "${started.elapsedNow().inWholeMilliseconds} ms")
            if (!readsGainMaps) continue
            val gains = assertNotNull(gainMapOf(pathOf(media)), "$name: no gain map").turned(media.orientation)
            val geometry = EditGeometry(EditContract.LARGE_WIDTH, EditContract.LARGE_HEIGHT, MediaOrientation.NORMAL, edits)
            val width = (geometry.outputWidth * LARGE_GAIN_SCALE).roundHalfUp()
            val height = (geometry.outputHeight * LARGE_GAIN_SCALE).roundHalfUp()
            assertTrue(abs(gains.width - width) <= 1 && abs(gains.height - height) <= 1, "$name: a ${gains.width}x${gains.height} gain map, not ${width}x$height")
        }
    }

    /**
     * A 4000x3000 Ultra HDR JPEG, as a phone's camera takes one: the blocks drawn large, with the
     * corpus's gain map drawn at a quarter of that, in colour, and its metadata.
     */
    private suspend fun ExtrasScene.largeUltraHdr(): String {
        val small = pixels(platform.decode(write("blocks.jpg", EditCorpus.JPEG), MimeType.JPEG, null))
        val primary = file("large-primary.jpg")
        exporter.export(media(write("large.png", small.scaledPng(EditContract.LARGE_WIDTH, EditContract.LARGE_HEIGHT)), MimeType.PNG), PictureEdits(), MediaDestination.File(primary), MimeType.JPEG)
        val quadrants = Pixels(2, 2, IntArray(4) { 0xFF shl 24 or QUADRANTS[it] * 0x010101 })
        val gainMap = file("large-gain-map.jpg")
        val gainWidth = (EditContract.LARGE_WIDTH * LARGE_GAIN_SCALE).roundHalfUp()
        val gainHeight = (EditContract.LARGE_HEIGHT * LARGE_GAIN_SCALE).roundHalfUp()
        exporter.export(media(write("large-gain-map.png", quadrants.scaledPng(gainWidth, gainHeight)), MimeType.PNG), PictureEdits(), MediaDestination.File(gainMap), MimeType.JPEG)
        val corpus = PictureExtras.read(ultraHdr())
        val part = assertNotNull(corpus.gainMap)
        return write("large-ultrahdr.jpg", PictureExtras.writeJpeg(read(primary), corpus.xmp, read(gainMap) to part, null))
    }

    /** Exports [path], a JPEG, with [edits] to a file called [name] as [format]. */
    private suspend fun ExtrasScene.export(path: String, edits: PictureEdits, name: String, format: MimeType): Media {
        val target = file(name)
        val media = exporter.export(media(path, MimeType.JPEG), edits, MediaDestination.File(target), format)
        assertEquals(target, pathOf(media))
        return media
    }

    /**
     * Checks the gain map of [media], an export of the corpus with [edits], is the size the edit
     * says and holds, at every point that isn't near an edge, the quadrant the geometry puts
     * there, or the neutral value outside the picture or under the overlay.
     */
    private suspend fun ExtrasScene.assertGainMap(media: Media, edits: PictureEdits, label: String) {
        val gains = assertNotNull(gainMapOf(pathOf(media)), "$label: no gain map").turned(media.orientation)
        val geometry = EditGeometry(EditContract.PATTERN_WIDTH, EditContract.PATTERN_HEIGHT, MediaOrientation.NORMAL, edits)
        val width = maxOf(1, (geometry.outputWidth * GAIN_SCALE).roundHalfUp())
        val height = maxOf(1, (geometry.outputHeight * GAIN_SCALE).roundHalfUp())
        assertTrue(abs(gains.width - width) <= 1 && abs(gains.height - height) <= 1, "$label: a ${gains.width}x${gains.height} gain map, not ${width}x$height")
        val toUpright = assertNotNull(geometry.uprightToOutput.inverse())
        var checked = 0
        val wrong = mutableListOf<String>()
        for (y in 0 until gains.height) {
            for (x in 0 until gains.width) {
                val (u, v) = toUpright.map((x + 0.5) * geometry.outputWidth / gains.width, (y + 0.5) * geometry.outputHeight / gains.height)
                val expected = expectedGain(u, v, edits) ?: continue
                checked++
                val actual = gains[x, y] shr 16 and 0xFF
                if (abs(actual - expected) > GAIN_TOLERANCE) wrong += "($x, $y) from (${u.toInt()}, ${v.toInt()}): $actual, not $expected"
            }
        }
        assertTrue(checked > 10, "$label: only $checked points to check")
        assertTrue(wrong.isEmpty(), "$label: ${wrong.size} of $checked gains wrong, such as ${wrong.take(4)}")
        report("gain map $label", "${gains.width}x${gains.height}, $checked points as the geometry says")
    }

    /**
     * The gain at (u, v) of the upright picture, or null where it's too near an edge to say: the
     * quadrant's, or neutral outside the picture or under the overlay.
     */
    private fun expectedGain(u: Double, v: Double, edits: PictureEdits): Int? {
        val margin = GAIN_MARGIN
        val w = EditContract.PATTERN_WIDTH.toDouble()
        val h = EditContract.PATTERN_HEIGHT.toDouble()
        if (u < -margin || v < -margin || u > w + margin || v > h + margin) return NEUTRAL
        if (u < margin || v < margin || u > w - margin || v > h - margin) return null
        if (abs(u - w / 2) < margin || abs(v - h / 2) < margin) return null
        if (edits.overlay != null) return if (u > w / 2) NEUTRAL else QUADRANTS[(if (v < h / 2) 0 else 2)]
        return QUADRANTS[(if (v < h / 2) 0 else 2) + (if (u < w / 2) 0 else 1)]
    }

    /** An overlay covering the right half of the picture, opaque, and nothing on the left. */
    private fun overlay(): ImageBitmap {
        val overlay = ImageBitmap(EditContract.PATTERN_WIDTH, EditContract.PATTERN_HEIGHT)
        Canvas(overlay).drawRect(
            Rect(EditContract.PATTERN_WIDTH / 2f, 0f, EditContract.PATTERN_WIDTH.toFloat(), EditContract.PATTERN_HEIGHT.toFloat()),
            Paint().apply { color = Color(EditContract.OVERLAY) },
        )
        return overlay
    }

    internal companion object {
        /** The gain map's size against the picture's. */
        const val GAIN_SCALE = 0.5

        /** The large picture's gain map's size against the picture's, as phones write them. */
        const val LARGE_GAIN_SCALE = 0.25

        /** The gain map's quadrants: top left, top right, bottom left, bottom right. */
        val QUADRANTS = intArrayOf(20, 140, 200, 250)

        /** The value that leaves brightness alone, for gains from half to four times. */
        const val NEUTRAL = 85

        /** How far a gain may be from what's expected, for JPEG's loss and filtering. */
        const val GAIN_TOLERANCE = 14

        /** How near an edge, in the picture's pixels, a gain is too near to say. */
        const val GAIN_MARGIN = 9.0

        /** Where in the clip the corpus's still is, in microseconds. */
        const val PRESENTATION_US = 1_500_000L

        /** How much of the start of the clip, its first box and more, shows it's in a file. */
        const val CLIP_SIGNATURE_BYTES = 64

        /** Whether [part] is somewhere in this. */
        fun ByteArray.contains(part: ByteArray): Boolean =
            (0..size - part.size).any { at -> part.indices.all { this[at + it] == part[it] } }

        /** The corpus's Ultra HDR picture with the edit contract's EXIF, location and all. */
        fun ultraHdr(): ByteArray = ExifBlock.withExif(ExtrasCorpus.ULTRA_HDR, ExifBlock.tiffIn(EditCorpus.JPEG)!!)

        /** The edit contract's blocks as a motion photo of the corpus's clip, as Google's cameras write one. */
        fun motionPhoto(): ByteArray = withXmp(EditCorpus.JPEG, motionXmp(gainMapLength = null)) + ExtrasCorpus.CLIP

        /** [ultraHdr] as a motion photo, the directory listing its gain map and then the clip. */
        fun ultraHdrMotionPhoto(): ByteArray {
            val picture = ultraHdr()
            val gainMap = assertNotNull(PictureExtras.read(picture).gainMap).jpeg.size
            return withXmp(picture, motionXmp(gainMapLength = gainMap)) + ExtrasCorpus.CLIP
        }

        /** Motion photo XMP, written out as Google's cameras write it. */
        private fun motionXmp(gainMapLength: Int?): String {
            val gainMap = gainMapLength?.let {
                "<rdf:li rdf:parseType=\"Resource\"><Container:Item Item:Mime=\"image/jpeg\" Item:Semantic=\"GainMap\" Item:Length=\"$it\"/></rdf:li>"
            } ?: ""
            return "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
                "<rdf:Description rdf:about=\"\" xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\" " +
                "xmlns:Container=\"http://ns.google.com/photos/1.0/container/\" xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\" " +
                (if (gainMapLength != null) "xmlns:hdrgm=\"http://ns.adobe.com/hdr-gain-map/1.0/\" hdrgm:Version=\"1.0\" " else "") +
                "GCamera:MotionPhoto=\"1\" GCamera:MotionPhotoVersion=\"1\" GCamera:MotionPhotoPresentationTimestampUs=\"$PRESENTATION_US\">" +
                "<Container:Directory><rdf:Seq>" +
                "<rdf:li rdf:parseType=\"Resource\"><Container:Item Item:Mime=\"image/jpeg\" Item:Semantic=\"Primary\" Item:Length=\"0\" Item:Padding=\"0\"/></rdf:li>" +
                gainMap +
                "<rdf:li rdf:parseType=\"Resource\"><Container:Item Item:Mime=\"video/mp4\" Item:Semantic=\"MotionPhoto\" Item:Length=\"${ExtrasCorpus.CLIP.size}\" Item:Padding=\"0\"/></rdf:li>" +
                "</rdf:Seq></Container:Directory></rdf:Description></rdf:RDF></x:xmpmeta>"
        }

        /**
         * [jpeg] with [xmp] as its XMP segment, in place of the one it had or after its EXIF,
         * written out byte by byte rather than by the code under test.
         */
        private fun withXmp(jpeg: ByteArray, xmp: String): ByteArray {
            val id = "http://ns.adobe.com/xap/1.0/\u0000".encodeToByteArray()
            val payload = id + xmp.encodeToByteArray()
            val segment = byteArrayOf(-1, 0xE1.toByte(), ((payload.size + 2) shr 8).toByte(), (payload.size + 2).toByte()) + payload
            var at = 2
            var insertAt = -1
            var replaceEnd = -1
            while (at + 4 <= jpeg.size && jpeg[at] == (-1).toByte()) {
                val marker = jpeg[at + 1].toInt() and 0xFF
                if (marker == 0xDA) break
                val end = at + 2 + (((jpeg[at + 2].toInt() and 0xFF) shl 8) or (jpeg[at + 3].toInt() and 0xFF))
                val isXmp = marker == 0xE1 && jpeg.copyOfRange(at + 4, minOf(end, at + 4 + id.size)).contentEquals(id)
                val isExif = marker == 0xE1 && jpeg.copyOfRange(at + 4, at + 8).decodeToString() == "Exif"
                if (isXmp) {
                    insertAt = at
                    replaceEnd = end
                    break
                }
                if (marker == 0xE0 || isExif) insertAt = end
                at = end
            }
            val out = Buffer()
            out.write(jpeg, 0, insertAt)
            out.write(segment)
            val rest = if (replaceEnd >= 0) replaceEnd else insertAt
            out.write(jpeg, rest, jpeg.size - rest)
            return out.readByteArray()
        }
    }
}

/** A platform's pictures, for [ExtrasContract], with its own readers of what pictures carry. */
internal interface ExtrasScene : EditScene {
    /** Whether the platform reads gain maps, as Android has since 14. */
    val readsGainMaps: Boolean

    /** Whether a HEIF the platform writes keeps the gain map. */
    val heifKeepsGainMap: Boolean

    /** Whether the platform's clips come out as they went in but for their turn, byte for byte. */
    val exactClips: Boolean

    /** The gain map the platform's own reader finds in the picture at [path], stored as the picture is, or null. */
    suspend fun gainMapOf(path: String): Pixels?

    /** The motion photo's clip the platform's own reader finds in the picture at [path], or null. */
    fun clipOf(path: String): ByteArray?

    /** The EXIF in [heif], a HEIF the platform wrote, or null. */
    fun heifExif(heif: ByteArray): ExifBlock? = HeifExif.tiffIn(heif)?.let { ExifBlock.read(it) }
}

/** [EditScene] [scene] with the platform's readers of what pictures carry. */
internal class TestExtrasScene(
    /** The scene this adds to. */
    private val scene: TestEditScene,
    override val readsGainMaps: Boolean,
    override val heifKeepsGainMap: Boolean,
    override val exactClips: Boolean,
    /** The platform's reader of gain maps. */
    private val gainMaps: suspend ExtrasScene.(String) -> Pixels?,
    /** The platform's reader of motion photos' clips. */
    private val clips: ExtrasScene.(String) -> ByteArray?,
) : ExtrasScene, EditScene by scene {
    override suspend fun gainMapOf(path: String): Pixels? = gainMaps(path)

    override fun clipOf(path: String): ByteArray? = clips(path)

    /** Deletes the scene's folder. */
    fun close() = scene.close()
}

/** A value rounded half up, as [EditGeometry] rounds sizes. */
private fun Double.roundHalfUp(): Int = kotlin.math.floor(this + 0.5).toInt()
