package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Carrying a recording's spherical and HDR boxes onto an exported copy, on real MP4s from the
 * corpus with the boxes taken out as media3's muxer leaves them out.
 */
@RunWith(RobolectricTestRunner.class)
public class VideoDescriptionTest {
    @Rule public final TemporaryFolder mFolder = new TemporaryFolder();

    /** colr, nclx: BT.2020 primaries, the PQ transfer, the BT.2020 matrix, limited range. */
    static final byte[] COLR_PQ = IsoBoxes.box("colr", MediaFixtures.ascii("nclx"),
            new byte[] {0, 9, 0, 16, 0, 9, 0});

    /** mdcv: BT.2020's primaries and D65 white, mastered from 0.005 to 1000 nits. */
    static final byte[] MDCV = IsoBoxes.box("mdcv", new byte[] {
            0x21, 0x34, (byte) 0x9B, (byte) 0xAA, // green: 0.170, 0.797 in 0.00002s
            0x19, (byte) 0x96, 0x08, (byte) 0xFC, // blue: 0.131, 0.046
            (byte) 0x8A, 0x48, 0x39, 0x08, // red: 0.708, 0.292
            0x3D, 0x13, 0x40, 0x42, // white: 0.3127, 0.3290
            0x00, (byte) 0x98, (byte) 0x96, (byte) 0x80, // 1000 nits in 0.0001s
            0x00, 0x00, 0x00, 0x32}); // 0.005 nits

    /** clli: content up to 1000 nits, averaging 400 a frame at most. */
    static final byte[] CLLI = IsoBoxes.box("clli", new byte[] {0x03, (byte) 0xE8, 0x01,
            (byte) 0x90});

    private static byte[] corpus(String name) throws IOException {
        try (InputStream in = VideoDescriptionTest.class.getResourceAsStream("/media/" + name)) {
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

    private File file(String name, byte[] bytes) throws IOException {
        File file = mFolder.newFile(name);
        Files.write(file.toPath(), bytes);
        return file;
    }

    /** A corpus MP4 with boxes added to its video, as a camera that writes them records it. */
    private File withBoxes(String name, List<byte[]> entry, List<byte[]> track)
            throws IOException {
        File file = file("source-" + name, corpus(name));
        Mp4Container container;
        try (ByteSource source = ByteSource.of(file)) {
            container = Mp4Container.read(source, true);
        }
        assertTrue(container.addVideoBoxes(entry, track));
        container.save(file);
        return file;
    }

    private static Mp4Container read(File file) throws IOException {
        try (ByteSource source = ByteSource.of(file)) {
            return Mp4Container.read(source, false);
        }
    }

    /** The bytes of a file's top-level mdat, where its samples are. */
    private static byte[] samples(File file) throws IOException {
        byte[] bytes = Files.readAllBytes(file.toPath());
        for (IsoBoxes.Box box : IsoBoxes.children(bytes, 0, bytes.length)) {
            if ("mdat".equals(box.type)) {
                return Arrays.copyOfRange(bytes, (int) box.offset, (int) box.end());
            }
        }
        throw new AssertionError("No mdat");
    }

    /** Where a file's mdat starts. */
    private static long samplesAt(File file) throws IOException {
        byte[] bytes = Files.readAllBytes(file.toPath());
        return IsoBoxes.find(IsoBoxes.children(bytes, 0, bytes.length), "mdat").offset;
    }

    @Test
    public void aSphericalVideoKeepsItsProjection() throws IOException {
        File source = file("recording.mp4", corpus("chromium_spherical.mp4"));
        File copy = file("clip.mp4", MediaTestFiles.withoutVideoBoxes(
                corpus("chromium_spherical.mp4"), "st3d", "sv3d"));
        assertNull(MediaTags.open(copy).getSphericalVideo());
        byte[] samples = samples(copy);
        long samplesAt = samplesAt(copy);

        assertTrue(VideoDescription.carry(source, copy, true));

        MediaTags.SphericalVideo expected = MediaTags.open(source).getSphericalVideo();
        MediaTags.SphericalVideo actual = MediaTags.open(copy).getSphericalVideo();
        assertNotNull(actual);
        assertEquals(expected.getProjection(), actual.getProjection());
        assertEquals(expected.getStereoMode(), actual.getStereoMode());
        assertEquals(expected.getPoseYawDegrees(), actual.getPoseYawDegrees(), 0f);
        assertEquals(expected.getCropTop(), actual.getCropTop(), 0);
        Mp4Container from = read(source);
        Mp4Container to = read(copy);
        assertArrayEquals(from.videoEntryBox("st3d"), to.videoEntryBox("st3d"));
        assertArrayEquals(from.videoEntryBox("sv3d"), to.videoEntryBox("sv3d"));
        // The samples never moved, so every chunk offset still finds them.
        assertEquals(samplesAt, samplesAt(copy));
        assertArrayEquals(samples, samples(copy));
        assertEquals(MediaTags.open(source).getVideoSize()[0],
                MediaTags.open(copy).getVideoSize()[0]);

        // Once is enough.
        byte[] carried = Files.readAllBytes(copy.toPath());
        assertFalse(VideoDescription.carry(source, copy, true));
        assertArrayEquals(carried, Files.readAllBytes(copy.toPath()));
    }

    @Test
    public void aCopyWhoseGeometryChangedIsNotSpherical() throws IOException {
        File source = file("recording.mp4", corpus("chromium_spherical.mp4"));
        byte[] stripped = MediaTestFiles.withoutVideoBoxes(corpus("chromium_spherical.mp4"),
                "st3d", "sv3d");
        File copy = file("clip.mp4", stripped);
        assertFalse(VideoDescription.carry(source, copy, false));
        assertArrayEquals(stripped, Files.readAllBytes(copy.toPath()));
        assertNull(MediaTags.open(copy).getSphericalVideo());
    }

    @Test
    public void versionOneGoesBackInTheTrack() throws IOException {
        String rdf = "<rdf:SphericalVideo xmlns:rdf=\"" + Xmp.NS_RDF + "\" xmlns:GSpherical=\""
                + Xmp.NS_SPHERICAL + "\"><GSpherical:Spherical>true</GSpherical:Spherical>"
                + "<GSpherical:Stitched>true</GSpherical:Stitched>"
                + "<GSpherical:ProjectionType>equirectangular</GSpherical:ProjectionType>"
                + "</rdf:SphericalVideo>";
        byte[] v1 = IsoBoxes.uuidBox(Mp4Container.SPHERICAL_UUID, MediaFixtures.utf8(rdf));
        File source = withBoxes("androidx_h265_bframes.mp4", Collections.<byte[]>emptyList(),
                Collections.singletonList(v1));
        File copy = file("clip.mp4", corpus("androidx_h265_bframes.mp4"));
        byte[] samples = samples(copy);

        assertTrue(VideoDescription.carry(source, copy, true));

        MediaTags.SphericalVideo sphere = MediaTags.open(copy).getSphericalVideo();
        assertNotNull(sphere);
        assertEquals(MediaTags.SphericalVideo.PROJECTION_EQUIRECTANGULAR, sphere.getProjection());
        assertArrayEquals(v1, read(copy).sphericalV1Box());
        assertArrayEquals(samples, samples(copy));
    }

    @Test
    public void anHdrCopyKeepsItsColoursAndLightLevels() throws IOException {
        // HDR10 that says so only in its HEVC parameters, as an encoder may leave it.
        String name = "chromium_bear-1280x720-hevc-10bit-hdr10.mp4";
        File source = withBoxes(name, Arrays.asList(COLR_PQ, MDCV, CLLI),
                Collections.<byte[]>emptyList());
        File copy = file("clip.mp4", corpus(name));
        assertEquals(MediaTags.TRANSFER_PQ, MediaTags.open(copy).getVideoTransfer());
        byte[] samples = samples(copy);

        assertTrue(VideoDescription.carry(source, copy, true));

        Mp4Container to = read(copy);
        assertArrayEquals(COLR_PQ, to.videoEntryBox("colr"));
        assertArrayEquals(MDCV, to.videoEntryBox("mdcv"));
        assertArrayEquals(CLLI, to.videoEntryBox("clli"));
        assertEquals(MediaTags.TRANSFER_PQ, MediaTags.open(copy).getVideoTransfer());
        assertArrayEquals(samples, samples(copy));
    }

    @Test
    public void aCopyWithAColourBoxOfItsOwnKeepsIt() throws IOException {
        // AV1 in PQ, with its moov ahead of its samples.
        String name = "chromium_staircase-pq-av1-st-2094-50-rndr.mp4";
        File source = withBoxes(name, Arrays.asList(MDCV, CLLI),
                Collections.<byte[]>emptyList());
        File copy = file("clip.mp4", corpus(name));
        byte[] colr = read(copy).videoEntryBox("colr");
        byte[] samples = samples(copy);
        long samplesAt = samplesAt(copy);

        assertTrue(VideoDescription.carry(source, copy, true));

        Mp4Container to = read(copy);
        assertArrayEquals(colr, to.videoEntryBox("colr"));
        assertArrayEquals(MDCV, to.videoEntryBox("mdcv"));
        assertArrayEquals(CLLI, to.videoEntryBox("clli"));
        // The grown moov moved to the end, and the samples stayed where the offsets say.
        assertEquals(samplesAt, samplesAt(copy));
        assertArrayEquals(samples, samples(copy));
        assertEquals(MediaTags.TRANSFER_PQ, MediaTags.open(copy).getVideoTransfer());
    }

    @Test
    public void aCopyToneMappedToStandardRangeIsNotLabelledHdr() throws IOException {
        File source = withBoxes("chromium_bear-1280x720-hevc-10bit-hdr10.mp4",
                Arrays.asList(COLR_PQ, MDCV, CLLI), Collections.<byte[]>emptyList());
        byte[] sdr = corpus("androidx_h265_bframes.mp4");
        File copy = file("clip.mp4", sdr);
        assertFalse(MediaTags.open(copy).getVideoTransfer() == MediaTags.TRANSFER_PQ);

        assertFalse(VideoDescription.carry(source, copy, true));

        assertArrayEquals(sdr, Files.readAllBytes(copy.toPath()));
        assertNull(read(copy).videoEntryBox("mdcv"));
    }

    @Test
    public void anIccColourBoxIsNotADescriptionToCarry() throws IOException {
        byte[] icc = IsoBoxes.box("colr", MediaFixtures.ascii("prof"), new byte[16]);
        File source = withBoxes("androidx_h265_bframes.mp4", Collections.singletonList(icc),
                Collections.<byte[]>emptyList());
        assertNull(read(source).videoEntryBox("colr"));
    }

    @Test
    public void whatIsNotAnMp4CarriesNothing() throws IOException {
        File source = file("recording.mp4", corpus("chromium_spherical.mp4"));
        File copy = file("clip.webm", corpus("chromium_bear-av1.webm"));
        assertFalse(VideoDescription.carry(source, copy, true));
    }
}
