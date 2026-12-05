package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Google's Camera Motion Metadata (CAMM): an MP4 track of the camera's motion, as Street View
 * and other readers take it, each sample one reading with a two-byte type ahead of it.
 *
 * <p>The track's handler is "meta", its sample entry "camm", and its media header the null one,
 * as ffmpeg writes it. Every sample is little-endian: a reserved 16 bits, the type, then the
 * reading. Its time is on the movie's own clock, counted from its first frame.</p>
 */
final class CameraMotionTrack {
    /** The sample entry type of a CAMM track. */
    static final String SAMPLE_ENTRY = "camm";

    /** How a sample's time is counted: in microseconds, which keeps a gyroscope's rate. */
    static final int TIMESCALE = 1_000_000;

    /** What the handler box names the track's handler. */
    static final String HANDLER_NAME = "CameraMetadataMotionHandler";

    /** The values each type holds, in order, by the type's number. */
    private static final int[] VALUE_COUNTS = {3, 2, 3, 3, 3, 3, 11, 3};

    /** The bytes each type's sample takes, header included, by the type's number. */
    private static final int[] SAMPLE_SIZES = {16, 12, 16, 16, 16, 28, 60, 16};

    private CameraMotionTrack() {}

    // ---------- Samples ----------

    /** How many values a type holds, or -1 for a type the spec does not define. */
    static int valueCount(int type) {
        return type >= 0 && type < VALUE_COUNTS.length ? VALUE_COUNTS[type] : -1;
    }

    /**
     * A sample's bytes: the header, then the reading as its type lays it out.
     *
     * @throws IllegalArgumentException for a type the spec does not define, or the wrong
     *     number of values
     */
    @NonNull
    static byte[] encode(@MediaTags.MotionSample.Type int type, @NonNull double[] values) {
        if (valueCount(type) != values.length) {
            throw new IllegalArgumentException("Type " + type + " holds " + valueCount(type)
                    + " values, not " + values.length);
        }
        ByteBuffer out = ByteBuffer.allocate(SAMPLE_SIZES[type]).order(ByteOrder.LITTLE_ENDIAN);
        out.putShort((short) 0);
        out.putShort((short) type);
        switch (type) {
            case MediaTags.MotionSample.TYPE_EXPOSURE:
                out.putInt((int) values[0]);
                out.putInt((int) values[1]);
                break;
            case MediaTags.MotionSample.TYPE_GPS_MINIMAL:
                out.putDouble(values[0]);
                out.putDouble(values[1]);
                out.putDouble(values[2]);
                break;
            case MediaTags.MotionSample.TYPE_GPS:
                out.putDouble(values[0]);
                out.putInt((int) values[1]);
                out.putDouble(values[2]);
                out.putDouble(values[3]);
                for (int i = 4; i < 11; i++) {
                    out.putFloat((float) values[i]);
                }
                break;
            default:
                // An angle and axis, a gyroscope, an accelerometer, a position, a magnetometer.
                for (double value : values) {
                    out.putFloat((float) value);
                }
        }
        return out.array();
    }

    /**
     * Reads a sample at a time, or returns null for one too short for its type or of a type the
     * spec does not define.
     */
    @Nullable
    static MediaTags.MotionSample decode(@NonNull byte[] sample, long timeUs) {
        if (sample.length < 4) {
            return null;
        }
        ByteBuffer in = ByteBuffer.wrap(sample).order(ByteOrder.LITTLE_ENDIAN);
        in.getShort();
        int raw = in.getShort() & 0xFFFF;
        if (valueCount(raw) < 0 || sample.length < SAMPLE_SIZES[raw]) {
            return null;
        }
        int type = typeOf(raw);
        double[] values = new double[VALUE_COUNTS[type]];
        switch (type) {
            case MediaTags.MotionSample.TYPE_EXPOSURE:
                values[0] = in.getInt();
                values[1] = in.getInt();
                break;
            case MediaTags.MotionSample.TYPE_GPS_MINIMAL:
                for (int i = 0; i < 3; i++) {
                    values[i] = in.getDouble();
                }
                break;
            case MediaTags.MotionSample.TYPE_GPS:
                values[0] = in.getDouble();
                values[1] = in.getInt();
                values[2] = in.getDouble();
                values[3] = in.getDouble();
                for (int i = 4; i < 11; i++) {
                    values[i] = in.getFloat();
                }
                break;
            default:
                for (int i = 0; i < 3; i++) {
                    values[i] = in.getFloat();
                }
        }
        return new MediaTags.MotionSample(type, timeUs, values);
    }

    /** A type the spec defines, from its number, which is one of them. */
    @MediaTags.MotionSample.Type
    private static int typeOf(int number) {
        switch (number) {
            case 0:
                return MediaTags.MotionSample.TYPE_ANGLE_AXIS;
            case 1:
                return MediaTags.MotionSample.TYPE_EXPOSURE;
            case 2:
                return MediaTags.MotionSample.TYPE_GYROSCOPE;
            case 3:
                return MediaTags.MotionSample.TYPE_ACCELEROMETER;
            case 4:
                return MediaTags.MotionSample.TYPE_POSITION;
            case 5:
                return MediaTags.MotionSample.TYPE_GPS_MINIMAL;
            case 6:
                return MediaTags.MotionSample.TYPE_GPS;
            default:
                return MediaTags.MotionSample.TYPE_MAGNETIC_FIELD;
        }
    }

    // ---------- Writing ----------

    /**
     * The track for samples already written, one after another, at a place in the file.
     *
     * @param timesUs each sample's time on the movie's clock, rising, the first at or after 0
     * @param sizes each sample's size
     * @param offset where the first sample is in the file
     * @param trackId the track's number, which no other track has
     * @param movieTimescale the movie header's timescale, which the track header counts in
     */
    @NonNull
    static byte[] trak(@NonNull long[] timesUs, @NonNull int[] sizes, long offset, long trackId,
            long movieTimescale) {
        return trak(SAMPLE_ENTRY, HANDLER_NAME, timesUs, sizes, offset, trackId, movieTimescale);
    }

    /**
     * A timed metadata track laid out as a CAMM track is, with a sample entry and handler name
     * of its own, for samples already written one after another at a place in the file.
     *
     * @param sampleEntry the four characters of the track's sample entry
     * @param handlerName what the handler box names the track's handler
     * @param timesUs each sample's time on the movie's clock, rising, the first at or after 0
     * @param sizes each sample's size
     * @param offset where the first sample is in the file
     * @param trackId the track's number, which no other track has
     * @param movieTimescale the movie header's timescale, which the track header counts in
     */
    @NonNull
    static byte[] trak(@NonNull String sampleEntry, @NonNull String handlerName,
            @NonNull long[] timesUs, @NonNull int[] sizes, long offset, long trackId,
            long movieTimescale) {
        int count = timesUs.length;
        long last = count < 2 ? 1 : Math.max(1, timesUs[count - 1] - timesUs[count - 2]);
        long start = count == 0 ? 0 : timesUs[0];
        long duration = count == 0 ? 0 : timesUs[count - 1] - start + last;
        long movieStart = start * movieTimescale / TIMESCALE;
        long movieDuration = duration * movieTimescale / TIMESCALE;

        ByteArrayOutputStream tkhd = new ByteArrayOutputStream();
        // Enabled, so a reader that lists tracks finds it; no player draws a "meta" track.
        write(tkhd, fullBoxHeader(1, 1));
        write(tkhd, u64(0));
        write(tkhd, u64(0));
        write(tkhd, u32(trackId));
        write(tkhd, u32(0));
        write(tkhd, u64(movieStart + movieDuration));
        write(tkhd, new byte[8]);
        // Layer, alternate group, volume, reserved.
        write(tkhd, new byte[8]);
        write(tkhd, identityMatrix());
        // No width or height: it is not a picture.
        write(tkhd, new byte[8]);

        List<byte[]> edits = new ArrayList<>();
        if (movieStart > 0) {
            // An empty edit, so the first reading is shown at its own time, not the movie's
            // start.
            edits.add(Bytes.concat(u32(movieStart), u32(0xFFFFFFFFL), u32(0x00010000)));
        }
        edits.add(Bytes.concat(u32(movieDuration), u32(0), u32(0x00010000)));
        byte[] elst = IsoBoxes.box("elst", fullBoxHeader(0, 0), u32(edits.size()),
                Bytes.concat(edits.toArray(new byte[0][])));

        byte[] mdhd = IsoBoxes.box("mdhd", fullBoxHeader(1, 0), u64(0), u64(0), u32(TIMESCALE),
                u64(duration), new byte[] {0x55, (byte) 0xC4}, new byte[2]);
        byte[] hdlr = IsoBoxes.box("hdlr", fullBoxHeader(0, 0), u32(0), Bytes.fourCc("meta"),
                new byte[12], (handlerName + "\0").getBytes(Bytes.LATIN_1));
        byte[] dinf = IsoBoxes.box("dinf", IsoBoxes.box("dref", fullBoxHeader(0, 0), u32(1),
                IsoBoxes.box("url ", fullBoxHeader(0, 1))));
        // A sample entry with nothing but its own six reserved bytes and data reference index.
        byte[] entry = IsoBoxes.box(sampleEntry, new byte[6], new byte[] {0, 1});
        byte[] stsd = IsoBoxes.box("stsd", fullBoxHeader(0, 0), u32(1), entry);
        byte[] stbl = IsoBoxes.box("stbl", stsd, stts(timesUs, last), stsc(count),
                stsz(sizes), chunkOffset(offset));
        byte[] minf = IsoBoxes.box("minf", IsoBoxes.box("nmhd", fullBoxHeader(0, 0)), dinf,
                stbl);
        return IsoBoxes.box("trak", IsoBoxes.box("tkhd", tkhd.toByteArray()),
                IsoBoxes.box("edts", elst), IsoBoxes.box("mdia", mdhd, hdlr, minf));
    }

    /** Each sample's duration, run together where they repeat; the last lasts as one before. */
    @NonNull
    private static byte[] stts(@NonNull long[] timesUs, long last) {
        List<long[]> runs = new ArrayList<>();
        for (int i = 0; i < timesUs.length; i++) {
            long delta = i + 1 < timesUs.length ? timesUs[i + 1] - timesUs[i] : last;
            if (!runs.isEmpty() && runs.get(runs.size() - 1)[1] == delta) {
                runs.get(runs.size() - 1)[0]++;
            } else {
                runs.add(new long[] {1, delta});
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        write(out, fullBoxHeader(0, 0));
        write(out, u32(runs.size()));
        for (long[] run : runs) {
            write(out, u32(run[0]));
            write(out, u32(run[1]));
        }
        return IsoBoxes.box("stts", out.toByteArray());
    }

    /** Every sample in one chunk. */
    @NonNull
    private static byte[] stsc(int count) {
        return count == 0 ? IsoBoxes.box("stsc", fullBoxHeader(0, 0), u32(0))
                : IsoBoxes.box("stsc", fullBoxHeader(0, 0), u32(1), u32(1), u32(count), u32(1));
    }

    /** The samples' sizes: one for all when they are all the same, as a gyroscope's are. */
    @NonNull
    private static byte[] stsz(@NonNull int[] sizes) {
        boolean same = sizes.length > 0;
        for (int size : sizes) {
            same &= size == sizes[0];
        }
        if (same) {
            return IsoBoxes.box("stsz", fullBoxHeader(0, 0), u32(sizes[0]), u32(sizes.length));
        }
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

    // ---------- Reading ----------

    /** Where each sample of a track is, how long it is, and when on the movie's clock. */
    static final class Table {
        /** Each sample's place in the file. */
        @NonNull
        final long[] offsets;

        /** Each sample's size. */
        @NonNull
        final int[] sizes;

        /** Each sample's time, in microseconds from the movie's start. */
        @NonNull
        final long[] timesUs;

        Table(@NonNull long[] offsets, @NonNull int[] sizes, @NonNull long[] timesUs) {
            this.offsets = offsets;
            this.sizes = sizes;
            this.timesUs = timesUs;
        }
    }

    /** Whether a track's first sample entry is a CAMM one. */
    static boolean isCameraMotion(@NonNull byte[] moov, @NonNull IsoBoxes.Box trak) {
        return hasSampleEntry(moov, trak, SAMPLE_ENTRY);
    }

    /** Whether a track's first sample entry is of the given type. */
    static boolean hasSampleEntry(@NonNull byte[] moov, @NonNull IsoBoxes.Box trak,
            @NonNull String sampleEntry) {
        IsoBoxes.Box stsd = IsoBoxes.path(moov, trak, "mdia", "minf", "stbl", "stsd");
        if (stsd == null || stsd.dataSize() < 8) {
            return false;
        }
        List<IsoBoxes.Box> entries = IsoBoxes.children(moov, stsd, 8);
        return !entries.isEmpty() && sampleEntry.equals(entries.get(0).type);
    }

    /**
     * A CAMM track's sample table, or that of a timed metadata track laid out as one, or null if
     * any of its tables cannot be read.
     *
     * @param movieTimescale the movie header's timescale, which edit lists count in
     */
    @Nullable
    static Table table(@NonNull byte[] moov, @NonNull IsoBoxes.Box trak, long movieTimescale) {
        IsoBoxes.Box mdhd = IsoBoxes.path(moov, trak, "mdia", "mdhd");
        IsoBoxes.Box stbl = IsoBoxes.path(moov, trak, "mdia", "minf", "stbl");
        if (mdhd == null || stbl == null || mdhd.dataSize() < 24) {
            return null;
        }
        int at = (int) mdhd.data();
        long timescale = moov[at] == 1 ? Bytes.u32(moov, at + 20) : Bytes.u32(moov, at + 12);
        List<IsoBoxes.Box> tables = IsoBoxes.children(moov, stbl, 0);
        IsoBoxes.Box stts = IsoBoxes.find(tables, "stts");
        IsoBoxes.Box stsc = IsoBoxes.find(tables, "stsc");
        IsoBoxes.Box stsz = IsoBoxes.find(tables, "stsz");
        IsoBoxes.Box stco = IsoBoxes.find(tables, "stco");
        IsoBoxes.Box co64 = IsoBoxes.find(tables, "co64");
        if (timescale == 0 || stts == null || stsc == null || stsz == null
                || (stco == null && co64 == null) || stsz.dataSize() < 12) {
            return null;
        }
        int sizesAt = (int) stsz.data();
        long fixed = Bytes.u32(moov, sizesAt + 4);
        long count = Bytes.u32(moov, sizesAt + 8);
        if (count > (stsz.dataSize() - 12) / 4 && fixed == 0 || count > Integer.MAX_VALUE / 8) {
            return null;
        }
        int[] sizes = new int[(int) count];
        for (int i = 0; i < count; i++) {
            sizes[i] = (int) (fixed != 0 ? fixed : Bytes.u32(moov, sizesAt + 12 + i * 4));
        }
        long[] chunks = chunks(moov, stco != null ? stco : co64, co64 != null && stco == null);
        long[] offsets = offsets(moov, stsc, chunks, sizes);
        long[] times = times(moov, stts, (int) count);
        if (chunks == null || offsets == null || times == null) {
            return null;
        }
        long shift = emptyEditUs(moov, trak, movieTimescale);
        long[] timesUs = new long[(int) count];
        for (int i = 0; i < count; i++) {
            timesUs[i] = shift + times[i] * TIMESCALE / timescale;
        }
        return new Table(offsets, sizes, timesUs);
    }

    /**
     * How far apart a track shows its first and last samples, in microseconds, or -1 if its
     * tables cannot be read. A sample shows at its decoding time plus its composition offset,
     * which reorders frames that are decoded ahead of when they are shown.
     */
    static long presentationSpanUs(@NonNull byte[] moov, @NonNull IsoBoxes.Box trak) {
        long[] times = presentationTimesUs(moov, trak);
        return times == null ? -1 : times[times.length - 1] - times[0];
    }

    /**
     * When a track shows each of its samples, in microseconds on its own timeline, before any
     * edit, in rising order; or null if its tables cannot be read or it has no samples. A sample
     * shows at its decoding time plus its composition offset, which reorders frames that are
     * decoded ahead of when they are shown.
     */
    @Nullable
    static long[] presentationTimesUs(@NonNull byte[] moov, @NonNull IsoBoxes.Box trak) {
        IsoBoxes.Box mdhd = IsoBoxes.path(moov, trak, "mdia", "mdhd");
        IsoBoxes.Box stbl = IsoBoxes.path(moov, trak, "mdia", "minf", "stbl");
        if (mdhd == null || stbl == null || mdhd.dataSize() < 24) {
            return null;
        }
        int at = (int) mdhd.data();
        long timescale = moov[at] == 1 ? Bytes.u32(moov, at + 20) : Bytes.u32(moov, at + 12);
        List<IsoBoxes.Box> tables = IsoBoxes.children(moov, stbl, 0);
        IsoBoxes.Box stts = IsoBoxes.find(tables, "stts");
        IsoBoxes.Box stsz = IsoBoxes.find(tables, "stsz");
        if (timescale == 0 || stts == null || stsz == null || stsz.dataSize() < 12) {
            return null;
        }
        long count = Bytes.u32(moov, (int) stsz.data() + 8);
        if (count == 0 || count > Integer.MAX_VALUE / 8) {
            return null;
        }
        long[] times = times(moov, stts, (int) count);
        long[] offsets = compositionOffsets(moov, IsoBoxes.find(tables, "ctts"), (int) count);
        if (times == null || offsets == null) {
            return null;
        }
        long[] shown = new long[(int) count];
        for (int i = 0; i < count; i++) {
            shown[i] = times[i] + offsets[i];
        }
        Arrays.sort(shown);
        long first = shown[0];
        for (int i = 0; i < count; i++) {
            // From the first, so the span is exact however large the times.
            shown[i] = (shown[i] - first) * TIMESCALE / timescale;
        }
        return shown;
    }

    /**
     * Each sample's composition offset, in the track's timescale, from a ctts: all 0 without
     * one, or null if it cannot be read. Version 1 offsets are signed.
     */
    @Nullable
    private static long[] compositionOffsets(@NonNull byte[] moov, @Nullable IsoBoxes.Box ctts,
            int count) {
        long[] offsets = new long[count];
        if (ctts == null) {
            return offsets;
        }
        if (ctts.dataSize() < 8) {
            return null;
        }
        int at = (int) ctts.data();
        boolean signed = moov[at] == 1;
        long runs = Bytes.u32(moov, at + 4);
        if (runs > (ctts.dataSize() - 8) / 8) {
            return null;
        }
        int sample = 0;
        for (int run = 0; run < runs && sample < count; run++) {
            long samples = Bytes.u32(moov, at + 8 + run * 8);
            long offset = Bytes.u32(moov, at + 12 + run * 8);
            if (signed) {
                offset = (int) offset;
            }
            for (long i = 0; i < samples && sample < count; i++) {
                offsets[sample++] = offset;
            }
        }
        return offsets;
    }

    /** Each chunk's place, from an stco or co64. */
    @Nullable
    private static long[] chunks(@NonNull byte[] moov, @NonNull IsoBoxes.Box box, boolean wide) {
        if (box.dataSize() < 8) {
            return null;
        }
        int at = (int) box.data();
        long count = Bytes.u32(moov, at + 4);
        int size = wide ? 8 : 4;
        if (count > (box.dataSize() - 8) / size) {
            return null;
        }
        long[] chunks = new long[(int) count];
        for (int i = 0; i < count; i++) {
            chunks[i] = wide ? Bytes.u64(moov, at + 8 + i * 8) : Bytes.u32(moov, at + 8 + i * 4);
        }
        return chunks;
    }

    /** Each sample's place, from how many samples each run of chunks holds. */
    @Nullable
    private static long[] offsets(@NonNull byte[] moov, @NonNull IsoBoxes.Box stsc,
            @Nullable long[] chunks, @NonNull int[] sizes) {
        if (chunks == null || stsc.dataSize() < 8) {
            return null;
        }
        int at = (int) stsc.data();
        long runs = Bytes.u32(moov, at + 4);
        if (runs > (stsc.dataSize() - 8) / 12) {
            return null;
        }
        long[] offsets = new long[sizes.length];
        int sample = 0;
        for (int run = 0; run < runs && sample < sizes.length; run++) {
            int entry = at + 8 + run * 12;
            long first = Bytes.u32(moov, entry) - 1;
            long perChunk = Bytes.u32(moov, entry + 4);
            long end = run + 1 < runs ? Bytes.u32(moov, entry + 12) - 1 : chunks.length;
            for (long chunk = first; chunk < end && chunk < chunks.length; chunk++) {
                long offset = chunks[(int) chunk];
                for (long i = 0; i < perChunk && sample < sizes.length; i++) {
                    offsets[sample] = offset;
                    offset += sizes[sample];
                    sample++;
                }
            }
        }
        return sample == sizes.length ? offsets : null;
    }

    /** Each sample's decoding time, in the track's timescale, from its run-length durations. */
    @Nullable
    private static long[] times(@NonNull byte[] moov, @NonNull IsoBoxes.Box stts, int count) {
        if (stts.dataSize() < 8) {
            return null;
        }
        int at = (int) stts.data();
        long runs = Bytes.u32(moov, at + 4);
        if (runs > (stts.dataSize() - 8) / 8) {
            return null;
        }
        long[] times = new long[count];
        long time = 0;
        int sample = 0;
        for (int run = 0; run < runs && sample < count; run++) {
            long samples = Bytes.u32(moov, at + 8 + run * 8);
            long delta = Bytes.u32(moov, at + 12 + run * 8);
            for (long i = 0; i < samples && sample < count; i++) {
                times[sample++] = time;
                time += delta;
            }
        }
        return sample == count ? times : null;
    }

    /**
     * How long an empty edit at the start of a track's edit list holds it back, in
     * microseconds, or 0.
     *
     * @param movieTimescale the movie header's timescale, which edit lists count in
     */
    static long emptyEditUs(@NonNull byte[] moov, @NonNull IsoBoxes.Box trak,
            long movieTimescale) {
        return emptyEdit(moov, trak) * TIMESCALE / Math.max(1, movieTimescale);
    }

    /** How long an empty edit at the start of a track's edit list holds it back, or 0. */
    private static long emptyEdit(@NonNull byte[] moov, @NonNull IsoBoxes.Box trak) {
        IsoBoxes.Box elst = IsoBoxes.path(moov, trak, "edts", "elst");
        if (elst == null || elst.dataSize() < 8) {
            return 0;
        }
        int at = (int) elst.data();
        boolean wide = moov[at] == 1;
        if (Bytes.u32(moov, at + 4) == 0 || elst.dataSize() < (wide ? 28 : 20)) {
            return 0;
        }
        long duration = wide ? Bytes.u64(moov, at + 8) : Bytes.u32(moov, at + 8);
        long mediaTime = wide ? Bytes.u64(moov, at + 16) : Bytes.u32(moov, at + 12);
        boolean empty = wide ? mediaTime == -1L : mediaTime == 0xFFFFFFFFL;
        return empty ? duration : 0;
    }

    // ---------- Bytes ----------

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
