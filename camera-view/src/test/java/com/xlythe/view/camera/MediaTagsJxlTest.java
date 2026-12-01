package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import androidx.exifinterface.media.ExifInterface;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * JPEG XL, read and written in libjxl's own test files: the bare codestream and the container,
 * its Exif and XMP boxes, and the orientation in the codestream's header.
 */
@RunWith(RobolectricTestRunner.class)
public class MediaTagsJxlTest {
    /** A bare codestream, 1386x924, whose header turns it to Exif orientation 7. */
    private static final String SUNSET = "libjxl_sunset_logo.jxl";

    /** A container with big-endian Exif, a JPEG reconstruction box, and orientation 5. */
    private static final String ORIENTED = "libjxl_bench_oriented_brg.jxl";

    /** A container with a level box ahead of its codestream, and no orientation in its header. */
    private static final String LEVELLED = "libjxl_alpha_premultiplied.jxl";

    /** A container with little-endian Exif, a padded XMP packet and a reconstruction box. */
    private static final String EXIF_XMP = "libjxl_1x1_exif_xmp.jxl";

    /** A container whose codestream box has a 64-bit size. */
    private static final String EXTENDED = "libjxl_square-extended-size-container.jxl";

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = MediaTagsJxlTest.class.getResourceAsStream("/media/" + name)) {
            assertNotNull(name, in);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    /** A copy to write, as an app would have. */
    private static File copy(String name) throws IOException {
        return MediaFixtures.file(resource(name), "-" + name);
    }

    /** A container's boxes in order, each as its type and size. */
    private static List<String> boxes(byte[] file) {
        List<String> boxes = new ArrayList<>();
        for (IsoBoxes.Box box : IsoBoxes.children(file, 0, file.length)) {
            boxes.add(box.type + ":" + box.size);
        }
        return boxes;
    }

    /** A box's contents, or null if the container has none of that type. */
    private static byte[] contents(byte[] file, String type) {
        IsoBoxes.Box box = IsoBoxes.find(IsoBoxes.children(file, 0, file.length), type);
        return box == null ? null : IsoBoxes.data(file, box);
    }

    /** The orientation tag of a file's Exif. */
    private static String exifOrientation(File file) throws IOException {
        try (ByteSource source = ByteSource.of(file)) {
            return JxlContainer.read(source, false).exif()
                    .getAttribute(ExifInterface.TAG_ORIENTATION);
        }
    }

    /** A copy of a container with one box replaced by others. */
    private static byte[] replaceBox(byte[] file, String type, byte[]... with) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (IsoBoxes.Box box : IsoBoxes.children(file, 0, file.length)) {
            if (type.equals(box.type)) {
                for (byte[] part : with) {
                    out.write(part, 0, part.length);
                }
            } else {
                out.write(file, (int) box.offset, (int) box.size);
            }
        }
        return out.toByteArray();
    }

    /**
     * A Brotli stream that stores its data uncompressed, which every Brotli decoder reads: a
     * 16-bit window, one uncompressed meta-block, then an empty last one.
     */
    static byte[] brotliStored(byte[] data) {
        assertTrue(data.length > 0 && data.length <= 1 << 16);
        // WBITS 0, ISLAST 0, MNIBBLES 0 for four, MLEN - 1 in 16 bits, ISUNCOMPRESSED 1.
        long bits = ((long) (data.length - 1) << 4) | (1L << 20);
        byte[] header = {(byte) bits, (byte) (bits >> 8), (byte) (bits >> 16)};
        // ISLAST 1, ISLASTEMPTY 1.
        return Bytes.concat(header, data, new byte[] {0x03});
    }

    /** A brob box standing for a box of a type whose contents are given. */
    static byte[] brob(String type, byte[] contents) {
        return IsoBoxes.box("brob", Bytes.fourCc(type), brotliStored(contents));
    }

    /**
     * A copy of a container with its codestream box split into partial codestream boxes, as an
     * encoder that streams its output writes them: each piece after its index, the last one's
     * with the high bit set.
     */
    private static byte[] inParts(byte[] file, int... cuts) {
        byte[] codestream = contents(file, "jxlc");
        byte[][] parts = new byte[cuts.length + 1][];
        int from = 0;
        for (int i = 0; i <= cuts.length; i++) {
            int to = i < cuts.length ? cuts[i] : codestream.length;
            byte[] index = new byte[4];
            Bytes.put32(index, 0, i < cuts.length ? i : 0x80000000L | i);
            parts[i] = IsoBoxes.box("jxlp", index, Arrays.copyOfRange(codestream, from, to));
            from = to;
        }
        return replaceBox(file, "jxlc", parts);
    }

    /** A container's partial codestream boxes put back together, without their indices. */
    private static byte[] joined(byte[] file) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (IsoBoxes.Box box : IsoBoxes.children(file, 0, file.length)) {
            if ("jxlp".equals(box.type)) {
                byte[] data = IsoBoxes.data(file, box);
                out.write(data, 4, data.length - 4);
            }
        }
        return out.toByteArray();
    }

    /** The boxes of a container from the first of a type to the end, as they are in the file. */
    private static byte[] tail(byte[] file, String type) {
        for (IsoBoxes.Box box : IsoBoxes.children(file, 0, file.length)) {
            if (type.equals(box.type)) {
                return Arrays.copyOfRange(file, (int) box.offset, file.length);
            }
        }
        return null;
    }

    /** Text of a length, to outgrow a box. */
    private static String text(int length) {
        char[] text = new char[length];
        Arrays.fill(text, 'a');
        return new String(text);
    }

    @Before
    public void setUp() {
        JpegXl.setCodecForTesting(null);
    }

    @After
    public void tearDown() {
        JpegXl.setCodecForTesting(null);
    }

    @Test
    public void theAddOnReadsACompressedPacketAndASaveReplacesIt() throws IOException {
        JpegXl.setCodecForTesting(FakeJxlCodec.class);
        byte[] original = resource(EXIF_XMP);
        File file = MediaFixtures.file(replaceBox(original, "xml ",
                brob("xml ", contents(original, "xml "))), ".jxl");
        MediaTags tags = MediaTags.open(file);
        assertEquals("GIMP 2.10", tags.getXmp(Xmp.NS_XMP, "CreatorTool"));
        assertTrue(tags.setXmp(Xmp.NS_XMP, "CreatorTool", "CameraView"));
        tags.save();

        byte[] after = MediaFixtures.read(file);
        List<String> boxes = boxes(after);
        assertTrue(boxes.toString(), boxes.get(3).startsWith("xml :"));
        assertNull(contents(after, "brob"));
        assertArrayEquals(contents(original, "Exif"), contents(after, "Exif"));
        assertArrayEquals(contents(original, "jxlc"), contents(after, "jxlc"));
        assertEquals("CameraView", MediaTags.open(file).getXmp(Xmp.NS_XMP, "CreatorTool"));
    }

    @Test
    public void bothFormsAreJpegXl() throws IOException {
        assertEquals(MediaTags.FORMAT_JXL, MediaTags.detect(resource(SUNSET)));
        assertEquals(MediaTags.FORMAT_JXL, MediaTags.detect(resource(EXIF_XMP)));
        for (String name : new String[] {SUNSET, ORIENTED, LEVELLED, EXIF_XMP, EXTENDED}) {
            MediaTags tags = MediaTags.open(copy(name));
            assertEquals(name, MediaTags.FORMAT_JXL, tags.getFormat());
            assertEquals(name, MediaTags.KIND_IMAGE, tags.getKind());
            assertFalse(name, tags.isReadOnly());
        }
    }

    @Test
    public void theHeaderSaysTheSizeAndWhichWayUp() throws IOException {
        JxlContainer.Header sunset = JxlContainer.header(resource(SUNSET));
        assertEquals(1386, sunset.width);
        assertEquals(924, sunset.height);
        assertEquals(7, sunset.orientation);
        MediaTags tags = MediaTags.open(copy(SUNSET));
        assertEquals(90, tags.getRotation());
        assertTrue(tags.isMirrored());

        // In a container, the header is the codestream box's.
        JxlContainer.Header oriented = JxlContainer.header(contents(resource(ORIENTED), "jxlc"));
        assertEquals(500, oriented.width);
        assertEquals(606, oriented.height);
        assertEquals(5, oriented.orientation);
        tags = MediaTags.open(copy(ORIENTED));
        assertEquals(270, tags.getRotation());
        assertTrue(tags.isMirrored());

        // One whose header keeps no orientation stands as it is stored.
        JxlContainer.Header levelled = JxlContainer.header(contents(resource(LEVELLED), "jxlc"));
        assertEquals(1024, levelled.width);
        assertEquals(-1, levelled.orientationBit);
        assertEquals(0, MediaTags.open(copy(LEVELLED)).getRotation());

        byte[] extended = resource(EXTENDED);
        JxlContainer.Header square = JxlContainer.header(Arrays.copyOfRange(extended, 48,
                extended.length));
        assertEquals(8, square.width);
        assertEquals(8, square.height);
        assertFalse(MediaTags.open(copy(EXTENDED)).isMirrored());
    }

    @Test
    public void theExifAndXmpBoxesAreRead() throws IOException {
        MediaTags tags = MediaTags.open(copy(EXIF_XMP));
        assertEquals("Created with GIMP", tags.getDescription());
        assertEquals("GIMP 2.10.28", tags.getSoftware());
        assertEquals("GIMP 2.10", tags.getXmp(Xmp.NS_XMP, "CreatorTool"));
        assertEquals("test", tags.getTitle());

        // Big-endian, as the conformance file's is.
        assertEquals("5", exifOrientation(copy(ORIENTED)));
    }

    @Test
    public void aPacketThatFitsIsWrittenInPlace() throws IOException {
        File file = copy(EXIF_XMP);
        byte[] before = MediaFixtures.read(file);
        MediaTags tags = MediaTags.open(file);
        assertTrue(tags.setXmp(Xmp.NS_XMP, "CreatorTool", "CameraView"));
        tags.save();

        byte[] after = MediaFixtures.read(file);
        assertEquals(before.length, after.length);
        assertEquals(boxes(before), boxes(after));
        assertArrayEquals(contents(before, "Exif"), contents(after, "Exif"));
        assertArrayEquals(contents(before, "jbrd"), contents(after, "jbrd"));
        assertArrayEquals(contents(before, "jxlc"), contents(after, "jxlc"));
        String packet = new String(contents(after, "xml "), Bytes.UTF_8);
        assertTrue(packet, packet.endsWith("<?xpacket end=\"w\"?>"));

        tags = MediaTags.open(file);
        assertEquals("CameraView", tags.getXmp(Xmp.NS_XMP, "CreatorTool"));
        assertEquals("test", tags.getTitle());
        assertEquals("GIMP 2.10.28", tags.getSoftware());
    }

    @Test
    public void exifThatOutgrowsItsBoxRewritesTheFileWithoutTheJpegReconstruction()
            throws IOException {
        File file = copy(EXIF_XMP);
        byte[] before = MediaFixtures.read(file);
        char[] text = new char[600];
        Arrays.fill(text, 'a');
        String description = new String(text);
        MediaTags tags = MediaTags.open(file);
        assertTrue(tags.setDescription(description));
        tags.save();

        byte[] after = MediaFixtures.read(file);
        List<String> boxes = boxes(after);
        assertEquals(Arrays.asList("JXL :12", "ftyp:20"), boxes.subList(0, 2));
        assertTrue(boxes.get(2), boxes.get(2).startsWith("Exif:"));
        assertEquals(Arrays.asList("xml :3455", "jxlc:148"), boxes.subList(3, 5));
        // The JPEG it rebuilt needs the Exif at the size it was; the picture is untouched.
        assertNull(contents(after, "jbrd"));
        assertArrayEquals(contents(before, "jxlc"), contents(after, "jxlc"));
        assertArrayEquals(contents(before, "xml "), contents(after, "xml "));
        assertEquals(0, Bytes.u32(contents(after, "Exif"), 0));

        tags = MediaTags.open(file);
        assertEquals(description, tags.getDescription());
        assertEquals("GIMP 2.10.28", tags.getSoftware());
        assertEquals("GIMP 2.10", tags.getXmp(Xmp.NS_XMP, "CreatorTool"));
    }

    @Test
    public void aBareCodestreamBecomesAContainer() throws IOException {
        File file = copy(SUNSET);
        byte[] before = MediaFixtures.read(file);
        MediaTags tags = MediaTags.open(file);
        assertTrue(tags.setDescription("Sunset"));
        assertTrue(tags.setXmp(Xmp.NS_XMP, "Label", "Logo"));
        tags.save();

        byte[] after = MediaFixtures.read(file);
        assertTrue(JxlContainer.isContainer(after));
        List<String> boxes = boxes(after);
        assertEquals(5, boxes.size());
        assertEquals(Arrays.asList("JXL :12", "ftyp:20"), boxes.subList(0, 2));
        assertTrue(boxes.get(2), boxes.get(2).startsWith("Exif:"));
        assertTrue(boxes.get(3), boxes.get(3).startsWith("xml :"));
        assertEquals("jxlc:" + (before.length + 8), boxes.get(4));
        assertArrayEquals(before, contents(after, "jxlc"));
        assertArrayEquals(Bytes.concat(Bytes.fourCc("jxl "), new byte[4], Bytes.fourCc("jxl ")),
                contents(after, "ftyp"));

        tags = MediaTags.open(file);
        assertEquals("Sunset", tags.getDescription());
        assertEquals("Logo", tags.getXmp(Xmp.NS_XMP, "Label"));
        assertEquals(90, tags.getRotation());
        assertTrue(tags.isMirrored());
    }

    @Test
    public void newMetadataGoesAfterTheLevelAndAheadOfTheCodestream() throws IOException {
        File file = copy(LEVELLED);
        byte[] before = MediaFixtures.read(file);
        MediaTags tags = MediaTags.open(file);
        assertTrue(tags.setDescription("Premultiplied"));
        tags.save();

        byte[] after = MediaFixtures.read(file);
        List<String> boxes = boxes(after);
        assertEquals(Arrays.asList("JXL :12", "ftyp:20", "jxll:9"), boxes.subList(0, 3));
        assertTrue(boxes.get(3), boxes.get(3).startsWith("Exif:"));
        assertEquals("jxlc:8731", boxes.get(4));
        assertArrayEquals(contents(before, "jxlc"), contents(after, "jxlc"));
        assertEquals("Premultiplied", MediaTags.open(file).getDescription());
    }

    @Test
    public void aBoxWithA64BitSizeIsCarriedOver() throws IOException {
        File file = copy(EXTENDED);
        byte[] before = MediaFixtures.read(file);
        MediaTags tags = MediaTags.open(file);
        assertTrue(tags.setDescription("Square"));
        tags.save();

        byte[] after = MediaFixtures.read(file);
        assertArrayEquals(contents(before, "jxlc"), contents(after, "jxlc"));
        assertEquals("Square", MediaTags.open(file).getDescription());
    }

    @Test
    public void theOrientationIsWrittenIntoTheCodestream() throws IOException {
        File file = copy(ORIENTED);
        byte[] before = contents(MediaFixtures.read(file), "jxlc");
        MediaTags tags = MediaTags.open(file);
        assertTrue(tags.setOrientation(90, false));
        assertEquals(90, tags.getRotation());
        tags.save();

        byte[] after = contents(MediaFixtures.read(file), "jxlc");
        assertEquals(6, JxlContainer.header(after).orientation);
        // The orientation's three bits start at bit 48: only that byte of the picture changes.
        for (int i = 0; i < before.length; i++) {
            if (i != 6) {
                assertEquals("byte " + i, before[i], after[i]);
            }
        }
        tags = MediaTags.open(file);
        assertEquals(90, tags.getRotation());
        assertFalse(tags.isMirrored());
        // The Exif says the same, for readers that look there.
        assertEquals("6", exifOrientation(file));
    }

    @Test
    public void aBareCodestreamTurnsInPlace() throws IOException {
        File file = copy(SUNSET);
        byte[] before = MediaFixtures.read(file);
        MediaTags tags = MediaTags.open(file);
        assertTrue(tags.setOrientation(0, false));
        tags.save();

        byte[] after = MediaFixtures.read(file);
        assertEquals(before.length, after.length);
        assertTrue(JxlContainer.isCodestream(after));
        assertEquals(1, JxlContainer.header(after).orientation);
        assertEquals(1386, JxlContainer.header(after).width);
        assertEquals(0, MediaTags.open(file).getRotation());
    }

    @Test
    public void aHeaderWithNoPlaceForAnOrientationCannotTurn() throws IOException {
        File file = copy(LEVELLED);
        byte[] before = MediaFixtures.read(file);
        MediaTags tags = MediaTags.open(file);
        assertFalse(tags.setOrientation(90, false));
        tags.save();
        assertArrayEquals(before, MediaFixtures.read(file));
    }

    @Test
    public void compressedXmpIsKeptAsItIs() throws IOException {
        byte[] original = resource(EXIF_XMP);
        byte[] packet = contents(original, "xml ");
        byte[] compressed = brob("xml ", packet);
        File file = MediaFixtures.file(replaceBox(original, "xml ", compressed), ".jxl");
        MediaTags tags = MediaTags.open(file);
        assertNull(tags.getXmp(Xmp.NS_XMP, "CreatorTool"));
        assertFalse(tags.setXmp(Xmp.NS_XMP, "CreatorTool", "CameraView"));
        assertFalse(tags.isReadOnly());

        // The Exif is still written, and the compressed packet goes on standing alone.
        assertTrue(tags.setDescription("Changed"));
        tags.save();
        byte[] after = MediaFixtures.read(file);
        assertNull(contents(after, "xml "));
        assertArrayEquals(Arrays.copyOfRange(compressed, 8, compressed.length),
                contents(after, "brob"));
        assertEquals("Changed", MediaTags.open(file).getDescription());
    }

    @Test
    public void compressedExifIsKeptAsItIs() throws IOException {
        byte[] original = resource(EXIF_XMP);
        byte[] exif = contents(original, "Exif");
        byte[] compressed = brob("Exif", exif);
        File file = MediaFixtures.file(replaceBox(original, "Exif", compressed), ".jxl");
        MediaTags tags = MediaTags.open(file);
        assertNull(tags.getDescription());
        assertNull(tags.getExifTag(0x0131));
        assertFalse(tags.setDescription("Changed"));

        assertTrue(tags.setXmp(Xmp.NS_XMP, "CreatorTool", "CameraView"));
        tags.save();
        byte[] after = MediaFixtures.read(file);
        assertNull(contents(after, "Exif"));
        assertArrayEquals(Arrays.copyOfRange(compressed, 8, compressed.length),
                contents(after, "brob"));
        assertEquals("CameraView", MediaTags.open(file).getXmp(Xmp.NS_XMP, "CreatorTool"));
    }

    @Test
    public void anExifBoxFindsItsTiffHeaderByItsOffset() {
        byte[] tiff = {'M', 'M', 0, 42, 0, 0, 0, 8, 0, 0};
        assertArrayEquals(tiff, JxlContainer.exifTiff(Bytes.concat(new byte[] {0, 0, 0, 0},
                tiff)));
        assertArrayEquals(tiff, JxlContainer.exifTiff(Bytes.concat(new byte[] {0, 0, 0, 6},
                ExifImageContainer.EXIF_IDENTIFIER, tiff)));
        assertNull(JxlContainer.exifTiff(Bytes.concat(new byte[] {0, 0, 0, 99}, tiff)));
        assertNull(JxlContainer.exifTiff(new byte[] {0, 0}));
        assertNull(JxlContainer.exifTiff(null));
    }

    @Test
    public void paddingGoesInsideThePacketsWrapper() {
        byte[] packet = "<?xpacket begin?><x/><?xpacket end=\"w\"?>".getBytes(Bytes.UTF_8);
        String padded = new String(JxlContainer.padPacket(packet, packet.length + 3),
                Bytes.UTF_8);
        assertEquals("<?xpacket begin?><x/>   <?xpacket end=\"w\"?>", padded);
        byte[] bare = "<x/>".getBytes(Bytes.UTF_8);
        assertEquals("<x/>  ", new String(JxlContainer.padPacket(bare, 6), Bytes.UTF_8));
    }

    @Test
    public void aCodestreamInPartsIsTurnedInPlaceAcrossThem() throws IOException {
        // The sunset in a container with a packet, as a save leaves it, then with its codestream
        // in parts: the header's first 16 bytes span the first two, and the orientation's byte
        // is the second of the second.
        File container = copy(SUNSET);
        MediaTags tags = MediaTags.open(container);
        assertTrue(tags.setXmp(Xmp.NS_XMP, "Label", "In parts"));
        tags.save();
        File file = MediaFixtures.file(inParts(MediaFixtures.read(container), 3, 16), ".jxl");
        byte[] before = MediaFixtures.read(file);
        List<String> boxes = boxes(before);
        assertEquals(6, boxes.size());
        assertTrue(boxes.get(2), boxes.get(2).startsWith("xml :"));
        assertEquals(Arrays.asList("jxlp:15", "jxlp:25", "jxlp:214"), boxes.subList(3, 6));
        tags = MediaTags.open(file);
        assertEquals(90, tags.getRotation());
        assertTrue(tags.isMirrored());

        assertTrue(tags.setOrientation(0, false));
        tags.save();

        byte[] after = MediaFixtures.read(file);
        assertEquals(boxes, boxes(after));
        int changed = 0;
        for (int i = 0; i < before.length; i++) {
            if (before[i] != after[i]) {
                changed++;
            }
        }
        assertEquals(1, changed);
        JxlContainer.Header header = JxlContainer.header(joined(after));
        assertEquals(1, header.orientation);
        assertEquals(1386, header.width);
        tags = MediaTags.open(file);
        assertEquals(0, tags.getRotation());
        assertFalse(tags.isMirrored());
        assertEquals("In parts", tags.getXmp(Xmp.NS_XMP, "Label"));
    }

    @Test
    public void newMetadataGoesAheadOfTheFirstPartOfTheCodestream() throws IOException {
        File file = MediaFixtures.file(inParts(resource(ORIENTED), 4, 16), ".jxl");
        byte[] before = MediaFixtures.read(file);
        MediaTags tags = MediaTags.open(file);
        assertTrue(tags.setXmp(Xmp.NS_XMP, "Label", "In parts"));
        tags.save();

        byte[] after = MediaFixtures.read(file);
        List<String> boxes = boxes(after);
        assertEquals(boxes(before).subList(0, 4), boxes.subList(0, 4));
        assertTrue(boxes.get(4), boxes.get(4).startsWith("xml :"));
        assertEquals(boxes(before).subList(4, 7), boxes.subList(5, 8));
        // Each part is carried over with its index, so the parts still join in order.
        assertArrayEquals(tail(before, "jxlp"), tail(after, "jxlp"));
        assertArrayEquals(contents(before, "jbrd"), contents(after, "jbrd"));
        assertEquals("In parts", MediaTags.open(file).getXmp(Xmp.NS_XMP, "Label"));
    }

    @Test
    public void aPacketThatOutgrowsItsBoxRewritesTheFileWithoutTheJpegReconstruction()
            throws IOException {
        File file = copy(EXIF_XMP);
        byte[] before = MediaFixtures.read(file);
        String label = text(4000);
        MediaTags tags = MediaTags.open(file);
        assertTrue(tags.setXmp(Xmp.NS_XMP, "Label", label));
        tags.save();

        byte[] after = MediaFixtures.read(file);
        List<String> boxes = boxes(after);
        assertEquals(5, boxes.size());
        assertEquals(Arrays.asList("JXL :12", "ftyp:20", "Exif:272"), boxes.subList(0, 3));
        assertTrue(boxes.get(3), boxes.get(3).startsWith("xml :"));
        assertEquals("jxlc:148", boxes.get(4));
        assertNull(contents(after, "jbrd"));
        assertArrayEquals(contents(before, "Exif"), contents(after, "Exif"));
        assertArrayEquals(contents(before, "jxlc"), contents(after, "jxlc"));

        tags = MediaTags.open(file);
        assertEquals(label, tags.getXmp(Xmp.NS_XMP, "Label"));
        assertEquals("GIMP 2.10", tags.getXmp(Xmp.NS_XMP, "CreatorTool"));
        assertEquals("GIMP 2.10.28", tags.getSoftware());
    }

    @Test
    public void aTurnAndANewPacketAreWrittenInOneRewrite() throws IOException {
        // The new packet has no box to go in, and the turned Exif gains the tags ExifInterface
        // always writes, so it no longer has the size the reconstruction recorded.
        File file = copy(ORIENTED);
        byte[] before = MediaFixtures.read(file);
        MediaTags tags = MediaTags.open(file);
        assertTrue(tags.setOrientation(90, false));
        assertTrue(tags.setXmp(Xmp.NS_XMP, "Label", "Oriented"));
        tags.save();

        byte[] after = MediaFixtures.read(file);
        List<String> boxes = boxes(after);
        assertEquals(5, boxes.size());
        assertEquals(Arrays.asList("JXL :12", "ftyp:20"), boxes.subList(0, 2));
        assertTrue(boxes.get(2), boxes.get(2).startsWith("Exif:"));
        assertTrue(boxes.get(3), boxes.get(3).startsWith("xml :"));
        assertEquals("jxlc:183989", boxes.get(4));
        assertNull(contents(after, "jbrd"));
        byte[] old = contents(before, "jxlc");
        byte[] codestream = contents(after, "jxlc");
        for (int i = 0; i < old.length; i++) {
            if (i != 6) {
                assertEquals("byte " + i, old[i], codestream[i]);
            }
        }

        tags = MediaTags.open(file);
        assertEquals(90, tags.getRotation());
        assertFalse(tags.isMirrored());
        assertEquals("6", exifOrientation(file));
        assertEquals("Oriented", tags.getXmp(Xmp.NS_XMP, "Label"));
    }

    @Test
    public void aPacketThatFitsKeepsItsSizeWhenTheExifRewritesTheFile() throws IOException {
        File file = copy(EXIF_XMP);
        String description = text(600);
        MediaTags tags = MediaTags.open(file);
        assertTrue(tags.setDescription(description));
        assertTrue(tags.setXmp(Xmp.NS_XMP, "CreatorTool", "CameraView"));
        tags.save();

        // The grown Exif takes the reconstruction with it; the packet is padded to its old size.
        byte[] after = MediaFixtures.read(file);
        List<String> boxes = boxes(after);
        assertEquals(5, boxes.size());
        assertTrue(boxes.get(2), boxes.get(2).startsWith("Exif:"));
        assertEquals(Arrays.asList("xml :3455", "jxlc:148"), boxes.subList(3, 5));
        assertNull(contents(after, "jbrd"));
        String packet = new String(contents(after, "xml "), Bytes.UTF_8);
        assertTrue(packet, packet.endsWith("<?xpacket end=\"w\"?>"));

        tags = MediaTags.open(file);
        assertEquals("CameraView", tags.getXmp(Xmp.NS_XMP, "CreatorTool"));
        assertEquals(description, tags.getDescription());
        assertEquals("test", tags.getTitle());
    }

    @Test
    public void aPacketWithNothingLeftInItIsRemovedWithTheJpegReconstruction()
            throws IOException {
        File file = copy(EXIF_XMP);
        byte[] before = MediaFixtures.read(file);
        MediaTags tags = MediaTags.open(file);
        String mm = "http://ns.adobe.com/xap/1.0/mm/";
        String dc = "http://purl.org/dc/elements/1.1/";
        String gimp = "http://www.gimp.org/xmp/";
        String[][] properties = {{mm, "DocumentID"}, {mm, "InstanceID"},
                {mm, "OriginalDocumentID"}, {mm, "History"}, {dc, "Format"}, {dc, "title"},
                {gimp, "API"}, {gimp, "Platform"}, {gimp, "TimeStamp"}, {gimp, "Version"},
                {Xmp.NS_XMP, "CreatorTool"}};
        for (String[] property : properties) {
            assertTrue(property[1], tags.setXmp(property[0], property[1], null));
        }
        tags.save();

        // The reconstruction needs the packet it recorded, so it goes with it.
        byte[] after = MediaFixtures.read(file);
        assertEquals(Arrays.asList("JXL :12", "ftyp:20", "Exif:272", "jxlc:148"), boxes(after));
        assertArrayEquals(contents(before, "Exif"), contents(after, "Exif"));
        assertArrayEquals(contents(before, "jxlc"), contents(after, "jxlc"));
        tags = MediaTags.open(file);
        assertNull(tags.getTitle());
        assertNull(tags.getXmp(Xmp.NS_XMP, "CreatorTool"));
        assertEquals("GIMP 2.10.28", tags.getSoftware());
    }

    @Test
    public void aReadOnlyJpegXlRefusesEveryChange() throws IOException {
        MediaTags tags = MediaTags.read(resource(EXIF_XMP));
        assertTrue(tags.isReadOnly());
        assertEquals("GIMP 2.10.28", tags.getSoftware());
        assertEquals("test", tags.getTitle());
        assertFalse(tags.setDescription("Changed"));
        assertFalse(tags.setXmp(Xmp.NS_XMP, "Label", "Changed"));

        tags = MediaTags.read(resource(SUNSET));
        assertEquals(90, tags.getRotation());
        assertFalse(tags.setOrientation(0, false));
    }

    @Test
    public void turningAPictureTheWayItAlreadyGoesChangesNoByte() throws IOException {
        File file = copy(SUNSET);
        byte[] before = MediaFixtures.read(file);
        MediaTags tags = MediaTags.open(file);
        assertTrue(tags.setOrientation(90, true));
        tags.save();
        assertArrayEquals(before, MediaFixtures.read(file));
    }

    @Test
    public void anExifBoxWithNoTiffWhereItSaysIsKeptAsItIs() throws IOException {
        // The offset to the TIFF header points past the box's end.
        byte[] original = resource(EXIF_XMP);
        byte[] broken = contents(original, "Exif");
        Bytes.put32(broken, 0, broken.length);
        File file = MediaFixtures.file(replaceBox(original, "Exif", IsoBoxes.box("Exif", broken)),
                ".jxl");
        MediaTags tags = MediaTags.open(file);
        assertNull(tags.getDescription());
        assertNull(tags.getExifTag(0x0131));
        assertFalse(tags.setDescription("Changed"));

        // The XMP is still written, and the Exif box is left for whoever can read it.
        assertTrue(tags.setXmp(Xmp.NS_XMP, "CreatorTool", "CameraView"));
        tags.save();
        assertArrayEquals(broken, contents(MediaFixtures.read(file), "Exif"));
        assertEquals("CameraView", MediaTags.open(file).getXmp(Xmp.NS_XMP, "CreatorTool"));
    }

    @Test
    public void aCodestreamCutShortInItsHeaderStandsAsStored() throws IOException {
        byte[] sunset = resource(SUNSET);
        assertNull(JxlContainer.header(Arrays.copyOf(sunset, 4)));
        // A container is not itself a codestream.
        assertNull(JxlContainer.header(resource(ORIENTED)));

        MediaTags tags = MediaTags.open(MediaFixtures.file(Arrays.copyOf(sunset, 4), ".jxl"));
        assertEquals(MediaTags.FORMAT_JXL, tags.getFormat());
        assertEquals(0, tags.getRotation());
        assertFalse(tags.isMirrored());
        assertFalse(tags.setOrientation(90, false));
    }

    @Test
    public void onlyAJpegXlIsReadAsOne() throws IOException {
        assertFalse(JxlContainer.isCodestream(new byte[] {(byte) 0xFF}));
        assertFalse(JxlContainer.isCodestream(new byte[] {(byte) 0xFF, (byte) 0xD8}));
        assertFalse(JxlContainer.isContainer(resource(SUNSET)));
        byte[] png = resource("apng_bouncing_beach_ball.png");
        assertThrows(IOException.class, () -> JxlContainer.read(ByteSource.of(png), false));
    }
}
