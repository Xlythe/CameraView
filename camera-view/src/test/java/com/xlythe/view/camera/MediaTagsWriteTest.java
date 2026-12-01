package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.location.Location;

import androidx.exifinterface.media.ExifInterface;

import com.xlythe.view.camera.viewer.GifDecoder;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

/**
 * The formats MediaTags reads and now writes too, each round-tripped on a real file from the
 * corpus: written, read back, and the media itself checked to be as it was.
 */
@RunWith(RobolectricTestRunner.class)
public class MediaTagsWriteTest {
    /** A capture time on a whole second, which every format here but ID3v2.3 keeps. */
    private static final long TIME = 1_599_999_961_000L;

    /** A capture time on a whole minute, which ID3v2.3 keeps. */
    private static final long MINUTE = 1_599_999_960_000L;

    private TimeZone mZone;

    /** Files and sidecars made by a test, deleted after it. */
    private final List<File> mFiles = new ArrayList<>();

    @Before
    public void setUp() {
        mZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @After
    public void tearDown() {
        TimeZone.setDefault(mZone);
        for (File file : mFiles) {
            file.delete();
            SidecarContainer.sidecarOf(file).delete();
        }
    }

    private static byte[] corpus(String name) throws IOException {
        try (InputStream in = MediaTagsWriteTest.class.getResourceAsStream("/media/" + name)) {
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

    /** A copy of a corpus file in a folder of its own, deleted after the test. */
    private File copy(String name, String suffix) throws IOException {
        File folder = Files.createTempDirectory("mediatags").toFile();
        File file = new File(folder, "clip" + suffix);
        Files.write(file.toPath(), corpus(name));
        mFiles.add(file);
        mFiles.add(folder);
        return file;
    }

    private static Location somewhere() {
        Location location = new Location("test");
        location.setLatitude(47.6205);
        location.setLongitude(-122.3493);
        location.setAltitude(158.5);
        return location;
    }

    private static void assertSomewhere(String name, Location location) {
        assertNotNull(name, location);
        assertEquals(name, 47.6205, location.getLatitude(), 1e-4);
        assertEquals(name, -122.3493, location.getLongitude(), 1e-4);
    }

    // ---------- Vorbis comments ----------

    @Test
    public void vorbisCommentsKeepTheLocationAsIso6709() throws IOException {
        for (String name : new String[] {"androidx_bear_with_id3.flac",
                "androidx_bear_vorbis.ogg", "androidx_bear.opus"}) {
            File file = copy(name, name.substring(name.lastIndexOf('.')));
            byte[] original = read(file);
            MediaTags tags = MediaTags.open(file);
            assertNull(name, tags.getLocation());
            assertTrue(name, tags.setLocation(somewhere()));
            tags.save();

            MediaTags after = MediaTags.open(file);
            assertSomewhere(name, after.getLocation());
            assertEquals(name, 158.5, after.getLocation().getAltitude(), 1e-3);
            // As ffmpeg writes QuickTime's location into a Vorbis comment.
            assertTrue(name, Bytes.indexOf(read(file),
                    ascii("LOCATION=+47.6205-122.3493+158.500/"), 0) > 0);
            if (name.endsWith(".flac")) {
                // The frames after the metadata blocks are as they were.
                byte[] written = read(file);
                int audio = flacAudioStart(original);
                assertArrayEquals(name, Arrays.copyOfRange(original, audio, original.length),
                        Arrays.copyOfRange(written, flacAudioStart(written), written.length));
            }

            assertTrue(name, after.setLocation(null));
            after.save();
            assertNull(name, MediaTags.open(file).getLocation());
        }
    }

    @Test
    public void aPlaceNameInLocationIsNotALocation() {
        VorbisComments comments = VorbisComments.empty();
        comments.set("LOCATION", "Abbey Road Studios");
        assertNull(comments.location());
        comments.setLocation(somewhere());
        assertSomewhere("comments", comments.location());
    }

    /** Where a FLAC's frames start, after any ID3 tag and its metadata blocks. */
    private static int flacAudioStart(byte[] flac) {
        int at = (int) Id3Container.tagSize(flac) + 4;
        boolean last = false;
        while (!last) {
            last = (flac[at] & 0x80) != 0;
            at += 4 + Bytes.u24(flac, at + 1);
        }
        return at;
    }

    // ---------- AAC ----------

    @Test
    public void bareAacGainsAnId3TagAndKeepsItsFrames() throws IOException {
        File file = copy("androidx_sample.adts.aac", ".aac");
        byte[] original = read(file);
        MediaTags tags = MediaTags.open(file);
        assertEquals(MediaTags.FORMAT_AAC, tags.getFormat());
        assertFalse(tags.isReadOnly());
        assertTrue(tags.setTitle("Sample"));
        assertTrue(tags.setAuthor("Ana Ñúñez"));
        assertTrue(tags.setCaptureTime(TIME));
        tags.save();

        byte[] written = read(file);
        long tag = Id3Container.tagSize(written);
        assertTrue(tag > 0);
        // A new tag is version 2.4, whose TDRC keeps the seconds.
        assertEquals(4, written[3]);
        assertArrayEquals(original, Arrays.copyOfRange(written, (int) tag, written.length));
        MediaTags after = MediaTags.open(file);
        assertEquals(MediaTags.FORMAT_AAC, after.getFormat());
        assertEquals("Sample", after.getTitle());
        assertEquals("Ana Ñúñez", after.getAuthor());
        assertEquals(TIME, after.getCaptureTime());
    }

    @Test
    public void anId3v23TagRefusesATimeItWouldCutShort() throws IOException {
        File file = copy("chromium_id3_test.mp3", ".mp3");
        byte[] original = read(file);
        assertEquals(3, original[3]);
        MediaTags tags = MediaTags.open(file);
        long was = tags.getCaptureTime();
        // TIME holds an hour and a minute, so a time with seconds is refused, not cut short.
        assertFalse(tags.setCaptureTime(TIME));
        assertEquals(was, tags.getCaptureTime());
        assertTrue(tags.setCaptureTime(MINUTE));
        tags.save();
        byte[] written = read(file);
        assertEquals(3, written[3]);
        assertEquals(MINUTE, MediaTags.open(file).getCaptureTime());
    }

    // ---------- GIF ----------

    @Test
    public void gifKeepsACommentAndXmpAndEveryFrame() throws IOException {
        for (String name : new String[] {"skia_test640x479_static.gif",
                "skia_xOffsetTooBig.gif"}) {
            File file = copy(name, ".gif");
            byte[] original = read(file);
            MediaTags tags = MediaTags.open(file);
            assertFalse(name, tags.isReadOnly());
            assertTrue(name, tags.setDescription("A test card"));
            assertTrue(name, tags.setTitle("Card"));
            assertTrue(name, tags.setLocation(somewhere()));
            assertTrue(name, tags.setCaptureTime(TIME));
            assertTrue(name, tags.setXmp(Xmp.NS_DC, "source", "Corpus"));
            tags.save();

            byte[] written = read(file);
            MediaTags after = MediaTags.open(file);
            assertEquals(name, MediaTags.FORMAT_GIF, after.getFormat());
            assertEquals(name, "A test card", after.getDescription());
            assertEquals(name, "Card", after.getTitle());
            assertSomewhere(name, after.getLocation());
            assertEquals(name, TIME, after.getCaptureTime());
            assertEquals(name, "Corpus", after.getXmp(Xmp.NS_DC, "source"));
            assertEquals(name, MediaTags.open(file).isAnimated(), after.isAnimated());
            // Adobe's magic trailer ends the packet.
            assertTrue(name, Bytes.indexOf(written, GifContainer.magicTrailer(), 0) > 0);
            assertSameFrames(name, original, written);
            // Both come ahead of the first frame, where readers that stop at the frames look.
            List<int[]> blocks = gifBlocks(written);
            int comment = -1;
            int packet = -1;
            int frame = -1;
            for (int[] block : blocks) {
                if (block[1] == 0xFE && comment < 0) {
                    comment = block[0];
                } else if (block[1] == 0xFF
                        && Bytes.startsWith(written, block[0] + 3, "XMP DataXMP")) {
                    packet = block[0];
                } else if ((block[1] == 0xF9 || block[1] == 0x2C) && frame < 0) {
                    frame = block[0];
                }
            }
            assertTrue(name, comment > 0 && packet > comment && frame > packet);

            // Text the comment cannot hold goes in XMP instead, and none is left in a comment.
            assertTrue(name, after.setDescription("Carte de test, été"));
            after.save();
            MediaTags again = MediaTags.open(file);
            assertEquals(name, "Carte de test, été", again.getDescription());
            assertEquals(name, -1, Bytes.indexOf(read(file), ascii("A test card"), 0));
            assertSameFrames(name, original, read(file));

            assertTrue(name, again.setDescription(null));
            assertTrue(name, again.setTitle(null));
            assertTrue(name, again.setLocation(null));
            assertTrue(name, again.setCaptureTime(-1));
            assertTrue(name, again.setXmp(Xmp.NS_DC, "source", null));
            again.save();
            MediaTags cleared = MediaTags.open(file);
            assertNull(name, cleared.getDescription());
            assertNull(name, cleared.getTitle());
            assertNull(name, cleared.getLocation());
            // Nothing is left of the metadata, and the rest is the file as it was.
            assertArrayEquals(name, withoutMetadata(original), read(file));
        }
    }

    @Test
    public void anAnimatedGifKeepsItsFramesAndTiming() throws IOException {
        byte[] original = MediaFixtures.concat(
                ascii("GIF87a"), new byte[] {2, 0, 2, 0, (byte) 0x80, 0, 0},
                new byte[] {0, 0, 0, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF},
                frame(10), frame(25), new byte[] {0x3B});
        File file = MediaFixtures.file(original, ".gif");
        mFiles.add(file);
        MediaTags tags = MediaTags.open(file);
        assertTrue(tags.isAnimated());
        assertTrue(tags.setDescription("Blink"));
        tags.save();
        byte[] written = read(file);
        // Extensions arrived in GIF89a.
        assertTrue(Bytes.startsWith(written, 0, "GIF89a"));
        assertEquals("Blink", MediaTags.open(file).getDescription());
        assertTrue(MediaTags.open(file).isAnimated());
        assertArrayEquals(GifDecoder.parse(original).getDelays(),
                GifDecoder.parse(written).getDelays());
        assertSameFrames("animated", original, written);
    }

    /**
     * A 2 by 2 frame shown for some hundredths of a second: clear, 0, 6, 0 and end, in LZW of
     * code size 2, which is four pixels of the first colour.
     */
    private static byte[] frame(int delay) {
        return new byte[] {0x21, (byte) 0xF9, 4, 0, (byte) delay, 0, 0, 0,
                0x2C, 0, 0, 0, 0, 2, 0, 2, 0, 0,
                2, 2, (byte) 0x84, 0x51, 0};
    }

    /**
     * A GIF's blocks after its header and colour table, each where it starts and what it is:
     * 0x2C for an image, and an extension's label for an extension.
     */
    private static List<int[]> gifBlocks(byte[] gif) {
        List<int[]> blocks = new ArrayList<>();
        int at = 13 + ((gif[10] & 0x80) != 0 ? 3 << ((gif[10] & 0x07) + 1) : 0);
        while (at < gif.length && gif[at] != 0x3B) {
            int start = at;
            int kind;
            if (gif[at] == 0x2C) {
                kind = 0x2C;
                int local = gif[at + 9] & 0xFF;
                at += 10 + ((local & 0x80) != 0 ? 3 << ((local & 0x07) + 1) : 0) + 1;
            } else {
                kind = gif[at + 1] & 0xFF;
                at += 2;
            }
            while (gif[at] != 0) {
                at += 1 + (gif[at] & 0xFF);
            }
            at++;
            blocks.add(new int[] {start, kind});
        }
        return blocks;
    }

    /** A GIF without its comment and XMP extensions, every other block as it was. */
    private static byte[] withoutMetadata(byte[] gif) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int at = 13 + ((gif[10] & 0x80) != 0 ? 3 << ((gif[10] & 0x07) + 1) : 0);
        out.write(gif, 0, at);
        while (at < gif.length && gif[at] != 0x3B) {
            int start = at;
            boolean metadata = false;
            if (gif[at] == 0x2C) {
                int local = gif[at + 9] & 0xFF;
                at += 10 + ((local & 0x80) != 0 ? 3 << ((local & 0x07) + 1) : 0) + 1;
            } else {
                int label = gif[at + 1] & 0xFF;
                metadata = label == 0xFE || (label == 0xFF
                        && Bytes.startsWith(gif, at + 3, "XMP DataXMP"));
                at += 2;
            }
            while (gif[at] != 0) {
                at += 1 + (gif[at] & 0xFF);
            }
            at++;
            if (!metadata) {
                out.write(gif, start, at - start);
            }
        }
        out.write(gif, at, gif.length - at);
        return out.toByteArray();
    }

    /** Asserts two GIFs decode, by the library's own decoder, to the same pixels. */
    private static void assertSameFrames(String name, byte[] expected, byte[] actual)
            throws IOException {
        GifDecoder before = GifDecoder.parse(expected);
        GifDecoder after = GifDecoder.parse(actual);
        assertEquals(name, before.getFrameCount(), after.getFrameCount());
        assertEquals(name, before.getWidth(), after.getWidth());
        for (int i = 0; i < before.getFrameCount(); i++) {
            assertArrayEquals(name + " frame " + i, before.advance(), after.advance());
        }
    }

    // ---------- Matroska ----------

    @Test
    public void matroskaKeepsTagsAndNeverMovesACluster() throws IOException {
        byte[] cover = corpus("skia_grayscale.jpg");
        for (String name : new String[] {"androidx_sample.mkv",
                "chromium_bear-spherical-metadata.webm", "chromium_bear-av1.webm",
                "chromium_bear-320x240-vp9_profile2.webm", "chromium_colour_header_only.webm",
                "chromium_testsrc-no-durations-h264.mkv"}) {
            File file = copy(name, name.substring(name.lastIndexOf('.')));
            byte[] original = read(file);
            MediaTags before = MediaTags.open(file);
            assertFalse(name, before.isReadOnly());
            assertTrue(name, before.setTitle("Lake at dawn"));
            assertTrue(name, before.setDescription("Described"));
            assertTrue(name, before.setAuthor("Ana Ñúñez"));
            assertTrue(name, before.setCopyright("CC0"));
            assertTrue(name, before.setSoftware("CameraView"));
            assertTrue(name, before.setCaptureTime(TIME));
            assertTrue(name, before.setCoverArt(cover));
            // Matroska has no place for these, and no XMP.
            assertFalse(name, before.setLocation(somewhere()));
            assertFalse(name, before.setXmp(Xmp.NS_DC, "source", "Nowhere"));
            before.save();

            MediaTags after = MediaTags.open(file);
            assertEquals(name, "Lake at dawn", after.getTitle());
            assertEquals(name, "Described", after.getDescription());
            assertEquals(name, "Ana Ñúñez", after.getAuthor());
            assertEquals(name, "CC0", after.getCopyright());
            assertEquals(name, "CameraView", after.getSoftware());
            assertEquals(name, TIME, after.getCaptureTime());
            assertArrayEquals(name, cover, after.getCoverArt());
            MediaTags originalTags = MediaTags.read(original);
            assertEquals(name, Arrays.toString(originalTags.getVideoSize()),
                    Arrays.toString(after.getVideoSize()));
            assertEquals(name, originalTags.getSphericalVideo() == null,
                    after.getSphericalVideo() == null);
            assertSameMedia(name, original, read(file));

            assertTrue(name, after.setTitle(null));
            assertTrue(name, after.setCaptureTime(-1));
            assertTrue(name, after.setCoverArt(null));
            assertTrue(name, after.setDescription(null));
            after.save();
            MediaTags cleared = MediaTags.open(file);
            assertNull(name, cleared.getTitle());
            assertEquals(name, -1, cleared.getCaptureTime());
            assertNull(name, cleared.getCoverArt());
            assertNull(name, cleared.getDescription());
            assertEquals(name, "Ana Ñúñez", cleared.getAuthor());
            assertSameMedia(name, original, read(file));
        }
    }

    /**
     * The libwebm VP9 file leaves 110 bytes for its SeekHead, and the device proof's fields and
     * cover need more once Info takes the room after it: the entries that do not fit go in a
     * second SeekHead at the end, which the first points to. Every length of text around that
     * size saves, and a second save, which moves the tags again, keeps every entry right.
     */
    @Test
    public void aSeekHeadThatOutgrowsItsRoomGainsASecond() throws IOException {
        byte[] cover = corpus("skia_non_interleaved_420_64x64.jpg");
        boolean split = false;
        for (int extra = 0; extra <= 40; extra += 4) {
            String name = "software +" + extra;
            File file = copy("chromium_bear-320x240-vp9_profile2.webm", ".webm");
            byte[] original = read(file);
            char[] more = new char[extra];
            Arrays.fill(more, '!');
            String software = "CameraView device proof" + new String(more);
            MediaTags tags = MediaTags.open(file);
            assertTrue(name, tags.setTitle("Proof title"));
            assertTrue(name, tags.setDescription("Proof description"));
            assertTrue(name, tags.setAuthor("Proof author"));
            assertTrue(name, tags.setCopyright("CC0 proof"));
            assertTrue(name, tags.setSoftware(software));
            assertTrue(name, tags.setCaptureTime(1_600_000_000_000L));
            assertTrue(name, tags.setCoverArt(cover));
            tags.save();

            byte[] written = read(file);
            MediaTags after = MediaTags.open(file);
            assertEquals(name, "Proof title", after.getTitle());
            assertEquals(name, "Proof description", after.getDescription());
            assertEquals(name, software, after.getSoftware());
            assertEquals(name, 1_600_000_000_000L, after.getCaptureTime());
            assertArrayEquals(name, cover, after.getCoverArt());
            assertSameMedia(name, original, written);
            assertListed(name, written, MatroskaWriter.ID_CUES, MatroskaContainer.ID_INFO,
                    MatroskaContainer.ID_TAGS, MatroskaContainer.ID_ATTACHMENTS);
            int seekHeads = 0;
            for (MatroskaWriter.Element element
                    : MatroskaWriter.layout(ByteSource.of(written)).elements) {
                seekHeads += element.id == MatroskaWriter.ID_SEEK_HEAD ? 1 : 0;
            }
            assertTrue(name, seekHeads <= 2);
            split |= seekHeads == 2;
            // The first SeekHead keeps the cues' entry, for readers that look no further.
            assertTrue(name, firstSeekHead(written).containsKey((long) MatroskaWriter.ID_CUES));

            assertTrue(name, after.setDescription("A much longer description than before, "
                    + "which no longer fits where the tags were"));
            assertTrue(name, after.setAuthor(null));
            after.save();
            byte[] again = read(file);
            MediaTags reread = MediaTags.open(file);
            assertNull(name, reread.getAuthor());
            assertEquals(name, software, reread.getSoftware());
            assertArrayEquals(name, cover, reread.getCoverArt());
            assertSameMedia(name, original, again);
            assertListed(name, again, MatroskaWriter.ID_CUES, MatroskaContainer.ID_INFO,
                    MatroskaContainer.ID_TAGS, MatroskaContainer.ID_ATTACHMENTS);
        }
        assertTrue(split);
    }

    @Test
    public void aCoverAheadOfTheClustersIsInTheSeekHead() throws IOException {
        File file = copy("androidx_sample.mkv", ".mkv");
        byte[] original = read(file);
        byte[] cover = corpus("skia_non_interleaved_420_64x64.jpg");
        MediaTags tags = MediaTags.open(file);
        assertTrue(tags.setCoverArt(cover));
        tags.save();
        byte[] written = read(file);
        MatroskaWriter.Layout layout = MatroskaWriter.layout(ByteSource.of(written));
        MatroskaWriter.Element attachments = layout.first(MatroskaContainer.ID_ATTACHMENTS);
        assertNotNull(attachments);
        // In the Void mkvmerge leaves ahead of the clusters, and listed as Matroska asks.
        assertTrue(attachments.end <= layout.firstCluster);
        assertEquals(Long.valueOf(attachments.start - layout.data),
                firstSeekHead(written).get((long) MatroskaContainer.ID_ATTACHMENTS));
        assertSameMedia("androidx_sample.mkv", original, written);
        assertArrayEquals(cover, MediaTags.open(file).getCoverArt());
    }

    /** Asserts a seek entry for each ID finds an element of it. */
    private static void assertListed(String name, byte[] matroska, int... ids)
            throws IOException {
        Map<Long, Long> seeks = seeks(matroska);
        for (int id : ids) {
            Long position = seeks.get((long) id);
            assertNotNull(name + " lists " + Integer.toHexString(id), position);
            assertTrue(name + " finds " + Integer.toHexString(id), finds(matroska, id, position));
        }
    }

    /**
     * Asserts the clusters and cues of two Matroska files are the same bytes, and that every
     * seek entry of the second finds an element of the ID it names.
     */
    private static void assertSameMedia(String name, byte[] expected, byte[] actual)
            throws IOException {
        assertArrayEquals(name, media(expected), media(actual));
        Map<Long, Long> before = seeks(expected);
        Map<Long, Long> after = seeks(actual);
        MatroskaWriter.Layout layout = MatroskaWriter.layout(ByteSource.of(actual));
        for (Map.Entry<Long, Long> seek : after.entrySet()) {
            long id = seek.getKey();
            long position = seek.getValue();
            if (before.containsKey(id) && before.get(id) == position
                    && !finds(expected, id, position)) {
                // Wrong in the file as it came, and left as it was.
                continue;
            }
            assertTrue(name + " seek to " + Long.toHexString(id), finds(actual, id, position));
        }
        assertEquals(name, layout.first(MatroskaWriter.ID_SEEK_HEAD) != null,
                MatroskaWriter.layout(ByteSource.of(expected))
                        .first(MatroskaWriter.ID_SEEK_HEAD) != null);
    }

    /**
     * The SeekHead's entries, each position by the ID it finds: the first SeekHead's, and those
     * of a second one it points to.
     */
    private static Map<Long, Long> seeks(byte[] matroska) throws IOException {
        Map<Long, Long> seeks = firstSeekHead(matroska);
        Long second = seeks.get((long) MatroskaWriter.ID_SEEK_HEAD);
        if (second != null) {
            MatroskaWriter.Layout layout = MatroskaWriter.layout(ByteSource.of(matroska));
            for (MatroskaWriter.Element element : layout.elements) {
                if (element.start == layout.data + second
                        && element.id == MatroskaWriter.ID_SEEK_HEAD) {
                    for (Map.Entry<Long, Long> seek : seekHead(matroska, element).entrySet()) {
                        if (!seeks.containsKey(seek.getKey())) {
                            seeks.put(seek.getKey(), seek.getValue());
                        }
                    }
                }
            }
        }
        return seeks;
    }

    /** The first SeekHead's entries: each position by the ID it finds. */
    private static Map<Long, Long> firstSeekHead(byte[] matroska) throws IOException {
        MatroskaWriter.Layout layout = MatroskaWriter.layout(ByteSource.of(matroska));
        MatroskaWriter.Element seekHead = layout.first(MatroskaWriter.ID_SEEK_HEAD);
        return seekHead == null ? new HashMap<>() : seekHead(matroska, seekHead);
    }

    /** A SeekHead's entries: each position by the ID it finds. */
    private static Map<Long, Long> seekHead(byte[] matroska, MatroskaWriter.Element seekHead) {
        Map<Long, Long> seeks = new HashMap<>();
        byte[] head = Arrays.copyOfRange(matroska, (int) seekHead.start, (int) seekHead.end);
        MatroskaContainer.Header header = MatroskaContainer.header(head, 0, head.length);
        for (MatroskaContainer.Header seek : MatroskaContainer.children(head, header)) {
            if (seek.id != MatroskaWriter.ID_SEEK) {
                continue;
            }
            long id = -1;
            long position = -1;
            for (MatroskaContainer.Header field : MatroskaContainer.children(head, seek)) {
                if (field.id == MatroskaWriter.ID_SEEK_ID) {
                    id = MatroskaContainer.unsigned(head, field);
                } else if (field.id == MatroskaWriter.ID_SEEK_POSITION) {
                    position = MatroskaContainer.unsigned(head, field);
                }
            }
            seeks.put(id, position);
        }
        return seeks;
    }

    /** Whether an element of an ID is at a position in a Matroska file's segment. */
    private static boolean finds(byte[] matroska, long id, long position) throws IOException {
        MatroskaWriter.Layout layout = MatroskaWriter.layout(ByteSource.of(matroska));
        MatroskaContainer.Header found = MatroskaContainer.header(ByteSource.of(matroska),
                layout.data + position);
        return found != null && found.id == id;
    }

    /** The bytes of every cluster and cue, in order, and whatever follows a cluster of no size. */
    private static byte[] media(byte[] matroska) throws IOException {
        MatroskaWriter.Layout layout = MatroskaWriter.layout(ByteSource.of(matroska));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long end = layout.data;
        for (MatroskaWriter.Element element : layout.elements) {
            if (element.id == MatroskaContainer.ID_CLUSTER
                    || element.id == MatroskaWriter.ID_CUES) {
                out.write(matroska, (int) element.start, (int) (element.end - element.start));
            }
            end = element.end;
        }
        if (!layout.complete) {
            out.write(matroska, (int) end, (int) (layout.end - end));
        }
        return out.toByteArray();
    }

    // ---------- DNG and TIFF ----------

    @Test
    public void dngAndTiffAreWrittenInPlace() throws IOException {
        for (String name : new String[] {"skia_sample_1mp_rotated.dng",
                "skia_dng_with_preview.dng", "cameraview_s25_dngcreator_crop.dng",
                "libtiff_rgb-3c-8b.tiff"}) {
            File file = copy(name, name.substring(name.lastIndexOf('.')));
            byte[] original = read(file);
            MediaTags before = MediaTags.open(file);
            String make = before.getMake();
            assertFalse(name, before.isReadOnly());
            assertTrue(name, before.setTitle("Titre édité"));
            assertTrue(name, before.setDescription("Described"));
            assertTrue(name, before.setAuthor("Ana"));
            assertTrue(name, before.setCopyright("CC0"));
            assertTrue(name, before.setCaptureTime(TIME));
            assertTrue(name, before.setLocation(somewhere()));
            assertTrue(name, before.setHeading(123.5f));
            assertTrue(name, before.setOrientation(90, false));
            assertTrue(name, before.setAmbientConditions(new AmbientConditions.Builder()
                    .setTemperature(21.5).build()));
            assertTrue(name, before.setXmp(Xmp.NS_DC, "source", "Corpus"));
            before.save();

            byte[] written = read(file);
            // Nothing moved: only the header's pointer to IFD0 changed, and the new
            // directories follow what was there.
            assertTrue(name, written.length > original.length);
            assertArrayEquals(name, Arrays.copyOfRange(original, 0, 4),
                    Arrays.copyOfRange(written, 0, 4));
            assertArrayEquals(name, Arrays.copyOfRange(original, 8, original.length),
                    Arrays.copyOfRange(written, 8, original.length));

            MediaTags after = MediaTags.open(file);
            assertEquals(name, before.getFormat(), after.getFormat());
            assertEquals(name, "Titre édité", after.getTitle());
            assertEquals(name, "Described", after.getDescription());
            assertEquals(name, "Ana", after.getAuthor());
            assertEquals(name, "CC0", after.getCopyright());
            assertEquals(name, make, after.getMake());
            assertEquals(name, TIME, after.getCaptureTime());
            assertSomewhere(name, after.getLocation());
            assertEquals(name, 123.5f, after.getHeading(), 0.01f);
            assertEquals(name, 90, after.getRotation());
            assertEquals(name, 21.5, after.getAmbientConditions().getTemperature(), 0.01);
            assertEquals(name, "Corpus", after.getXmp(Xmp.NS_DC, "source"));
            // Read by ExifInterface too, as any other reader would.
            ExifInterface exif = new ExifInterface(file.getPath());
            assertEquals(name, "Described",
                    exif.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION));
            assertEquals(name, 47.6205, exif.getLatLong()[0], 1e-4);

            assertTrue(name, after.setTitle(null));
            assertTrue(name, after.setLocation(null));
            assertTrue(name, after.setCaptureTime(-1));
            after.save();
            MediaTags cleared = MediaTags.open(file);
            assertNull(name, cleared.getTitle());
            assertNull(name, cleared.getLocation());
            assertEquals(name, -1, cleared.getCaptureTime());
            assertEquals(name, "Described", cleared.getDescription());
            byte[] again = read(file);
            assertArrayEquals(name, Arrays.copyOfRange(original, 8, original.length),
                    Arrays.copyOfRange(again, 8, original.length));
        }
    }

    /**
     * Android's DngCreator, here on a Galaxy S25 Ultra, keeps its Exif fields in IFD0 and writes
     * no Exif directory, so an edit makes one, at the end of a file larger than the start the
     * Exif reader looks in for its own tags. The title and the conditions, which only those tags
     * hold, are still read back.
     */
    @Test
    public void aLargeDngWithoutAnExifDirectoryKeepsEveryField() throws IOException {
        File file = copy("cameraview_s25_dngcreator_crop.dng", ".dng");
        byte[] original = read(file);
        assertNull(TiffEdit.read(ByteSource.of(original), 0).exif());
        assertTrue(original.length > 256 * 1024);
        MediaTags tags = MediaTags.open(file);
        assertEquals(MediaTags.FORMAT_DNG, tags.getFormat());
        assertEquals("samsung", tags.getMake());
        assertTrue(tags.setTitle("Titre édité"));
        assertTrue(tags.setAuthor("Ana Ñúñez"));
        assertTrue(tags.setAmbientConditions(new AmbientConditions.Builder()
                .setTemperature(21.5).setHumidity(40).setPressure(1013.2).build()));
        assertTrue(tags.setCaptureTime(TIME));
        tags.save();

        byte[] written = read(file);
        assertArrayEquals(Arrays.copyOfRange(original, 8, original.length),
                Arrays.copyOfRange(written, 8, original.length));
        TiffEdit.Tiff tiff = TiffEdit.read(ByteSource.of(written), Integer.MAX_VALUE);
        assertNotNull(tiff.exif());
        // ImageTitle, Photographer, Temperature, Humidity and Pressure.
        for (int tag : new int[] {0xA436, 0xA437, 0x9400, 0x9401, 0x9402}) {
            assertTrue(Integer.toHexString(tag), tiff.exif().entries.containsKey(tag));
        }
        MediaTags after = MediaTags.open(file);
        assertEquals("Titre édité", after.getTitle());
        assertEquals("Ana Ñúñez", after.getAuthor());
        assertEquals(21.5, after.getAmbientConditions().getTemperature(), 0.01);
        assertEquals(40, after.getAmbientConditions().getHumidity(), 0.01);
        assertEquals(1013.2, after.getAmbientConditions().getPressure(), 0.01);
        assertEquals(TIME, after.getCaptureTime());
        assertEquals("samsung", after.getMake());

        assertTrue(after.setTitle(null));
        assertTrue(after.setAmbientConditions(null));
        after.save();
        MediaTags cleared = MediaTags.open(file);
        assertNull(cleared.getTitle());
        assertNull(cleared.getAmbientConditions());
        assertEquals("Ana Ñúñez", cleared.getAuthor());
    }

    @Test
    public void aDngKeepsItsOwnPacketAndOrientationTag() throws IOException {
        File file = copy("skia_sample_1mp_rotated.dng", ".dng");
        MediaTags before = MediaTags.open(file);
        String tool = before.getXmp(Xmp.NS_XMP, "CreatorTool");
        assertTrue(before.setOrientation(180, false));
        assertTrue(before.setXmp("http://ns.example.com/test/1.0/", "label", "Kept"));
        before.save();
        MediaTags after = MediaTags.open(file);
        assertEquals(180, after.getRotation());
        assertEquals(tool, after.getXmp(Xmp.NS_XMP, "CreatorTool"));
        assertEquals("Kept", after.getXmp("http://ns.example.com/test/1.0/", "label"));
        TiffEdit.Tiff tiff = TiffEdit.read(ByteSource.of(read(file)), 4096);
        assertEquals(3, Bytes.u16le(tiff.ifd0().entries.get(0x0112).value, 0));
    }

    // ---------- Sidecars ----------

    @Test
    public void aCamerasRawKeepsItsChangesInASidecar() throws IOException {
        byte[] raw = rawWithMakerNote();
        File file = MediaFixtures.file(raw, ".nef");
        mFiles.add(file);
        MediaTags tags = MediaTags.open(file);
        assertEquals(MediaTags.FORMAT_TIFF, tags.getFormat());
        assertEquals("NIKON", tags.getMake());
        assertFalse(tags.isReadOnly());
        assertTrue(tags.setTitle("Heron"));
        assertTrue(tags.setMake("Nikon"));
        assertTrue(tags.setCaptureTime(TIME));
        assertTrue(tags.setLocation(somewhere()));
        assertTrue(tags.setOrientation(270, false));
        tags.save();

        // The raw is untouched, and the sidecar is named as Lightroom names one.
        assertArrayEquals(raw, read(file));
        File sidecar = SidecarContainer.sidecarOf(file);
        assertTrue(sidecar.getName().endsWith(".xmp"));
        assertFalse(sidecar.getName().contains(".nef"));
        assertTrue(sidecar.isFile());
        Xmp packet = Xmp.parse(Files.readAllBytes(sidecar.toPath()));
        assertEquals("Heron", packet.get(Xmp.NS_DC, "title"));

        MediaTags after = MediaTags.open(file);
        assertEquals("Heron", after.getTitle());
        // The sidecar's say is read ahead of the raw's own.
        assertEquals("Nikon", after.getMake());
        assertEquals(TIME, after.getCaptureTime());
        assertSomewhere("raw", after.getLocation());
        assertEquals(270, after.getRotation());
        // What the raw itself holds cannot be taken out of it.
        assertFalse(after.setMake(null));
        assertEquals("Nikon", after.getMake());
        assertFalse(after.setCaptureTime(-1));
        assertEquals(TIME, after.getCaptureTime());
        assertTrue(after.setTitle(null));
        assertTrue(after.setLocation(null));
        assertTrue(after.setMake("NIKON"));
        after.save();
        MediaTags cleared = MediaTags.open(file);
        assertNull(cleared.getTitle());
        assertNull(cleared.getLocation());
        assertArrayEquals(raw, read(file));
    }

    @Test
    public void aSidecarNamedAfterTheWholeFileIsReadAndKept() throws IOException {
        File file = MediaFixtures.file(rawWithMakerNote(), ".nef");
        mFiles.add(file);
        File darktable = new File(file.getPath() + ".xmp");
        mFiles.add(darktable);
        Xmp packet = Xmp.empty();
        packet.setAlt(Xmp.NS_DC, "title", "From darktable");
        Files.write(darktable.toPath(), packet.toBytes());
        MediaTags tags = MediaTags.open(file);
        assertEquals("From darktable", tags.getTitle());
        assertTrue(tags.setAuthor("Ana"));
        tags.save();
        assertEquals("Ana", Xmp.parse(Files.readAllBytes(darktable.toPath()))
                .get(Xmp.NS_DC, "creator"));
        assertEquals(darktable.getAbsoluteFile(), SidecarContainer.sidecarOf(file));
        String name = file.getName();
        assertFalse(new File(file.getParentFile(),
                name.substring(0, name.lastIndexOf('.')) + ".xmp").exists());
    }

    @Test
    public void aRawWithAHeaderOfItsOwnKeepsASidecar() throws IOException {
        // Olympus's header, which says outright that the file is a camera's own.
        byte[] orf = rawWithMakerNote();
        orf[2] = 'R';
        orf[3] = 'O';
        File file = MediaFixtures.file(orf, ".orf");
        mFiles.add(file);
        MediaTags tags = MediaTags.open(file);
        assertTrue(tags.setDescription("Olympus"));
        tags.save();
        assertArrayEquals(orf, read(file));
        assertEquals("Olympus", MediaTags.open(file).getDescription());
    }

    @Test
    public void amrKeepsEverythingInASidecar() throws IOException {
        File file = copy("androidx_sample_nb.amr", ".amr");
        byte[] original = read(file);
        MediaTags tags = MediaTags.open(file);
        assertEquals(MediaTags.FORMAT_AMR, tags.getFormat());
        assertFalse(tags.isReadOnly());
        assertTrue(tags.setTitle("Memo"));
        assertTrue(tags.setAuthor("Ana"));
        assertTrue(tags.setCaptureTime(TIME));
        assertTrue(tags.setLocation(somewhere()));
        // Sound has no orientation.
        assertFalse(tags.setOrientation(90, false));
        tags.save();
        assertArrayEquals(original, read(file));
        assertTrue(SidecarContainer.sidecarOf(file).isFile());
        MediaTags after = MediaTags.open(file);
        assertEquals("Memo", after.getTitle());
        assertEquals("Ana", after.getAuthor());
        assertEquals(TIME, after.getCaptureTime());
        assertSomewhere("amr", after.getLocation());

        // A sidecar left with nothing in it is deleted.
        assertTrue(after.setTitle(null));
        assertTrue(after.setAuthor(null));
        assertTrue(after.setCaptureTime(-1));
        assertTrue(after.setLocation(null));
        after.save();
        assertFalse(SidecarContainer.sidecarOf(file).exists());
        assertNull(MediaTags.open(file).getTitle());
    }

    @Test
    public void aSidecarFormatReadInMemoryIsReadOnly() throws IOException {
        MediaTags amr = MediaTags.read(corpus("androidx_sample_nb.amr"));
        assertTrue(amr.isReadOnly());
        assertFalse(amr.setTitle("Nowhere"));
    }

    /**
     * A little-endian TIFF as a camera's raw format writes one: IFD0 with the maker and an Exif
     * directory holding the time it was taken and the maker's notes.
     */
    static byte[] rawWithMakerNote() {
        byte[] make = ascii("NIKON\0");
        byte[] time = ascii("2020:01:02 03:04:05\0");
        byte[] note = ascii("Nikon\0\u0002\u0010\0\0MM\0*\0\0\0\u0008");
        int ifd0 = 8;
        int exif = ifd0 + 2 + 2 * 12 + 4;
        int values = exif + 2 + 2 * 12 + 4;
        byte[] tiff = new byte[values + make.length + time.length + note.length];
        tiff[0] = 'I';
        tiff[1] = 'I';
        Bytes.put16le(tiff, 2, 42);
        Bytes.put32le(tiff, 4, ifd0);
        Bytes.put16le(tiff, ifd0, 2);
        entry(tiff, ifd0 + 2, 0x010F, 2, make.length, values);
        entry(tiff, ifd0 + 14, 0x8769, 4, 1, exif);
        Bytes.put16le(tiff, exif, 2);
        entry(tiff, exif + 2, 0x9003, 2, time.length, values + make.length);
        entry(tiff, exif + 14, 0x927C, 7, note.length, values + make.length + time.length);
        System.arraycopy(make, 0, tiff, values, make.length);
        System.arraycopy(time, 0, tiff, values + make.length, time.length);
        System.arraycopy(note, 0, tiff, values + make.length + time.length, note.length);
        return tiff;
    }

    private static void entry(byte[] tiff, int at, int tag, int type, int count, int value) {
        Bytes.put16le(tiff, at, tag);
        Bytes.put16le(tiff, at + 2, type);
        Bytes.put32le(tiff, at + 4, count);
        Bytes.put32le(tiff, at + 8, value);
    }

    private static byte[] ascii(String text) {
        return MediaFixtures.ascii(text);
    }

    private static byte[] read(File file) throws IOException {
        return Files.readAllBytes(file.toPath());
    }
}
