package com.xlythe.view.camera.viewer;

import static com.xlythe.view.camera.ICameraModule.TAG;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ColorSpace;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;

/**
 * Pictures whose pixels are HDR themselves, with no gain map: BT.2020 with an HLG or PQ transfer,
 * as a 10-bit HEIC or AVIF, or a PNG with a cICP chunk, can be.
 *
 * <p>Android names those colour spaces from Android 14, and a bitmap in one draws in HDR in a
 * window in HDR colour mode. The platform decodes a HEIC or AVIF into one itself. A PNG's cICP
 * chunk it reads for its primaries but not its transfer, so the decoded bitmap is given the
 * colour space the chunk names. Before Android 14 the decoder converts such a picture to SDR as
 * it decodes it.</p>
 */
final class HdrStills {
    /** The PNG signature, which a file must start with for its chunks to be read. */
    private static final long PNG_SIGNATURE = 0x89504E470D0A1A0AL;

    /** The chunk type cICP, which names a picture's colour primaries and transfer. */
    private static final int CICP = 0x63494350;

    /** The chunk type IDAT, after which no cICP chunk may come. */
    private static final int IDAT = 0x49444154;

    /** The most chunks read looking for cICP, so a damaged file cannot keep the reader going. */
    private static final int MAX_CHUNKS = 64;

    /** H.273's code for BT.2020 primaries. */
    private static final int PRIMARIES_BT2020 = 9;

    /** H.273's code for the PQ transfer, SMPTE ST 2084. */
    private static final int TRANSFER_PQ = 16;

    /** H.273's code for the HLG transfer, ARIB STD-B67. */
    private static final int TRANSFER_HLG = 18;

    /** The box type ftyp, which an ISO base media file (HEIF, AVIF) starts with. */
    private static final int FTYP = 0x66747970;

    /** The box type meta, which holds a HEIF's items and their properties. */
    private static final int META = 0x6D657461;

    /** The box type iprp, which holds the item properties. */
    private static final int IPRP = 0x69707270;

    /** The box type ipco, the item properties themselves. */
    private static final int IPCO = 0x6970636F;

    /** The box type pitm, which names the primary item: the picture itself. */
    private static final int PITM = 0x7069746D;

    /** The box type ipma, which says which properties belong to which item. */
    private static final int IPMA = 0x69706D61;

    /** The box type colr, a colour property. */
    private static final int COLR = 0x636F6C72;

    /** A colr box holding H.273 codes. */
    private static final int NCLX = 0x6E636C78;

    /** A colr box holding a restricted ICC profile. */
    private static final int RICC = 0x72494343;

    /** A colr box holding an ICC profile. */
    private static final int PROF = 0x70726F66;

    /** The most top-level boxes read looking for meta. */
    private static final int MAX_BOXES = 16;

    /** The largest meta box read, so a damaged file cannot make it allocate without end. */
    private static final int MAX_META_BYTES = 4 * 1024 * 1024;

    private HdrStills() {}

    /** Whether the platform decodes a picture, whose bounds these are, into an HDR colour space. */
    static boolean isHdr(@NonNull BitmapFactory.Options bounds) {
        return Build.VERSION.SDK_INT >= 34 && isHdr(bounds.outColorSpace);
    }

    @RequiresApi(34)
    static boolean isHdr(@Nullable ColorSpace colorSpace) {
        return colorSpace != null
                && (colorSpace.getId() == ColorSpace.get(ColorSpace.Named.BT2020_HLG).getId()
                || colorSpace.getId() == ColorSpace.get(ColorSpace.Named.BT2020_PQ).getId());
    }

    /**
     * The HDR colour space a picture's own header names where the platform's decoder does not
     * apply it, or null: a PNG whose cICP chunk names BT.2020 with PQ or HLG, or a HEIC or AVIF
     * whose nclx colour box does and that has no ICC profile. Android takes a HEIF's colour from
     * an ICC profile alone, and decodes one with only an nclx box as sRGB.
     *
     * @param input the picture from its first byte, read only as far as its pixels
     */
    @WorkerThread
    @Nullable
    static ColorSpace declaredHdrColorSpace(@NonNull InputStream input) {
        if (Build.VERSION.SDK_INT < 34) {
            return null;
        }
        try {
            PushbackInputStream start = new PushbackInputStream(input, 8);
            byte[] head = new byte[8];
            int read = 0;
            while (read < head.length) {
                int n = start.read(head, read, head.length - read);
                if (n < 0) {
                    return null;
                }
                read += n;
            }
            start.unread(head);
            int[] cicp = readU32(head, 4) == FTYP ? readHeifNclx(start) : readPngCicp(start);
            return cicp == null ? null : namedHdr(cicp[0], cicp[1]);
        } catch (IOException e) {
            Log.d(TAG, "Unable to read a picture's colour", e);
            return null;
        }
    }

    /** The named HDR colour space for H.273 codes, or null for any other pair. */
    @RequiresApi(34)
    @Nullable
    static ColorSpace namedHdr(int primaries, int transfer) {
        if (primaries != PRIMARIES_BT2020) {
            return null;
        }
        if (transfer == TRANSFER_PQ) {
            return ColorSpace.get(ColorSpace.Named.BT2020_PQ);
        }
        if (transfer == TRANSFER_HLG) {
            return ColorSpace.get(ColorSpace.Named.BT2020_HLG);
        }
        return null;
    }

    /**
     * A PNG's cICP chunk as its primaries and transfer codes, or null for a file that is not a
     * PNG or has none before its pixels.
     */
    @VisibleForTesting
    @WorkerThread
    @Nullable
    static int[] readPngCicp(@NonNull InputStream stream) throws IOException {
        DataInputStream input = new DataInputStream(stream);
        if (input.readLong() != PNG_SIGNATURE) {
            return null;
        }
        for (int i = 0; i < MAX_CHUNKS; i++) {
            long length = input.readInt() & 0xFFFFFFFFL;
            int type = input.readInt();
            if (type == IDAT) {
                return null;
            }
            if (type == CICP && length >= 2) {
                int primaries = input.readUnsignedByte();
                int transfer = input.readUnsignedByte();
                return new int[] {primaries, transfer};
            }
            // The chunk's data and its CRC.
            long remaining = length + 4;
            while (remaining > 0) {
                long skipped = input.skip(remaining);
                if (skipped <= 0) {
                    if (input.read() < 0) {
                        return null;
                    }
                    skipped = 1;
                }
                remaining -= skipped;
            }
        }
        return null;
    }

    /**
     * A HEIF's nclx colour box as its primaries and transfer codes, or null for a file with none,
     * or with an ICC profile, which the platform applies itself.
     */
    @VisibleForTesting
    @WorkerThread
    @Nullable
    static int[] readHeifNclx(@NonNull InputStream stream) throws IOException {
        DataInputStream input = new DataInputStream(stream);
        for (int i = 0; i < MAX_BOXES; i++) {
            long size;
            int type;
            try {
                size = input.readInt() & 0xFFFFFFFFL;
                type = input.readInt();
            } catch (EOFException end) {
                // The file ended between boxes, without meta.
                return null;
            }
            long header = 8;
            if (size == 1) {
                size = input.readLong();
                header = 16;
            }
            if (size != 0 && size < header) {
                return null;
            }
            if (type == META) {
                if (size == 0 || size - header > MAX_META_BYTES) {
                    return null;
                }
                byte[] meta = new byte[(int) (size - header)];
                input.readFully(meta);
                // A full box: its version and flags come before its children.
                return nclxIn(meta, 4, meta.length);
            }
            if (size == 0) {
                return null;
            }
            skipFully(input, size - header);
        }
        return null;
    }

    /**
     * Looks through meta's children for the colour boxes of the primary item: the picture, not
     * its gain map, alpha or thumbnail, each of which can have its own.
     */
    @Nullable
    private static int[] nclxIn(@NonNull byte[] meta, int from, int to) {
        int[] iprp = child(meta, from, to, IPRP);
        int[] ipco = iprp == null ? null : child(meta, iprp[0], iprp[1], IPCO);
        if (ipco == null) {
            return null;
        }
        // The properties, in order: an item names them by their place in ipco, counting from 1.
        int[] starts = new int[256];
        int count = 0;
        for (int at = ipco[0]; at + 8 <= ipco[1] && count < starts.length; ) {
            long size = readU32(meta, at);
            if (size < 8 || at + size > ipco[1]) {
                return null;
            }
            starts[count++] = at;
            at += (int) size;
        }
        int[] pitm = child(meta, from, to, PITM);
        int[] ipma = child(meta, iprp[0], iprp[1], IPMA);
        int[] mine = pitm == null || ipma == null ? null
                : propertiesOf(meta, ipma, primaryItem(meta, pitm));
        int[] nclx = null;
        for (int i = 0; i < count; i++) {
            if (mine != null && !contains(mine, i + 1)) {
                continue;
            }
            int at = starts[i];
            long size = readU32(meta, at);
            if (readU32(meta, at + 4) != COLR || size < 12) {
                continue;
            }
            long kind = readU32(meta, at + 8);
            if (kind == RICC || kind == PROF) {
                return null;
            }
            if (kind == NCLX && size >= 16 && nclx == null) {
                nclx = new int[] {readU16(meta, at + 12), readU16(meta, at + 14)};
            }
        }
        return nclx;
    }

    /** The primary item's id, from the body of pitm. */
    private static long primaryItem(@NonNull byte[] meta, @NonNull int[] pitm) {
        int version = meta[pitm[0]] & 0xFF;
        return version == 0 ? readU16(meta, pitm[0] + 4) : readU32(meta, pitm[0] + 4);
    }

    /** The 1-based indices of an item's properties, from the body of ipma, or null. */
    @Nullable
    private static int[] propertiesOf(@NonNull byte[] meta, @NonNull int[] ipma, long item) {
        int version = meta[ipma[0]] & 0xFF;
        boolean wide = (meta[ipma[0] + 3] & 1) != 0;
        int at = ipma[0] + 4;
        if (at + 4 > ipma[1]) {
            return null;
        }
        long entries = readU32(meta, at);
        at += 4;
        for (long e = 0; e < entries; e++) {
            int idSize = version < 1 ? 2 : 4;
            if (at + idSize + 1 > ipma[1]) {
                return null;
            }
            long id = idSize == 2 ? readU16(meta, at) : readU32(meta, at);
            at += idSize;
            int associations = meta[at] & 0xFF;
            at++;
            int size = wide ? 2 : 1;
            if (at + associations * size > ipma[1]) {
                return null;
            }
            if (id == item) {
                int[] indices = new int[associations];
                for (int a = 0; a < associations; a++) {
                    indices[a] = wide ? readU16(meta, at + 2 * a) & 0x7FFF : meta[at + a] & 0x7F;
                }
                return indices;
            }
            at += associations * size;
        }
        return null;
    }

    private static boolean contains(@NonNull int[] values, int value) {
        for (int v : values) {
            if (v == value) {
                return true;
            }
        }
        return false;
    }

    /** The body of the first child box of a type between two offsets, as {start, end}. */
    @Nullable
    private static int[] child(@NonNull byte[] data, int from, int to, int type) {
        for (int at = from; at + 8 <= to; ) {
            long size = readU32(data, at);
            if (size < 8 || at + size > to) {
                return null;
            }
            if (readU32(data, at + 4) == type) {
                return new int[] {at + 8, at + (int) size};
            }
            at += (int) size;
        }
        return null;
    }

    private static long readU32(@NonNull byte[] data, int at) {
        return ((data[at] & 0xFFL) << 24) | ((data[at + 1] & 0xFFL) << 16)
                | ((data[at + 2] & 0xFFL) << 8) | (data[at + 3] & 0xFFL);
    }

    private static int readU16(@NonNull byte[] data, int at) {
        return ((data[at] & 0xFF) << 8) | (data[at + 1] & 0xFF);
    }

    private static void skipFully(@NonNull InputStream input, long count) throws IOException {
        long remaining = count;
        while (remaining > 0) {
            long skipped = input.skip(remaining);
            if (skipped <= 0) {
                if (input.read() < 0) {
                    throw new IOException("The file ends inside a box");
                }
                skipped = 1;
            }
            remaining -= skipped;
        }
    }

    /**
     * The config to decode a picture into: 10 bits a channel for an HDR picture stored with 10,
     * which costs no more memory than 8, and otherwise 8. A picture in an HDR colour space keeps
     * it either way.
     */
    @NonNull
    static Bitmap.Config config(@NonNull BitmapFactory.Options bounds) {
        return config(bounds, null);
    }

    /**
     * As {@link #config(BitmapFactory.Options)}, for a picture that may name an HDR colour space
     * the decoder does not apply.
     *
     * @param declared the HDR colour space the picture names, or null
     */
    @NonNull
    static Bitmap.Config config(@NonNull BitmapFactory.Options bounds,
            @Nullable ColorSpace declared) {
        if (Build.VERSION.SDK_INT >= 34 && (declared != null || isHdr(bounds.outColorSpace))
                && bounds.outConfig == Bitmap.Config.RGBA_1010102) {
            return Bitmap.Config.RGBA_1010102;
        }
        return Bitmap.Config.ARGB_8888;
    }

    /**
     * Gives a decoded bitmap the HDR colour space its picture names, where the decoder did not.
     * The pixels are the picture's own coded values either way; this says how to read them.
     *
     * <p>A decoder that did apply the picture's transfer, as Android 17's does for a PNG's cICP
     * chunk, decodes into an extended range instead, and those values are left as they are.</p>
     */
    @RequiresApi(34)
    static void applyColorSpace(@NonNull Bitmap bitmap, @NonNull ColorSpace colorSpace) {
        ColorSpace decoded = bitmap.getColorSpace();
        if (decoded != null && decoded.getMaxValue(0) > 1f) {
            return;
        }
        try {
            bitmap.setColorSpace(colorSpace);
        } catch (IllegalArgumentException e) {
            Log.w(TAG, "Unable to give a picture the colour space " + colorSpace.getName(), e);
        }
    }
}
