package com.xlythe.view.camera;

import androidx.annotation.NonNull;

import java.util.Locale;

/**
 * A QuickTime timecode track, as cameras write it and editors read it: one sample, the count of
 * frames since midnight at the movie's first frame, which a reader counts on from at the frame
 * rate the track names. Editors show it as the clip's start, hours:minutes:seconds:frames, and
 * line clips up by it.
 *
 * <p>Laid out as ffmpeg writes one into an MP4: the handler and sample entry are "tmcd", the
 * media header is the null one, and the video track names this one in a "tmcd" reference. The
 * count is non-drop-frame, at a whole frame rate.</p>
 */
final class TimecodeTrack {
    /** The sample entry type of a timecode track, and its handler type. */
    static final String SAMPLE_ENTRY = "tmcd";

    /** What the handler box names the track's handler. */
    private static final String HANDLER_NAME = "TimeCodeHandler";

    /** How many of the track's time units a frame lasts. */
    private static final int FRAME_DURATION = 1000;

    /** The milliseconds in a day, after which a timecode starts again. */
    private static final long DAY_MILLIS = 24L * 60 * 60 * 1000;

    private TimecodeTrack() {}

    /**
     * How many frames have passed since midnight at a time of day, at a whole frame rate,
     * counting each second as that many frames.
     *
     * @param millisOfDay the time of day, in milliseconds since midnight
     */
    static long framesSinceMidnight(long millisOfDay, int framesPerSecond) {
        long millis = ((millisOfDay % DAY_MILLIS) + DAY_MILLIS) % DAY_MILLIS;
        return millis * framesPerSecond / 1000;
    }

    /** The timecode a count of frames stands for, as an editor shows it: HH:MM:SS:FF. */
    @NonNull
    static String format(long frames, int framesPerSecond) {
        long seconds = frames / framesPerSecond;
        return String.format(Locale.US, "%02d:%02d:%02d:%02d", seconds / 3600 % 24,
                seconds / 60 % 60, seconds % 60, frames % framesPerSecond);
    }

    /** The track's one sample: the count of frames, in 32 bits, big-endian. */
    @NonNull
    static byte[] sample(long frames) {
        return u32(frames);
    }

    /**
     * The track for its one sample, already written at a place in the file, lasting as long as
     * the movie.
     *
     * @param framesPerSecond the whole frame rate the count runs at
     * @param durationUs how long the movie lasts
     * @param offset where the sample is in the file
     * @param trackId the track's number, which no other track has
     * @param movieTimescale the movie header's timescale, which the track header counts in
     */
    @NonNull
    static byte[] trak(int framesPerSecond, long durationUs, long offset, long trackId,
            long movieTimescale) {
        long timescale = (long) framesPerSecond * FRAME_DURATION;
        long mediaDuration = Math.max(1, durationUs * timescale / 1_000_000);
        long movieDuration = durationUs * movieTimescale / 1_000_000;

        byte[] tkhd = IsoBoxes.box("tkhd", fullBoxHeader(1, 3), u64(0), u64(0), u32(trackId),
                u32(0), u64(movieDuration), new byte[8],
                // Layer, alternate group, volume, reserved.
                new byte[8], identityMatrix(),
                // No width or height: it is not a picture.
                new byte[8]);
        byte[] elst = IsoBoxes.box("elst", fullBoxHeader(0, 0), u32(1), u32(movieDuration),
                u32(0), u32(0x00010000));
        byte[] mdhd = IsoBoxes.box("mdhd", fullBoxHeader(1, 0), u64(0), u64(0), u32(timescale),
                u64(mediaDuration), new byte[] {0x55, (byte) 0xC4}, new byte[2]);
        byte[] hdlr = IsoBoxes.box("hdlr", fullBoxHeader(0, 0), u32(0),
                Bytes.fourCc(SAMPLE_ENTRY), new byte[12],
                (HANDLER_NAME + "\0").getBytes(Bytes.LATIN_1));
        byte[] dinf = IsoBoxes.box("dinf", IsoBoxes.box("dref", fullBoxHeader(0, 0), u32(1),
                IsoBoxes.box("url ", fullBoxHeader(0, 1))));
        byte[] stsd = IsoBoxes.box("stsd", fullBoxHeader(0, 0), u32(1),
                sampleEntry(framesPerSecond));
        // The one sample lasts the whole movie.
        byte[] stts = IsoBoxes.box("stts", fullBoxHeader(0, 0), u32(1), u32(1),
                u32(mediaDuration));
        byte[] stsc = IsoBoxes.box("stsc", fullBoxHeader(0, 0), u32(1), u32(1), u32(1),
                u32(1));
        byte[] stsz = IsoBoxes.box("stsz", fullBoxHeader(0, 0), u32(4), u32(1));
        byte[] chunks = offset > 0xFFFFFFFFL
                ? IsoBoxes.box("co64", fullBoxHeader(0, 0), u32(1), u64(offset))
                : IsoBoxes.box("stco", fullBoxHeader(0, 0), u32(1), u32(offset));
        byte[] stbl = IsoBoxes.box("stbl", stsd, stts, stsc, stsz, chunks);
        byte[] minf = IsoBoxes.box("minf", IsoBoxes.box("nmhd", fullBoxHeader(0, 0)), dinf,
                stbl);
        return IsoBoxes.box("trak", tkhd, IsoBoxes.box("edts", elst),
                IsoBoxes.box("mdia", mdhd, hdlr, minf));
    }

    /**
     * The sample entry: six reserved bytes and the data reference, then a reserved word, the
     * flags (none: not drop-frame), the time scale, a frame's duration in it, and the frames in
     * a second.
     */
    @NonNull
    static byte[] sampleEntry(int framesPerSecond) {
        return IsoBoxes.box(SAMPLE_ENTRY, new byte[6], new byte[] {0, 1}, u32(0), u32(0),
                u32((long) framesPerSecond * FRAME_DURATION), u32(FRAME_DURATION),
                new byte[] {(byte) framesPerSecond, 0});
    }

    /** The video track's reference to the timecode track, which editors follow. */
    @NonNull
    static byte[] reference(long trackId) {
        return IsoBoxes.box("tref", IsoBoxes.box(SAMPLE_ENTRY, u32(trackId)));
    }

    @NonNull
    private static byte[] fullBoxHeader(int version, int flags) {
        return new byte[] {(byte) version, (byte) (flags >> 16), (byte) (flags >> 8),
                (byte) flags};
    }

    @NonNull
    private static byte[] u32(long value) {
        byte[] out = new byte[4];
        Bytes.put32(out, 0, value);
        return out;
    }

    @NonNull
    private static byte[] u64(long value) {
        byte[] out = new byte[8];
        Bytes.put64(out, 0, value);
        return out;
    }

    /** The identity matrix, as a track header writes it. */
    @NonNull
    private static byte[] identityMatrix() {
        byte[] matrix = new byte[36];
        Bytes.put32(matrix, 0, 0x00010000);
        Bytes.put32(matrix, 16, 0x00010000);
        Bytes.put32(matrix, 32, 0x40000000);
        return matrix;
    }
}
