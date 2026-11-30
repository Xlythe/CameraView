package com.xlythe.view.camera.viewer;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Makes an MP4 a 360° video, as a 360° camera writes one: Spherical Video V2 metadata, an st3d
 * box (mono) and an sv3d box (equirectangular, the whole sphere, no turn), added to the first
 * video track's sample entry.
 *
 * <p>Every box around the sample entry grows by what is added, and if the movie box comes before
 * the media data, the chunk offsets that point past it are moved on too.</p>
 */
final class SphericalMp4Writer {
    private SphericalMp4Writer() {}

    /** Returns the MP4 with the metadata added. */
    @NonNull
    static byte[] addEquirectangular(@NonNull byte[] mp4) throws IOException {
        byte[] added = sphericalBoxes();
        ByteBuffer file = ByteBuffer.wrap(mp4);
        int moov = find(file, 0, mp4.length, "moov");
        int mdat = find(file, 0, mp4.length, "mdat");
        if (moov < 0) {
            throw new IOException("No movie box");
        }
        int moovEnd = moov + file.getInt(moov);
        int trak = videoTrack(file, moov + 8, moovEnd);
        if (trak < 0) {
            throw new IOException("No video track");
        }
        int mdia = find(file, trak + 8, end(file, trak), "mdia");
        int minf = find(file, mdia + 8, end(file, mdia), "minf");
        int stbl = find(file, minf + 8, end(file, minf), "stbl");
        int stsd = find(file, stbl + 8, end(file, stbl), "stsd");
        // A full box, then the entry count, then the first entry.
        int entry = stsd + 16;
        int insertAt = end(file, entry);

        byte[] out = new byte[mp4.length + added.length];
        System.arraycopy(mp4, 0, out, 0, insertAt);
        System.arraycopy(added, 0, out, insertAt, added.length);
        System.arraycopy(mp4, insertAt, out, insertAt + added.length, mp4.length - insertAt);
        ByteBuffer result = ByteBuffer.wrap(out);
        for (int box : new int[] {moov, trak, mdia, minf, stbl, stsd, entry}) {
            result.putInt(box, result.getInt(box) + added.length);
        }
        if (mdat >= 0 && moov < mdat) {
            shiftChunkOffsets(result, moov, moov + result.getInt(moov), added.length);
        }
        return out;
    }

    /** The st3d and sv3d boxes. */
    @NonNull
    private static byte[] sphericalBoxes() throws IOException {
        ByteArrayOutputStream st3d = new ByteArrayOutputStream();
        DataOutputStream data = new DataOutputStream(st3d);
        data.writeInt(0);
        // Mono.
        data.writeByte(0);

        ByteArrayOutputStream svhd = new ByteArrayOutputStream();
        data = new DataOutputStream(svhd);
        data.writeInt(0);
        data.write("CameraView test\0".getBytes(StandardCharsets.UTF_8));

        ByteArrayOutputStream prhd = new ByteArrayOutputStream();
        data = new DataOutputStream(prhd);
        data.writeInt(0);
        // Yaw, pitch and roll, as 16.16 degrees.
        data.writeInt(0);
        data.writeInt(0);
        data.writeInt(0);

        ByteArrayOutputStream equi = new ByteArrayOutputStream();
        data = new DataOutputStream(equi);
        data.writeInt(0);
        // Bounds top, bottom, left and right, as 0.32 fractions cropped away: none.
        data.writeInt(0);
        data.writeInt(0);
        data.writeInt(0);
        data.writeInt(0);

        byte[] proj = concat(box("prhd", prhd.toByteArray()), box("equi", equi.toByteArray()));
        byte[] sv3d = concat(box("svhd", svhd.toByteArray()), box("proj", proj));
        return concat(box("st3d", st3d.toByteArray()), box("sv3d", sv3d));
    }

    /** Moves every stco and co64 offset in a movie on by an amount. */
    private static void shiftChunkOffsets(@NonNull ByteBuffer file, int start, int end,
            int amount) {
        int at = start + 8;
        while (at + 8 <= end) {
            int size = file.getInt(at);
            String type = type(file, at);
            if (size < 8) {
                return;
            }
            if (type.equals("trak") || type.equals("mdia") || type.equals("minf")
                    || type.equals("stbl")) {
                shiftChunkOffsets(file, at, at + size, amount);
            } else if (type.equals("stco")) {
                int count = file.getInt(at + 12);
                for (int i = 0; i < count; i++) {
                    int offset = at + 16 + 4 * i;
                    file.putInt(offset, file.getInt(offset) + amount);
                }
            } else if (type.equals("co64")) {
                int count = file.getInt(at + 12);
                for (int i = 0; i < count; i++) {
                    int offset = at + 16 + 8 * i;
                    file.putLong(offset, file.getLong(offset) + amount);
                }
            }
            at += size;
        }
    }

    /** The first track whose handler is video. */
    private static int videoTrack(@NonNull ByteBuffer file, int start, int end) {
        int at = start;
        while (at + 8 <= end) {
            int size = file.getInt(at);
            if (size < 8) {
                return -1;
            }
            if (type(file, at).equals("trak")) {
                int mdia = find(file, at + 8, at + size, "mdia");
                int hdlr = mdia < 0 ? -1 : find(file, mdia + 8, end(file, mdia), "hdlr");
                // A full box, then pre_defined, then the handler type.
                if (hdlr >= 0 && type(file, hdlr + 12).equals("vide")) {
                    return at;
                }
            }
            at += size;
        }
        return -1;
    }

    /** The offset of the first box of a type between two offsets, or -1. */
    private static int find(@NonNull ByteBuffer file, int start, int end, @NonNull String type) {
        int at = start;
        while (at + 8 <= end) {
            int size = file.getInt(at);
            if (size < 8) {
                return -1;
            }
            if (type(file, at).equals(type)) {
                return at;
            }
            at += size;
        }
        return -1;
    }

    private static int end(@NonNull ByteBuffer file, int box) {
        return box + file.getInt(box);
    }

    /** The four characters after an offset's size field. */
    @NonNull
    private static String type(@NonNull ByteBuffer file, int box) {
        byte[] type = new byte[4];
        for (int i = 0; i < 4; i++) {
            type[i] = file.get(box + 4 + i);
        }
        return new String(type, StandardCharsets.US_ASCII);
    }

    @NonNull
    private static byte[] box(@NonNull String type, @Nullable byte[] payload) throws IOException {
        ByteArrayOutputStream box = new ByteArrayOutputStream();
        DataOutputStream data = new DataOutputStream(box);
        int length = payload == null ? 0 : payload.length;
        data.writeInt(8 + length);
        data.write(type.getBytes(StandardCharsets.US_ASCII));
        if (payload != null) {
            data.write(payload);
        }
        return box.toByteArray();
    }

    @NonNull
    private static byte[] concat(@NonNull byte[] a, @NonNull byte[] b) {
        byte[] both = new byte[a.length + b.length];
        System.arraycopy(a, 0, both, 0, a.length);
        System.arraycopy(b, 0, both, a.length, b.length);
        return both;
    }
}
