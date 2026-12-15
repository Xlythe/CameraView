package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ColorMatrix
import okio.Buffer
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PictureExtrasTest {
    @Test
    fun xmpReadsPropertiesByNamespaceWhateverTheirPrefix() {
        val xmp = assertNotNull(XmpPacket.parse(PACKET.encodeToByteArray()))
        assertEquals("1", xmp.get(XmpPacket.NS_CAMERA, "MotionPhoto"))
        assertEquals("1.0", xmp.get(XmpPacket.NS_HDR_GAIN_MAP, "Version"))
        assertEquals("A & B", xmp.get(DC, "creator"))
        assertEquals(listOf("first", "second"), xmp.values(DC, "subject"))
        assertNull(xmp.get(XmpPacket.NS_GPANO, "ProjectionType"))
        assertTrue(xmp.hasAny(XmpPacket.NS_HDR_GAIN_MAP))
    }

    @Test
    fun xmpChangesWhatItIsToldAndKeepsTheRest() {
        val xmp = assertNotNull(XmpPacket.parse(PACKET.encodeToByteArray()))
        xmp.set(XmpPacket.NS_GPANO, "GPano", "ProjectionType", "equirectangular \"<&>\"")
        xmp.remove(XmpPacket.NS_CAMERA, "MotionPhoto")
        xmp.remove(XmpPacket.NS_HDR_GAIN_MAP)
        val written = xmp.toBytes().decodeToString()
        val again = assertNotNull(XmpPacket.parse(written.encodeToByteArray()))
        assertEquals("equirectangular \"<&>\"", again.get(XmpPacket.NS_GPANO, "ProjectionType"))
        assertNull(again.get(XmpPacket.NS_CAMERA, "MotionPhoto"))
        assertFalse(again.hasAny(XmpPacket.NS_HDR_GAIN_MAP))
        assertEquals("A & B", again.get(DC, "creator"))
        assertTrue("<!-- kept -->" in written, written)
        assertTrue(written.startsWith("<?xpacket begin"), written)
    }

    @Test
    fun xmpDirectoryRoundTripsInEitherForm() {
        val xmp = XmpPacket.empty()
        val items = listOf(
            mapOf("Mime" to "image/jpeg", "Semantic" to "Primary"),
            mapOf("Mime" to "video/mp4", "Semantic" to "MotionPhoto", "Length" to "42", "Padding" to "0"),
        )
        xmp.setDirectory(items)
        assertEquals(items, assertNotNull(XmpPacket.parse(xmp.toBytes())).directory())
        // As ImageIO writes it: each item's fields as elements.
        val elements = assertNotNull(XmpPacket.parse(IMAGE_IO_DIRECTORY.encodeToByteArray()))
        assertEquals(listOf("Primary", "MotionPhoto"), elements.directory().map { it["Semantic"] })
        assertEquals("8", elements.directory()[1]["Padding"])
        assertEquals(listOf("-0.5", "-0.25"), elements.findAll(TONE_MAP, "GainMapMin"))
    }

    @Test
    fun aJpegsGainMapAndClipComeBackAsWritten() {
        val clip = mp4()
        val written = PictureExtras.writeJpeg(jpeg(1, exif = true), ultraHdrXmp(), gainMap() to part(), clip to 1234L)
        val extras = PictureExtras.read(written)
        val gainMap = assertNotNull(extras.gainMap)
        assertTrue(gainMap.ultraHdr)
        assertContentEquals(intArrayOf(85, 85, 85), gainMap.neutral)
        assertEquals(1, gainMap.segments.size)
        val read = assertNotNull(extras.clip)
        assertContentEquals(clip, read.mp4)
        assertEquals(1234L, read.presentationUs)
        assertEquals(written.size - clip.size, read.cutAt)
        val xmp = assertNotNull(extras.xmp)
        assertEquals("1", xmp.get(XmpPacket.NS_CAMERA, "MotionPhoto"))
        assertEquals("1.0", xmp.get(XmpPacket.NS_HDR_GAIN_MAP, "Version"))
        assertEquals(
            listOf("Primary" to null, "GainMap" to gainMap.jpeg.size.toString(), "MotionPhoto" to clip.size.toString()),
            xmp.directory().map { item -> item["Semantic"] to item["Length"].takeIf { item["Semantic"] != "Primary" } },
        )
        // The EXIF stays first, where readers look for it.
        assertNotNull(ExifBlock.tiffIn(written))
    }

    @Test
    fun aClipIsReplacedOrTakenOutWithWhatSaysItsThere() {
        val first = PictureExtras.writeJpeg(jpeg(1, exif = true), ultraHdrXmp(), gainMap() to part(), mp4() to 0L)
        val gainMap = assertNotNull(PictureExtras.read(first).gainMap).jpeg

        val without = PictureExtras.withClip(first, PictureExtras.read(first).xmp, null)
        val extras = PictureExtras.read(without)
        assertNull(extras.clip)
        assertNull(extras.xmp?.get(XmpPacket.NS_CAMERA, "MotionPhoto"))
        assertEquals(listOf("Primary", "GainMap"), extras.xmp?.directory()?.map { it["Semantic"] })
        assertContentEquals(gainMap, assertNotNull(extras.gainMap).jpeg)

        val other = mp4(extra = 100)
        val replaced = PictureExtras.read(PictureExtras.withClip(first, PictureExtras.read(first).xmp, other to 7L))
        assertContentEquals(other, assertNotNull(replaced.clip).mp4)
        assertContentEquals(gainMap, assertNotNull(replaced.gainMap).jpeg)
    }

    @Test
    fun withoutAGainMapItsXmpGoes() {
        val first = PictureExtras.writeJpeg(jpeg(1), ultraHdrXmp(), gainMap() to part(), null)
        val xmp = assertNotNull(PictureExtras.read(first).xmp)
        assertEquals(assertNotNull(PictureExtras.read(first).gainMap).jpeg.size.toString(), xmp.directory()[1]["Length"])
        val plain = PictureExtras.writeJpeg(jpeg(2), xmp, null, null)
        val extras = PictureExtras.read(plain)
        assertNull(extras.gainMap)
        assertFalse(extras.xmp?.hasAny(XmpPacket.NS_HDR_GAIN_MAP) ?: false)
        assertTrue(extras.xmp?.directory().isNullOrEmpty())
    }

    @Test
    fun aHeifCarriesItsClipInABoxOfItsOwn() {
        val heif = mp4(type = "heic")
        val clip = mp4()
        val xmp = assertNotNull(XmpPacket.parse(assertNotNull(PictureExtras.heifXmp(null, clip to 5L))))
        assertEquals("image/heic", xmp.directory().first()["Mime"])
        val file = PictureExtras.withHeifClip(heif, clip)
        val read = assertNotNull(PictureExtras.clipIn(file, xmp))
        assertContentEquals(clip, read.mp4)
        assertEquals(heif.size, read.cutAt)
        assertEquals("mpvd", file.copyOfRange(heif.size + 4, heif.size + 8).decodeToString())
    }

    @Test
    fun olderMicroVideosAndSamsungsTrailersAreRead() {
        val clip = mp4()
        val micro = XmpPacket.empty().apply {
            set(XmpPacket.NS_CAMERA, "GCamera", "MicroVideo", "1")
            set(XmpPacket.NS_CAMERA, "GCamera", "MicroVideoOffset", clip.size.toString())
        }
        assertContentEquals(clip, PictureExtras.clipIn(jpeg(1) + clip, micro)?.mp4)

        val picture = jpeg(1)
        val name = "MotionPhoto_Data".encodeToByteArray()
        val record = Buffer().apply {
            write(byteArrayOf(0, 0, 0x30, 0x0A))
            writeIntLe(name.size)
            write(name)
            write(clip)
        }.readByteArray()
        val directory = Buffer().apply {
            writeUtf8("SEFH")
            writeIntLe(107)
            writeIntLe(1)
            write(byteArrayOf(0, 0, 0x30, 0x0A))
            writeIntLe(record.size)
            writeIntLe(record.size)
        }.readByteArray()
        val samsung = picture + record + directory + Buffer().apply { writeIntLe(directory.size); writeUtf8("SEFT") }.readByteArray()
        val read = assertNotNull(PictureExtras.clipIn(samsung, null))
        assertContentEquals(clip, read.mp4)
        assertEquals(picture.size, read.cutAt)
    }

    @Test
    fun anIsoGainMapsNeutralComesFromItsMetadata() {
        val iso = isoSegment(
            byteArrayOf(0, 0, 0, 0, 0x08) + ints(1000, 0, 2000, -1000, 2000, 1000, 0, 0),
        )
        val part = PictureExtras.GainMapPart(ByteArray(0), listOf(iso), isoSegment(byteArrayOf(0, 0, 0, 0)), IntArray(3), ultraHdr = false)
        val written = PictureExtras.writeJpeg(jpeg(1), null, jpeg(9) to part, null)
        val gainMap = assertNotNull(PictureExtras.read(written).gainMap)
        assertFalse(gainMap.ultraHdr)
        assertContentEquals(intArrayOf(85, 85, 85), gainMap.neutral)
        assertNull(PictureExtras.read(written).xmp)
        assertEquals(0, PictureExtras.neutralOf(2.0, 1.0, 1.0))
        assertEquals(255, PictureExtras.neutralOf(-2.0, 0.0, 1.0))
    }

    @Test
    fun readingDamageNeverThrows() {
        val random = Random(3)
        repeat(200) {
            val bytes = byteArrayOf(-1, 0xD8.toByte()) + random.nextBytes(random.nextInt(0, 400))
            PictureExtras.read(bytes)
            PictureExtras.clipIn(bytes, XmpPacket.parse(random.nextBytes(64)))
        }
        val written = PictureExtras.writeJpeg(jpeg(1), null, gainMap() to part(), mp4() to 0L)
        for (cut in listOf(10, written.size / 3, written.size / 2, written.size - 9)) PictureExtras.read(written.copyOf(cut))
    }

    @Test
    fun aClipTurnsOnlyWhileItStillMatches() {
        assertEquals(0, EditedExtras.clipTurn(PictureEdits(colorMatrix = ANY_COLOUR)))
        assertEquals(90, EditedExtras.clipTurn(PictureEdits(rotationDegrees = 90)))
        assertEquals(180, EditedExtras.clipTurn(PictureEdits(flippedHorizontally = true, flippedVertically = true)))
        assertEquals(-1, EditedExtras.clipTurn(PictureEdits(flippedHorizontally = true)))
        assertEquals(-1, EditedExtras.clipTurn(PictureEdits(rotationDegrees = 90, flippedVertically = true)))
        assertEquals(-1, EditedExtras.clipTurn(PictureEdits(crop = Rect(0f, 0f, 0.5f, 1f))))
        assertEquals(-1, EditedExtras.clipTurn(PictureEdits(straightenDegrees = 1f)))
    }

    @Test
    fun aClipTurnsThroughItsVideoTracksMatrix() {
        val clip = mp4()
        assertEquals(0, EditedExtras.rotationOf(clip))
        val turned = assertNotNull(EditedExtras.turned(clip, 90))
        assertEquals(clip.size, turned.size)
        assertEquals(90, EditedExtras.rotationOf(turned))
        assertEquals(0, EditedExtras.rotationOf(assertNotNull(EditedExtras.turned(turned, 270))))
        assertNull(EditedExtras.turned(mp4(matrix = intArrayOf(-0x10000, 0, 0, 0x10000)), 90), "a mirrored clip")
        assertNull(EditedExtras.turned(mp4(video = false), 90), "no video")
        assertEquals(180, EditedExtras.rotationOf(assertNotNull(EditedExtras.turned(mp4(version = 1), 180))))
    }

    @Test
    fun theXmpSaysWhatTheEditedPictureIs() {
        val xmp = assertNotNull(XmpPacket.parse(PANORAMA.encodeToByteArray()))
        // The left half of a 4000x2000 picture of an 8000x4000 sphere, written at 1000x1000.
        val cropped = EditedExtras.editedXmp(xmp, PictureEdits(crop = Rect(0f, 0f, 0.5f, 1f)), 4000, 2000, 1000, 1000)
        assertEquals("1", cropped.get(XmpPacket.NS_TIFF, "Orientation"))
        assertEquals("1000", cropped.get(XmpPacket.NS_EXIF, "PixelXDimension"))
        assertNull(cropped.get(XmpPacket.NS_XMP_NOTE, "HasExtendedXMP"))
        assertFalse(cropped.hasAny(XmpPacket.NS_GDEPTH))
        assertEquals("4000", cropped.get(XmpPacket.NS_GPANO, "FullPanoWidthPixels"))
        assertEquals("2000", cropped.get(XmpPacket.NS_GPANO, "FullPanoHeightPixels"))
        assertEquals("1000", cropped.get(XmpPacket.NS_GPANO, "CroppedAreaLeftPixels"))
        assertEquals("1000", cropped.get(XmpPacket.NS_GPANO, "CroppedAreaImageWidthPixels"))
        assertEquals("equirectangular", cropped.get(XmpPacket.NS_GPANO, "ProjectionType"))
        val turned = EditedExtras.editedXmp(xmp, PictureEdits(rotationDegrees = 90), 4000, 2000, 2000, 4000)
        assertFalse(turned.hasAny(XmpPacket.NS_GPANO))
        // The original is left as it was.
        assertEquals("6", xmp.get(XmpPacket.NS_TIFF, "Orientation"))
    }

    private companion object {
        /** Dublin Core's namespace. */
        const val DC = "http://purl.org/dc/elements/1.1/"

        /** The namespace of an ISO gain map's metadata as ImageIO writes it. */
        const val TONE_MAP = "http://ns.apple.com/HDRToneMap/1.0/"

        /** Some colour matrix, which a clip doesn't mind. */
        val ANY_COLOUR = ColorMatrix()

        /** The primary picture's XMP as Ultra HDR writes it, listing the gain map. */
        fun ultraHdrXmp(): XmpPacket = XmpPacket.empty().apply {
            set(XmpPacket.NS_HDR_GAIN_MAP, "hdrgm", "Version", "1.0")
            setDirectory(listOf(mapOf("Mime" to "image/jpeg", "Semantic" to "Primary"), mapOf("Mime" to "image/jpeg", "Semantic" to "GainMap", "Length" to "1")))
        }

        /** A packet with properties as attributes and elements, under prefixes of its own. */
        val PACKET = """<?xpacket begin="" id="W5M0MpCehiHzreSzNTczkc9d"?>
            <x:xmpmeta xmlns:x="adobe:ns:meta/"><!-- kept --><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
            <rdf:Description rdf:about="" xmlns:gc="http://ns.google.com/photos/1.0/camera/" gc:MotionPhoto='1'>
            <h:Version xmlns:h="http://ns.adobe.com/hdr-gain-map/1.0/">1.0</h:Version>
            <dc:creator xmlns:dc="http://purl.org/dc/elements/1.1/">A &amp; B</dc:creator>
            <dc:subject xmlns:dc="http://purl.org/dc/elements/1.1/"><rdf:Bag><rdf:li>first</rdf:li><rdf:li>second</rdf:li></rdf:Bag></dc:subject>
            </rdf:Description></rdf:RDF></x:xmpmeta><?xpacket end="w"?>"""

        /** A directory and tone map as ImageIO writes them, fields as elements. */
        val IMAGE_IO_DIRECTORY = """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
            <rdf:Description rdf:about="" xmlns:Container="http://ns.google.com/photos/1.0/container/" xmlns:Item="http://ns.google.com/photos/1.0/container/item/" xmlns:HDRToneMap="$TONE_MAP">
            <Container:Directory><rdf:Seq>
            <rdf:li rdf:parseType="Resource"><Container:Item rdf:parseType="Resource"><Item:Mime>image/heic</Item:Mime><Item:Semantic>Primary</Item:Semantic></Container:Item></rdf:li>
            <rdf:li rdf:parseType="Resource"><Container:Item rdf:parseType="Resource"><Item:Mime>video/mp4</Item:Mime><Item:Semantic>MotionPhoto</Item:Semantic><Item:Padding>8</Item:Padding><Item:Length>10</Item:Length></Container:Item></rdf:li>
            </rdf:Seq></Container:Directory>
            <HDRToneMap:ChannelMetadata><rdf:Seq>
            <rdf:li rdf:parseType="Resource"><HDRToneMap:GainMapMin>-0.5</HDRToneMap:GainMapMin></rdf:li>
            <rdf:li rdf:parseType="Resource"><HDRToneMap:GainMapMin>-0.25</HDRToneMap:GainMapMin></rdf:li>
            </rdf:Seq></HDRToneMap:ChannelMetadata>
            </rdf:Description></rdf:RDF></x:xmpmeta>"""

        /** A photo sphere's XMP, with what an edit makes stale. */
        val PANORAMA = """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
            <rdf:Description rdf:about="" xmlns:GPano="http://ns.google.com/photos/1.0/panorama/" xmlns:tiff="http://ns.adobe.com/tiff/1.0/"
             xmlns:exif="http://ns.adobe.com/exif/1.0/" xmlns:xmpNote="http://ns.adobe.com/xmp/note/" xmlns:GDepth="http://ns.google.com/photos/1.0/depthmap/"
             tiff:Orientation="6" exif:PixelXDimension="4000" xmpNote:HasExtendedXMP="ABC" GDepth:Format="RangeInverse"
             GPano:ProjectionType="equirectangular" GPano:FullPanoWidthPixels="8000" GPano:FullPanoHeightPixels="4000"
             GPano:CroppedAreaImageWidthPixels="4000" GPano:CroppedAreaImageHeightPixels="2000" GPano:CroppedAreaLeftPixels="2000" GPano:CroppedAreaTopPixels="1000"/>
            </rdf:RDF></x:xmpmeta>"""

        /** A JPEG's structure, with [fill] in its scan, and an EXIF segment if [exif] says. */
        fun jpeg(fill: Int, exif: Boolean = false): ByteArray = Buffer().apply {
            write(byteArrayOf(-1, 0xD8.toByte()))
            write(segment(0xE0, "JFIF\u0000\u0001\u0001".encodeToByteArray()))
            if (exif) write(segment(0xE1, "Exif\u0000\u0000".encodeToByteArray() + byteArrayOf(0x4D, 0x4D, 0, 42, 0, 0, 0, 8, 0, 0, 0, 0, 0, 0)))
            write(segment(0xDB, byteArrayOf(0, 1, 2)))
            write(segment(0xDA, byteArrayOf(1, 1, 0, 0, 63, 0)))
            write(byteArrayOf(fill.toByte(), -1, 0, fill.toByte(), -1, 0xD3.toByte(), fill.toByte()))
            write(byteArrayOf(-1, 0xD9.toByte()))
        }.readByteArray()

        /** A gain map JPEG, bare. */
        fun gainMap(): ByteArray = jpeg(7)

        /** A gain map's metadata as Ultra HDR writes it: gains from half to four times. */
        fun part(): PictureExtras.GainMapPart {
            val xmp = "http://ns.adobe.com/xap/1.0/\u0000".encodeToByteArray() +
                ("<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
                    "<rdf:Description xmlns:hdrgm=\"http://ns.adobe.com/hdr-gain-map/1.0/\" hdrgm:Version=\"1.0\" hdrgm:GainMapMin=\"-1\" hdrgm:GainMapMax=\"2\"/>" +
                    "</rdf:RDF></x:xmpmeta>").encodeToByteArray()
            return PictureExtras.GainMapPart(ByteArray(0), listOf(segment(0xE1, xmp)), null, IntArray(3), ultraHdr = true)
        }

        /** An ISO 21496-1 segment holding [payload]. */
        fun isoSegment(payload: ByteArray): ByteArray = segment(0xE2, "urn:iso:std:iso:ts:21496:-1\u0000".encodeToByteArray() + payload)

        /** [values] as big-endian 32-bit numbers. */
        fun ints(vararg values: Int): ByteArray = Buffer().apply { values.forEach { writeInt(it) } }.readByteArray()

        /** A JPEG segment of [marker] holding [payload]. */
        fun segment(marker: Int, payload: ByteArray): ByteArray =
            byteArrayOf(-1, marker.toByte(), ((payload.size + 2) shr 8).toByte(), (payload.size + 2).toByte()) + payload

        /**
         * An MP4's boxes: a sound track, then a video one, if [video] says, whose header is of
         * [version] with [matrix] as its a, b, c and d; [extra] bytes of media after.
         */
        fun mp4(
            type: String = "isom",
            video: Boolean = true,
            version: Int = 0,
            matrix: IntArray = intArrayOf(0x10000, 0, 0, 0x10000),
            extra: Int = 16,
        ): ByteArray {
            fun box(name: String, body: ByteArray) = Buffer().apply { writeInt(body.size + 8); writeUtf8(name); write(body) }.readByteArray()
            fun track(handler: String): ByteArray {
                val times = if (version == 1) ByteArray(32) else ByteArray(20)
                val tkhd = byteArrayOf(version.toByte(), 0, 0, 7) + times + ByteArray(16) +
                    ints(matrix[0], matrix[1], 0, matrix[2], matrix[3], 0, 0, 0, 0x40000000) + ints(640 shl 16, 360 shl 16)
                val hdlr = ByteArray(8) + handler.encodeToByteArray() + ByteArray(13)
                return box("trak", box("tkhd", tkhd) + box("mdia", box("hdlr", hdlr)))
            }
            val moov = box("moov", track("soun") + if (video) track("vide") else ByteArray(0))
            return box("ftyp", type.encodeToByteArray() + ByteArray(4)) + moov + box("mdat", ByteArray(extra) { it.toByte() })
        }
    }
}
