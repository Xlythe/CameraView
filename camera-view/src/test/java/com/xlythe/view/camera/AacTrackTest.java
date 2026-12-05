package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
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

/**
 * Sound recorded apart from a movie, written into it once finished: an AAC track whose edit
 * list starts the sound at the movie's first frame, with the movie's own samples left where
 * they were.
 */
@RunWith(RobolectricTestRunner.class)
public class AacTrackTest {
    /** A silent AAC LC frame for one channel, as encoders write one. */
    private static final byte[] SILENT_FRAME = {0x21, 0x10, 0x04, 0x60, (byte) 0x8C, 0x1C};

    /** AAC LC, 48 kHz, one channel. */
    private static final byte[] DECODER_CONFIG = {0x11, (byte) 0x88};

    @Rule
    public final TemporaryFolder mFolder = new TemporaryFolder();

    /**
     * Sound that started before the movie loses its frames up to the movie's first frame,
     * priming and all, to the nearest frame; sound that started after it waits behind silence.
     */
    @Test
    public void theSoundIsLinedUpWithTheFirstFrame() {
        // Started 100 ms early, primed by 2048 samples: 6848 samples, nearest 7 frames.
        assertArrayEquals(new long[] {7, 0}, AacTrack.alignment(-100_000, 2048, 48_000));
        // Started on the frame: only the priming's two frames go.
        assertArrayEquals(new long[] {2, 0}, AacTrack.alignment(0, 2048, 48_000));
        // Started 100 ms late: the priming eats into the wait.
        assertArrayEquals(new long[] {0, 57_333}, AacTrack.alignment(100_000, 2048, 48_000));
    }

    /** The sample entry carries the channels, the rate and the decoder configuration. */
    @Test
    public void theSampleEntryDescribesTheSound() {
        AacTrack.Format format = new AacTrack.Format(48_000, 2, 192_000, DECODER_CONFIG);
        byte[] entry = AacTrack.sampleEntry(format, 700);
        assertEquals("mp4a", Bytes.fourCc(entry, 4));
        assertEquals(2, Bytes.u16(entry, 8 + 16));
        assertEquals(16, Bytes.u16(entry, 8 + 18));
        assertEquals(48_000, Bytes.u32(entry, 8 + 24) >> 16);
        IsoBoxes.Box esds = IsoBoxes.find(IsoBoxes.children(entry, 8 + 28, entry.length),
                "esds");
        assertNotNull(esds);
        byte[] body = Arrays.copyOfRange(entry, (int) esds.data(), (int) esds.end());
        // The decoder configuration follows its descriptor tag and one-byte length.
        int at = indexOf(body, new byte[] {0x05, 2, DECODER_CONFIG[0], DECODER_CONFIG[1]});
        assertTrue("the decoder configuration is in the esds", at > 0);
        assertTrue("AAC in the decoder config descriptor", indexOf(body, new byte[] {0x40, 0x15}) > 0);
    }

    /** The frames kept for a time are those started within it, and never none. */
    @Test
    public void framesAreKeptUntilTheMovieEnds() {
        assertEquals("1024 samples last 21333.3 us", 1, AacTrack.framesFor(21_333, 48_000));
        assertEquals(2, AacTrack.framesFor(21_334, 48_000));
        assertEquals("46.875 frames to the second", 47, AacTrack.framesFor(1_000_000, 48_000));
        assertEquals(1, AacTrack.framesFor(0, 48_000));
        assertEquals(1, AacTrack.framesFor(-5_000, 48_000));
    }

    /**
     * Written into a movie with no sound, the frames land in an mdat of their own at the end,
     * found by a sound track with one sample per frame and an edit that skips to the first
     * frame; the movie's own samples stay where they were, and the frames past its end are left
     * out.
     */
    @Test
    public void theSoundIsWrittenIntoTheMovie() throws IOException {
        File video = copy("androidx_h265_bframes.mp4");
        byte[] before = Files.readAllBytes(video.toPath());
        long[] framesBefore = Mp4Container.videoFrameTimesUs(video);
        File frames = mFolder.newFile("sound.aac");
        int count = 100;
        int[] sizes = new int[count];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < count; i++) {
            out.write(SILENT_FRAME);
            sizes[i] = SILENT_FRAME.length;
        }
        Files.write(frames.toPath(), out.toByteArray());
        AacTrack.Format format = new AacTrack.Format(48_000, 1, 96_000, DECODER_CONFIG);

        assertTrue(Mp4Container.addAudio(video, frames, sizes, format, -50_000, 2048));

        byte[] after = Files.readAllBytes(video.toPath());
        assertArrayEquals("the movie's samples never move", framesBefore,
                Mp4Container.videoFrameTimesUs(video));
        IsoBoxes.Box moov = IsoBoxes.find(IsoBoxes.children(after, 0, after.length), "moov");
        assertNotNull(moov);
        IsoBoxes.Box sound = null;
        for (IsoBoxes.Box trak : IsoBoxes.children(after, moov, 0)) {
            if (!"trak".equals(trak.type)) {
                continue;
            }
            IsoBoxes.Box hdlr = IsoBoxes.path(after, trak, "mdia", "hdlr");
            if (hdlr != null && "soun".equals(Bytes.fourCc(after, (int) hdlr.data() + 8))) {
                sound = trak;
            }
        }
        assertNotNull("a sound track", sound);
        IsoBoxes.Box stbl = IsoBoxes.path(after, sound, "mdia", "minf", "stbl");
        // 50 ms early plus the priming is 4448 samples: the first four frames are left out. The
        // movie lasts a second, which 47 frames cover; the 49 after them would run 1045 ms on
        // past it.
        int kept = 47;
        IsoBoxes.Box stsz = IsoBoxes.find(IsoBoxes.children(after, stbl, 0), "stsz");
        assertEquals(kept, Bytes.u32(after, (int) stsz.data() + 8));
        IsoBoxes.Box stts = IsoBoxes.find(IsoBoxes.children(after, stbl, 0), "stts");
        assertEquals(kept, Bytes.u32(after, (int) stts.data() + 8));
        assertEquals(1024, Bytes.u32(after, (int) stts.data() + 12));
        IsoBoxes.Box stco = IsoBoxes.find(IsoBoxes.children(after, stbl, 0), "stco");
        long offset = Bytes.u32(after, (int) stco.data() + 8);
        assertEquals("the frames start the new mdat at the old end", before.length + 8, offset);
        assertArrayEquals(SILENT_FRAME, Arrays.copyOfRange(after, (int) offset,
                (int) offset + SILENT_FRAME.length));
        IsoBoxes.Box elst = IsoBoxes.path(after, sound, "edts", "elst");
        assertNotNull(elst);
        assertEquals("one edit", 1, Bytes.u32(after, (int) elst.data() + 4));
        assertEquals("from the track's start, which Android 9 reads too", 0,
                Bytes.u32(after, (int) elst.data() + 12));
        IsoBoxes.Box mdhd = IsoBoxes.path(after, sound, "mdia", "mdhd");
        assertEquals(48_000, Bytes.u32(after, (int) mdhd.data() + 12));
        assertEquals(kept * 1024L, Bytes.u32(after, (int) mdhd.data() + 16));
        IsoBoxes.Box mvhd = IsoBoxes.find(IsoBoxes.children(after, moov, 0), "mvhd");
        assertEquals("the edit plays the sound for the movie's length",
                Bytes.u32(after, (int) mvhd.data() + 16), Bytes.u32(after, (int) elst.data() + 8));

        assertFalse("a movie with sound takes no more",
                Mp4Container.addAudio(video, frames, sizes, format, 0, 2048));
    }

    /** No frames, or fewer bytes than the sizes say, leave the movie as it was. */
    @Test
    public void missingFramesLeaveTheMovieAlone() throws IOException {
        File video = copy("androidx_h265_bframes.mp4");
        byte[] before = Files.readAllBytes(video.toPath());
        File frames = mFolder.newFile("short.aac");
        Files.write(frames.toPath(), SILENT_FRAME);
        AacTrack.Format format = new AacTrack.Format(48_000, 1, 96_000, DECODER_CONFIG);

        assertFalse(Mp4Container.addAudio(video, frames, new int[0], format, 0, 2048));
        assertFalse(Mp4Container.addAudio(video, frames, new int[] {6, 6}, format, 0, 2048));

        assertArrayEquals(before, Files.readAllBytes(video.toPath()));
    }

    private File copy(String name) throws IOException {
        File file = mFolder.newFile(name);
        try (InputStream in = AacTrackTest.class.getResourceAsStream("/media/" + name)) {
            assertNotNull(name, in);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            Files.write(file.toPath(), out.toByteArray());
        }
        return file;
    }

    private static int indexOf(byte[] data, byte[] pattern) {
        for (int i = 0; i + pattern.length <= data.length; i++) {
            boolean match = true;
            for (int j = 0; j < pattern.length && match; j++) {
                match = data[i + j] == pattern[j];
            }
            if (match) {
                return i;
            }
        }
        return -1;
    }
}
