package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;
import androidx.annotation.WorkerThread;

import java.io.File;
import java.io.IOException;
import java.util.List;

/**
 * Reads the priming an MP4's AAC sound starts with where only its edit list says so, as an
 * encoder that knows its own priming writes it: one edit that starts within the sound's first few
 * frames and ends within its last few.
 *
 * <p>media3 reads such an edit as gapless playback's encoder delay and padding, not as a shift of
 * the sound, and drops them only when it plays the sound from its start. A clip that starts later
 * keeps the priming's worth of earlier sound, and plays that late.</p>
 *
 * <p>It also reads how long the movie lasts by its header, which leaves out the priming and the
 * encoder's padding where the platform's reader counts them.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class SoundPriming {
    /**
     * How many samples (AAC frames) into the sound, and back from its end, media3 looks for an
     * edit to read as gapless playback's.
     */
    private static final int GAPLESS_SAMPLES = 4;

    /** The largest moov box read, past which the movie is taken to have no priming or length. */
    private static final long MAX_MOOV_BYTES = 64L * 1024 * 1024;

    private SoundPriming() {}

    /**
     * How long the priming that the first sound track's edit skips lasts, in microseconds, where
     * media3 reads the edit as gapless playback's; 0 where it doesn't, the movie has no sound, or
     * it can't be read.
     */
    @WorkerThread
    public static long durationUsOf(@NonNull File movie) {
        try (ByteSource source = ByteSource.of(movie)) {
            return durationUsOf(source);
        } catch (IOException | RuntimeException e) {
            return 0;
        }
    }

    /** {@link #durationUsOf(File)}, from the movie's bytes. */
    @WorkerThread
    static long durationUsOf(@NonNull ByteSource source) throws IOException {
        byte[] moov = moovOf(source);
        if (moov == null) {
            return 0;
        }
        List<IsoBoxes.Box> children = childrenOf(moov);
        IsoBoxes.Box mvhd = IsoBoxes.find(children, "mvhd");
        if (mvhd == null) {
            return 0;
        }
        long movieTimescale = timescale(moov, mvhd);
        for (IsoBoxes.Box trak : children) {
            if (!"trak".equals(trak.type)) {
                continue;
            }
            IsoBoxes.Box hdlr = IsoBoxes.path(moov, trak, "mdia", "hdlr");
            if (hdlr != null && hdlr.dataSize() >= 12
                    && "soun".equals(Bytes.fourCc(moov, (int) hdlr.data() + 8))) {
                return durationUsOf(moov, trak, movieTimescale);
            }
        }
        return 0;
    }

    /**
     * How long the movie lasts by its movie header, in microseconds; 0 where it doesn't say or
     * can't be read. The header counts the tracks' edits, so it leaves out the priming and the
     * padding a sound's edit skips, which the length of the sound's samples counts.
     */
    @WorkerThread
    public static long movieDurationUsOf(@NonNull File movie) {
        try (ByteSource source = ByteSource.of(movie)) {
            return movieDurationUsOf(source);
        } catch (IOException | RuntimeException e) {
            return 0;
        }
    }

    /** {@link #movieDurationUsOf(File)}, from the movie's bytes. */
    @WorkerThread
    static long movieDurationUsOf(@NonNull ByteSource source) throws IOException {
        byte[] moov = moovOf(source);
        if (moov == null) {
            return 0;
        }
        IsoBoxes.Box mvhd = IsoBoxes.find(childrenOf(moov), "mvhd");
        if (mvhd == null) {
            return 0;
        }
        int at = (int) mvhd.data();
        boolean wide = (moov[at] & 0xFF) == 1;
        if (at + (wide ? 32 : 20) > mvhd.end()) {
            return 0;
        }
        long timescale = timescale(moov, mvhd);
        long duration = wide ? Bytes.u64(moov, at + 24) : Bytes.u32(moov, at + 16);
        // All ones says the length isn't known.
        if (timescale <= 0 || duration <= 0 || (!wide && duration == 0xFFFFFFFFL)) {
            return 0;
        }
        return duration * 1_000_000 / timescale;
    }

    /** The movie's moov box, or null where it has none or it's too large to read. */
    private static byte[] moovOf(@NonNull ByteSource source) throws IOException {
        List<IsoBoxes.Box> topLevel = IsoBoxes.children(source, 0, source.length());
        IsoBoxes.Box moovBox = IsoBoxes.find(topLevel, "moov");
        if (moovBox == null || moovBox.size > MAX_MOOV_BYTES) {
            return null;
        }
        return source.bytes(moovBox.offset, moovBox.size);
    }

    /** The boxes in a moov box read by {@link #moovOf}. */
    private static List<IsoBoxes.Box> childrenOf(@NonNull byte[] moov) {
        // A size field of 1 says a 64-bit size follows it.
        int header = Bytes.u32(moov, 0) == 1 ? 16 : 8;
        IsoBoxes.Box root = new IsoBoxes.Box("moov", 0, header, moov.length, false);
        return IsoBoxes.children(moov, root, 0);
    }

    /** {@link #durationUsOf(File)} for one sound track. */
    private static long durationUsOf(@NonNull byte[] moov, @NonNull IsoBoxes.Box trak,
            long movieTimescale) {
        IsoBoxes.Box elst = IsoBoxes.path(moov, trak, "edts", "elst");
        IsoBoxes.Box mdhd = IsoBoxes.path(moov, trak, "mdia", "mdhd");
        IsoBoxes.Box stsd = IsoBoxes.path(moov, trak, "mdia", "minf", "stbl", "stsd");
        IsoBoxes.Box stts = IsoBoxes.path(moov, trak, "mdia", "minf", "stbl", "stts");
        if (elst == null || mdhd == null || stsd == null || stts == null || movieTimescale <= 0) {
            return 0;
        }
        int at = (int) elst.data();
        int version = moov[at] & 0xFF;
        if (Bytes.u32(moov, at + 4) != 1) {
            // Only a single edit is read as gapless playback's; more are shifts and gaps.
            return 0;
        }
        long segmentDuration = version == 1 ? Bytes.u64(moov, at + 8) : Bytes.u32(moov, at + 8);
        long editStart = version == 1 ? Bytes.u64(moov, at + 16) : (int) Bytes.u32(moov, at + 12);
        long timescale = timescale(moov, mdhd);
        int sampleRate = sampleRate(moov, stsd);
        if (editStart <= 0 || segmentDuration <= 0 || timescale <= 0 || sampleRate <= 0) {
            return 0;
        }
        long[] times = sampleTimes(moov, stts);
        if (times == null) {
            return 0;
        }
        int count = times.length - 1;
        long duration = times[count];
        long latestDelay = times[Math.min(GAPLESS_SAMPLES, count - 1)];
        long earliestPadding = times[Math.max(0, count - GAPLESS_SAMPLES)];
        long editEnd = editStart + segmentDuration * timescale / movieTimescale;
        if (editStart >= latestDelay || editEnd <= earliestPadding || editEnd > duration) {
            return 0;
        }
        // media3 counts the priming in whole frames at the sound's own rate.
        long frames = (editStart - times[0]) * sampleRate / timescale;
        return frames * 1_000_000L / sampleRate;
    }

    /**
     * Each sample's time in the track's timescale, then the time the last one ends; null where
     * there are fewer than two samples.
     */
    private static long[] sampleTimes(@NonNull byte[] moov, @NonNull IsoBoxes.Box stts) {
        int at = (int) stts.data();
        long entries = Bytes.u32(moov, at + 4);
        if (entries <= 0 || 8 + entries * 8 > stts.dataSize()) {
            return null;
        }
        long samples = 0;
        for (int entry = 0; entry < entries; entry++) {
            samples += Bytes.u32(moov, at + 8 + entry * 8);
        }
        if (samples < 2 || samples > Integer.MAX_VALUE - 1) {
            return null;
        }
        long[] times = new long[(int) samples + 1];
        int sample = 0;
        long time = 0;
        for (int entry = 0; entry < entries; entry++) {
            long count = Bytes.u32(moov, at + 8 + entry * 8);
            long delta = Bytes.u32(moov, at + 12 + entry * 8);
            for (long i = 0; i < count; i++) {
                times[sample++] = time;
                time += delta;
            }
        }
        times[sample] = time;
        return times;
    }

    /** A movie or media header's timescale. */
    private static long timescale(@NonNull byte[] moov, @NonNull IsoBoxes.Box header) {
        int at = (int) header.data();
        return (moov[at] & 0xFF) == 1 ? Bytes.u32(moov, at + 20) : Bytes.u32(moov, at + 12);
    }

    /** The sample rate the first sample entry gives, or 0. */
    private static int sampleRate(@NonNull byte[] moov, @NonNull IsoBoxes.Box stsd) {
        // A full box header and an entry count, then the entry's own header, its six reserved
        // bytes and data reference index, eight reserved, the channel count, the sample size and
        // four more, and then the rate as 16.16 fixed point.
        int rate = (int) stsd.data() + 8 + 8 + 8 + 8 + 8;
        return rate + 4 <= stsd.end() ? (int) (Bytes.u32(moov, rate) >>> 16) : 0;
    }
}
