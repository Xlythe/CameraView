package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Which edit lists media3 reads as an AAC encoder's priming, on movies built here: 4 s of 48 kHz
 * sound in 1024-sample frames, the 190 frames an encoder that primes with 2112 samples and pads to
 * a whole frame writes, and a movie timescale of 1000.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class SoundPrimingTest {
    /** The frames of sound: 2112 of priming, 192000 of sound, then padding to a whole frame. */
    private static final int FRAMES = 190;

    @Test
    public void anEditSkippingTheEncodersPrimingIsItsPriming() throws IOException {
        assertEquals(44_000, primingUs(movie("soun", 48_000, 1024, edit(0, 4_000, 2112))));
    }

    @Test
    public void aVersionOneEditReadsTheSame() throws IOException {
        assertEquals(44_000, primingUs(movie("soun", 48_000, 1024, edit(1, 4_000, 2112))));
    }

    @Test
    public void thePrimingIsCountedAtTheSoundsRateInWholeFrames() throws IOException {
        // A track timescale of twice the sample rate.
        assertEquals(44_000, primingUs(movie("soun", 96_000, 2048, edit(0, 4_000, 4224))));
    }

    @Test
    public void anEditSkippingMoreThanAFewFramesIsAShift() throws IOException {
        assertEquals(0, primingUs(movie("soun", 48_000, 1024, edit(0, 3_000, 4 * 1024))));
    }

    @Test
    public void anEditEndingWellBeforeTheSoundIsATrim() throws IOException {
        assertEquals(0, primingUs(movie("soun", 48_000, 1024, edit(0, 2_000, 2112))));
    }

    @Test
    public void anEditPastTheSoundsEndIsNotGapless() throws IOException {
        assertEquals(0, primingUs(movie("soun", 48_000, 1024, edit(0, 4_100, 2112))));
    }

    @Test
    public void twoEditsAreNotGapless() throws IOException {
        byte[] two = IsoBoxes.box("elst", ints(0, 2, 1_000, -1, 0x10000, 4_000, 2112, 0x10000));
        assertEquals(0, primingUs(movie("soun", 48_000, 1024, two)));
    }

    @Test
    public void soundWithoutAnEditHasNoPriming() throws IOException {
        assertEquals(0, primingUs(movie("soun", 48_000, 1024, null)));
    }

    @Test
    public void aVideoTrackIsNotSound() throws IOException {
        assertEquals(0, primingUs(movie("vide", 48_000, 1024, edit(0, 4_000, 2112))));
    }

    @Test
    public void aMovieThatIsNotThereHasNoPriming() {
        assertEquals(0, SoundPriming.durationUsOf(new File("/recordings/never-recorded.mp4")));
    }

    @Test
    public void theMoviesLengthLeavesOutThePaddingTheSoundsSamplesCount() throws IOException {
        // The 190 frames last 4.053 s, but the movie header says 4 s.
        assertEquals(4_000_000, movieUs(movie("soun", 48_000, 1024, edit(0, 4_000, 2112))));
    }

    @Test
    public void aVersionOneMovieHeaderReadsTheSame() throws IOException {
        ByteBuffer body = ByteBuffer.allocate(112);
        body.putInt(0x01000000).putLong(0).putLong(0).putInt(90_000).putLong(360_000);
        byte[] mvhd = IsoBoxes.box("mvhd", body.array());
        assertEquals(4_000_000, movieUs(IsoBoxes.box("moov", mvhd)));
    }

    @Test
    public void aMovieOfUnknownLengthSaysNone() throws IOException {
        byte[] mvhd = IsoBoxes.box("mvhd", ints(0, 0, 0, 1_000, -1), new byte[80]);
        assertEquals(0, movieUs(IsoBoxes.box("moov", mvhd)));
    }

    @Test
    public void aMovieWithoutAHeaderHasNoLength() throws IOException {
        assertEquals(0, movieUs(IsoBoxes.box("free", new byte[16])));
        assertEquals(0, SoundPriming.movieDurationUsOf(new File("/recordings/never-recorded.mp4")));
    }

    private static long movieUs(byte[] movie) throws IOException {
        try (ByteSource source = ByteSource.of(movie)) {
            return SoundPriming.movieDurationUsOf(source);
        }
    }

    private static long primingUs(byte[] movie) throws IOException {
        try (ByteSource source = ByteSource.of(movie)) {
            return SoundPriming.durationUsOf(source);
        }
    }

    /** An edit list of one edit, in a version 0 or 1 box. */
    private static byte[] edit(int version, long segmentMs, long mediaTime) {
        if (version == 0) {
            return IsoBoxes.box("elst", ints(0, 1, (int) segmentMs, (int) mediaTime, 0x10000));
        }
        ByteBuffer body = ByteBuffer.allocate(28);
        body.putInt(0x01000000).putInt(1).putLong(segmentMs).putLong(mediaTime).putInt(0x10000);
        return IsoBoxes.box("elst", body.array());
    }

    /**
     * A movie of one track with [handler], the sound's frames [delta] apart in a track timescale
     * of [timescale], at 48 kHz, and [elst] as its edit list, or none.
     */
    private static byte[] movie(String handler, int timescale, int delta, byte[] elst) {
        byte[] mvhd = IsoBoxes.box("mvhd", ints(0, 0, 0, 1_000, 4_000), new byte[80]);
        byte[] mdhd = IsoBoxes.box("mdhd", ints(0, 0, 0, timescale, FRAMES * delta, 0));
        byte[] hdlr = IsoBoxes.box("hdlr", ints(0, 0), handler.getBytes(), new byte[13]);
        byte[] mp4a = IsoBoxes.box("mp4a", new byte[8], new byte[8],
                ints(0x00010010, 0, 48_000 << 16));
        byte[] stsd = IsoBoxes.box("stsd", ints(0, 1), mp4a);
        byte[] stts = IsoBoxes.box("stts", ints(0, 1, FRAMES, delta));
        byte[] stbl = IsoBoxes.box("stbl", stsd, stts);
        byte[] mdia = IsoBoxes.box("mdia", mdhd, hdlr, IsoBoxes.box("minf", stbl));
        byte[] trak = elst == null
                ? IsoBoxes.box("trak", mdia)
                : IsoBoxes.box("trak", IsoBoxes.box("edts", elst), mdia);
        byte[] ftyp = IsoBoxes.box("ftyp", "isom".getBytes(), new byte[4], "isom".getBytes());
        return concat(ftyp, IsoBoxes.box("moov", mvhd, trak));
    }

    private static byte[] ints(int... values) {
        ByteBuffer buffer = ByteBuffer.allocate(values.length * 4);
        for (int value : values) {
            buffer.putInt(value);
        }
        return buffer.array();
    }

    private static byte[] concat(byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) {
            length += part.length;
        }
        ByteBuffer all = ByteBuffer.allocate(length);
        for (byte[] part : parts) {
            all.put(part);
        }
        return all.array();
    }
}
