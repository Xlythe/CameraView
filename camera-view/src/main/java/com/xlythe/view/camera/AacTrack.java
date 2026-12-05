package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * An AAC sound track for a movie, as MediaRecorder writes one: an "mp4a" sample entry with its
 * decoder configuration, a frame of 1024 samples per sample, every frame in one chunk, lined up
 * with the movie's first frame.
 *
 * <p>The sound is lined up by leaving out the frames before the first frame, to the nearest
 * frame, rather than by an edit that skips into the sound: Android 9's extractor reads such an
 * edit's media time in the movie's timescale rather than the track's, and so skips seconds of
 * it. Where the sound starts after the first frame, an empty edit holds it back. It ends with
 * the movie in the same way: the frames past its end are left out, since that extractor also
 * takes the track's length from its frames rather than its edit.</p>
 *
 * <p>Built for a recording whose sound was recorded apart from its picture and is added once
 * the movie is finished; see {@link Mp4Container#addAudio}.</p>
 */
final class AacTrack {
    /** The samples each AAC frame holds, per channel. */
    static final int SAMPLES_PER_FRAME = 1024;

    /** The handler type of a sound track. */
    static final String HANDLER = "soun";

    /** What the handler box names the track's handler, as MediaRecorder names it. */
    private static final String HANDLER_NAME = "SoundHandle";

    /** The MPEG-4 audio object type indication in a decoder configuration. */
    private static final int OBJECT_TYPE_AAC = 0x40;

    /** An audio stream, in a decoder configuration: type 5, shifted, with the reserved bit set. */
    private static final int STREAM_TYPE_AUDIO = 0x15;

    private AacTrack() {}

    /** How the sound was encoded. */
    static final class Format {
        /** Samples a second, per channel. */
        final int sampleRate;

        /** 1 or 2. */
        final int channelCount;

        /** The encoder's average bit rate, in bits a second. */
        final int bitRate;

        /** The AudioSpecificConfig the decoder needs, as the encoder gave it. */
        @NonNull
        final byte[] decoderConfig;

        Format(int sampleRate, int channelCount, int bitRate, @NonNull byte[] decoderConfig) {
            this.sampleRate = sampleRate;
            this.channelCount = channelCount;
            this.bitRate = bitRate;
            this.decoderConfig = decoderConfig;
        }
    }

    /**
     * Where the movie's start falls in the sound, worked out from when each began.
     *
     * @param soundStartUs when the sound's first sample was captured, in microseconds from the
     *     moment the movie's start shows
     * @param primingSamples how many samples the encoder put ahead of the sound, which decode to
     *     nothing
     * @return {the frames left out before the movie's start, the microseconds of silence the
     *     movie shows before the sound starts}; one of them is 0
     */
    @NonNull
    static long[] alignment(long soundStartUs, int primingSamples, int sampleRate) {
        long skip = primingSamples - Math.round(soundStartUs * (double) sampleRate / 1_000_000);
        if (skip >= 0) {
            return new long[] {Math.round(skip / (double) SAMPLES_PER_FRAME), 0};
        }
        return new long[] {0, Math.round(-skip * 1_000_000d / sampleRate)};
    }

    /**
     * How many frames play for a time, the last of them started within it: at least one, so a
     * track always has a frame.
     *
     * @param durationUs how long the frames play, in microseconds
     */
    static int framesFor(long durationUs, int sampleRate) {
        long samples = durationUs * sampleRate;
        long perFrame = SAMPLES_PER_FRAME * 1_000_000L;
        return (int) Math.max(1, (samples + perFrame - 1) / perFrame);
    }

    /**
     * The track, for frames already written one after another at a place in the file.
     *
     * @param sizes each frame's size, in order
     * @param offset where the first frame is in the file
     * @param silenceUs how long the movie runs before the sound starts
     * @param movieDurationUs how long the movie runs, which the sound is cut to
     */
    @NonNull
    static byte[] trak(@NonNull Format format, @NonNull int[] sizes, long offset, long trackId,
            long movieTimescale, long silenceUs, long movieDurationUs) {
        int count = sizes.length;
        long mediaDuration = (long) count * SAMPLES_PER_FRAME;
        long playedUs = Math.max(0, Math.min(mediaDuration * 1_000_000 / format.sampleRate,
                movieDurationUs - silenceUs));
        long movieSilence = silenceUs * movieTimescale / 1_000_000;
        long moviePlayed = playedUs * movieTimescale / 1_000_000;

        ByteArrayOutputStream tkhd = new ByteArrayOutputStream();
        // Enabled, in the movie and in its preview, as a recorder's sound track is.
        write(tkhd, fullBoxHeader(0, 7));
        write(tkhd, u32(0));
        write(tkhd, u32(0));
        write(tkhd, u32(trackId));
        write(tkhd, u32(0));
        write(tkhd, u32(movieSilence + moviePlayed));
        write(tkhd, new byte[8]);
        // Layer 0, alternate group 1 as MediaRecorder's sound track has, full volume.
        write(tkhd, new byte[] {0, 0, 0, 1, 1, 0, 0, 0});
        write(tkhd, identityMatrix());
        write(tkhd, new byte[8]);

        List<byte[]> edits = new ArrayList<>();
        if (movieSilence > 0) {
            edits.add(Bytes.concat(u32(movieSilence), u32(0xFFFFFFFFL), u32(0x00010000)));
        }
        edits.add(Bytes.concat(u32(moviePlayed), u32(0), u32(0x00010000)));
        byte[] elst = IsoBoxes.box("elst", fullBoxHeader(0, 0), u32(edits.size()),
                Bytes.concat(edits.toArray(new byte[0][])));

        byte[] mdhd = IsoBoxes.box("mdhd", fullBoxHeader(0, 0), u32(0), u32(0),
                u32(format.sampleRate), u32(mediaDuration), new byte[] {0x55, (byte) 0xC4},
                new byte[2]);
        byte[] hdlr = IsoBoxes.box("hdlr", fullBoxHeader(0, 0), u32(0), Bytes.fourCc(HANDLER),
                new byte[12], (HANDLER_NAME + "\0").getBytes(Bytes.LATIN_1));
        byte[] dinf = IsoBoxes.box("dinf", IsoBoxes.box("dref", fullBoxHeader(0, 0), u32(1),
                IsoBoxes.box("url ", fullBoxHeader(0, 1))));
        byte[] stsd = IsoBoxes.box("stsd", fullBoxHeader(0, 0), u32(1), sampleEntry(format,
                largest(sizes)));
        byte[] stts = IsoBoxes.box("stts", fullBoxHeader(0, 0), u32(count == 0 ? 0 : 1),
                count == 0 ? new byte[0] : Bytes.concat(u32(count), u32(SAMPLES_PER_FRAME)));
        byte[] stsc = count == 0 ? IsoBoxes.box("stsc", fullBoxHeader(0, 0), u32(0))
                : IsoBoxes.box("stsc", fullBoxHeader(0, 0), u32(1), u32(1), u32(count), u32(1));
        byte[] stbl = IsoBoxes.box("stbl", stsd, stts, stsc, stsz(sizes), chunkOffset(offset));
        byte[] smhd = IsoBoxes.box("smhd", fullBoxHeader(0, 0), new byte[4]);
        byte[] minf = IsoBoxes.box("minf", smhd, dinf, stbl);
        return IsoBoxes.box("trak", IsoBoxes.box("tkhd", tkhd.toByteArray()),
                IsoBoxes.box("edts", elst), IsoBoxes.box("mdia", mdhd, hdlr, minf));
    }

    /** The "mp4a" sample entry, with its "esds" decoder configuration. */
    @VisibleForTesting
    @NonNull
    static byte[] sampleEntry(@NonNull Format format, int largestFrame) {
        byte[] specific = descriptor(0x05, format.decoderConfig);
        byte[] bufferSize = new byte[3];
        bufferSize[0] = (byte) (largestFrame >> 16);
        bufferSize[1] = (byte) (largestFrame >> 8);
        bufferSize[2] = (byte) largestFrame;
        byte[] decoder = descriptor(0x04, Bytes.concat(
                new byte[] {(byte) OBJECT_TYPE_AAC, (byte) STREAM_TYPE_AUDIO}, bufferSize,
                u32(format.bitRate), u32(format.bitRate), specific));
        byte[] layer = descriptor(0x06, new byte[] {2});
        byte[] es = descriptor(0x03, Bytes.concat(new byte[] {0, 0, 0}, decoder, layer));
        byte[] esds = IsoBoxes.box("esds", fullBoxHeader(0, 0), es);
        return IsoBoxes.box("mp4a", new byte[6], new byte[] {0, 1}, new byte[8],
                new byte[] {0, (byte) format.channelCount, 0, 16}, new byte[4],
                u32((long) format.sampleRate << 16), esds);
    }

    /** An MPEG-4 descriptor: its tag, its length in as few 7-bit bytes as it takes, its body. */
    @NonNull
    private static byte[] descriptor(int tag, @NonNull byte[] body) {
        int length = body.length;
        int lengthBytes = 1;
        while (length >= 1 << (7 * lengthBytes)) {
            lengthBytes++;
        }
        byte[] header = new byte[1 + lengthBytes];
        header[0] = (byte) tag;
        for (int i = 0; i < lengthBytes; i++) {
            int shift = 7 * (lengthBytes - 1 - i);
            header[1 + i] = (byte) (((length >> shift) & 0x7F)
                    | (i < lengthBytes - 1 ? 0x80 : 0));
        }
        return Bytes.concat(header, body);
    }

    private static int largest(@NonNull int[] sizes) {
        int largest = 0;
        for (int size : sizes) {
            largest = Math.max(largest, size);
        }
        return largest;
    }

    @NonNull
    private static byte[] stsz(@NonNull int[] sizes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        write(out, fullBoxHeader(0, 0));
        write(out, u32(0));
        write(out, u32(sizes.length));
        for (int size : sizes) {
            write(out, u32(size));
        }
        return IsoBoxes.box("stsz", out.toByteArray());
    }

    /** Where the one chunk is: in 32 bits where that reaches, and otherwise 64. */
    @NonNull
    private static byte[] chunkOffset(long offset) {
        return offset <= 0xFFFFFFFFL
                ? IsoBoxes.box("stco", fullBoxHeader(0, 0), u32(1), u32(offset))
                : IsoBoxes.box("co64", fullBoxHeader(0, 0), u32(1), u64(offset));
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

    private static void write(@NonNull ByteArrayOutputStream out, @NonNull byte[] bytes) {
        out.write(bytes, 0, bytes.length);
    }
}
