package com.xlythe.view.camera.viewer;

import androidx.annotation.NonNull;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Adds colour boxes to a HEIF that MediaMuxer wrote, which tags its pictures with no colour of
 * their own: a {@code colr} box of type {@code nclx}, and one of type {@code prof} holding an ICC
 * v4.4 profile with a {@code cicp} tag, both naming BT.2020 and HLG or PQ.
 *
 * <p>Android reads a HEIF's colour from the ICC profile alone; its extractor skips {@code nclx}.
 * A 10-bit picture with neither decodes as sRGB. The {@code nclx} box is for every other reader.
 * The ICC profile's own curves are a plain gamma, for a reader that does not know {@code cicp}.</p>
 *
 * <p>Both boxes go at the end of {@code ipco} and are associated with every item in {@code ipma}.
 * The bytes come out of the {@code free} box MediaMuxer leaves after {@code meta} where it is big
 * enough; otherwise every file offset in {@code iloc} past them is moved along.</p>
 */
final class HeifColour {
    /** The CICP and nclx code for BT.2020 primaries. */
    private static final int PRIMARIES_BT2020 = 9;
    /** The code for the PQ transfer. */
    static final int TRANSFER_PQ = 16;
    /** The code for the HLG transfer. */
    static final int TRANSFER_HLG = 18;
    /** The nclx code for BT.2020's non-constant luminance matrix, which the coded frames use. */
    private static final int MATRIX_BT2020_NCL = 9;

    /** Which boxes to add. */
    enum Boxes {
        /** Neither. */
        NONE,
        /** The nclx box alone. */
        NCLX,
        /** The ICC profile alone. */
        ICC,
        /** Both. */
        BOTH
    }

    private HeifColour() {}

    /** Adds the boxes to a HEIF in place. */
    static void tag(@NonNull File file, int transfer, @NonNull Boxes boxes) throws IOException {
        if (boxes == Boxes.NONE) {
            return;
        }
        byte[] bytes = new byte[(int) file.length()];
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            in.readFully(bytes);
        }
        List<byte[]> properties = new ArrayList<>();
        if (boxes == Boxes.NCLX || boxes == Boxes.BOTH) {
            properties.add(nclx(transfer));
        }
        if (boxes == Boxes.ICC || boxes == Boxes.BOTH) {
            properties.add(box("colr", concat("prof".getBytes(StandardCharsets.US_ASCII),
                    icc(transfer))));
        }
        byte[] tagged = insert(bytes, properties);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(tagged);
        }
    }

    /** An nclx colour box: BT.2020, the transfer, BT.2020's matrix, limited range. */
    @NonNull
    static byte[] nclx(int transfer) {
        ByteBuffer body = ByteBuffer.allocate(11);
        body.put("nclx".getBytes(StandardCharsets.US_ASCII));
        body.putShort((short) PRIMARIES_BT2020);
        body.putShort((short) transfer);
        body.putShort((short) MATRIX_BT2020_NCL);
        body.put((byte) 0);
        return box("colr", body.array());
    }

    /**
     * An ICC v4.4 display profile for BT.2020 R'G'B' in a transfer: D50-adapted BT.2020
     * primaries, gamma 2.4 curves, and a cicp tag naming BT.2020, the transfer, RGB and full
     * range, which is what the decoded pixels are.
     */
    @NonNull
    static byte[] icc(int transfer) {
        List<String> signatures = new ArrayList<>();
        List<byte[]> data = new ArrayList<>();
        signatures.add("desc");
        data.add(mluc(transfer == TRANSFER_PQ ? "BT.2020 PQ" : "BT.2020 HLG"));
        signatures.add("cprt");
        data.add(mluc("No copyright, use freely"));
        signatures.add("wtpt");
        data.add(xyz(0.9642, 1.0, 0.8249));
        // BT.2020's primaries, adapted to D50 with Bradford, as the PCS wants them.
        signatures.add("rXYZ");
        data.add(xyz(0.673459, 0.279033, -0.00193139));
        signatures.add("gXYZ");
        data.add(xyz(0.165661, 0.675338, 0.0299794));
        signatures.add("bXYZ");
        data.add(xyz(0.125100, 0.0456288, 0.797162));
        byte[] curve = para(2.4);
        signatures.add("rTRC");
        data.add(curve);
        signatures.add("gTRC");
        data.add(curve);
        signatures.add("bTRC");
        data.add(curve);
        signatures.add("cicp");
        data.add(new byte[] {'c', 'i', 'c', 'p', 0, 0, 0, 0,
                (byte) PRIMARIES_BT2020, (byte) transfer, 0, 1});

        int count = signatures.size();
        int offset = 128 + 4 + 12 * count;
        ByteArrayOutputStream table = new ByteArrayOutputStream();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        ByteBuffer entry = ByteBuffer.allocate(12);
        writeInt(table, count);
        for (int i = 0; i < count; i++) {
            byte[] tag = data.get(i);
            entry.clear();
            entry.put(signatures.get(i).getBytes(StandardCharsets.US_ASCII));
            entry.putInt(offset + body.size());
            entry.putInt(tag.length);
            table.write(entry.array(), 0, 12);
            body.write(tag, 0, tag.length);
            while (body.size() % 4 != 0) {
                body.write(0);
            }
        }
        int size = offset + body.size();
        ByteBuffer header = ByteBuffer.allocate(128);
        header.putInt(size);
        header.putInt(0);
        header.putInt(0x04400000);
        header.put("mntrRGB XYZ ".getBytes(StandardCharsets.US_ASCII));
        header.position(36);
        header.put("acsp".getBytes(StandardCharsets.US_ASCII));
        header.position(64);
        header.putInt(0);
        header.putInt(fixed(0.9642));
        header.putInt(fixed(1.0));
        header.putInt(fixed(0.8249));
        return concat(header.array(), table.toByteArray(), body.toByteArray());
    }

    /** Puts property boxes at the end of ipco and associates them with every item. */
    @NonNull
    static byte[] insert(@NonNull byte[] file, @NonNull List<byte[]> properties)
            throws IOException {
        Box meta = find(file, 0, file.length, "meta", 0);
        Box iprp = find(file, meta.body + 4, meta.end, "iprp", meta.offset);
        Box ipco = find(file, iprp.body, iprp.end, "ipco", iprp.offset);
        Box ipma = find(file, iprp.body, iprp.end, "ipma", iprp.offset);
        Box iloc = find(file, meta.body + 4, meta.end, "iloc", meta.offset);
        if (ipma.offset < ipco.end) {
            throw new IOException("ipma before ipco");
        }

        int existing = 0;
        for (int at = ipco.body; at < ipco.end; at += readInt(file, at)) {
            existing++;
        }
        byte[] added = concat(properties.toArray(new byte[0][]));
        byte[] newIpma = associate(file, ipma, existing + 1, properties.size());
        int ipcoGrowth = added.length;
        int ipmaGrowth = newIpma.length - (ipma.end - ipma.offset);
        int growth = ipcoGrowth + ipmaGrowth;

        // Where the rest of the file goes: into the free box after meta if there is room.
        Box free = meta.end + 8 <= file.length && "free".equals(type(file, meta.end))
                ? box(file, meta.end) : null;
        boolean absorbed = free != null && free.end - free.offset >= growth + 8;

        ByteArrayOutputStream out = new ByteArrayOutputStream(file.length + growth);
        out.write(file, 0, ipco.end);
        out.write(added, 0, added.length);
        out.write(file, ipco.end, ipma.offset - ipco.end);
        out.write(newIpma, 0, newIpma.length);
        out.write(file, ipma.end, meta.end - ipma.end);
        int rest = meta.end;
        if (absorbed) {
            byte[] smaller = new byte[free.end - free.offset - growth];
            ByteBuffer.wrap(smaller).putInt(smaller.length).put(
                    "free".getBytes(StandardCharsets.US_ASCII));
            out.write(smaller, 0, smaller.length);
            rest = free.end;
        }
        out.write(file, rest, file.length - rest);
        byte[] result = out.toByteArray();

        // The sizes of the boxes that hold what was added.
        addToSize(result, meta.offset, growth);
        addToSize(result, iprp.offset, growth);
        addToSize(result, ipco.offset, ipcoGrowth);
        if (!absorbed) {
            // iloc sits before iprp in MediaMuxer's files, so it has not moved itself.
            if (iloc.offset > ipco.end) {
                throw new IOException("iloc after ipco");
            }
            moveOffsets(result, iloc, meta.end, growth);
        }
        return result;
    }

    /** ipma again, with every item also associated with properties [first, first + count). */
    @NonNull
    private static byte[] associate(@NonNull byte[] file, @NonNull Box ipma, int first, int count)
            throws IOException {
        int version = file[ipma.body] & 0xff;
        int flags = readInt(file, ipma.body) & 0xffffff;
        boolean wide = (flags & 1) != 0;
        if (!wide && first + count - 1 > 0x7f) {
            throw new IOException("Too many properties for ipma's narrow indices");
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(file, ipma.body, 4);
        int at = ipma.body + 4;
        int entries = readInt(file, at);
        body.write(file, at, 4);
        at += 4;
        for (int i = 0; i < entries; i++) {
            int idSize = version < 1 ? 2 : 4;
            body.write(file, at, idSize);
            at += idSize;
            int associations = file[at] & 0xff;
            at++;
            int size = wide ? 2 : 1;
            body.write(associations + count);
            body.write(file, at, associations * size);
            at += associations * size;
            for (int p = first; p < first + count; p++) {
                if (wide) {
                    body.write(p >> 8 & 0x7f);
                    body.write(p & 0xff);
                } else {
                    body.write(p & 0x7f);
                }
            }
        }
        return box("ipma", body.toByteArray());
    }

    /**
     * Moves every iloc extent that is a file offset at or past a point along. Items in idat are
     * offsets into it, and stay.
     */
    private static void moveOffsets(@NonNull byte[] file, @NonNull Box iloc, int from, int by)
            throws IOException {
        int version = file[iloc.body] & 0xff;
        int at = iloc.body + 4;
        int sizes = ((file[at] & 0xff) << 8) | (file[at + 1] & 0xff);
        at += 2;
        int offsetSize = sizes >> 12 & 0xf;
        int lengthSize = sizes >> 8 & 0xf;
        int baseSize = sizes >> 4 & 0xf;
        int indexSize = version == 1 || version == 2 ? sizes & 0xf : 0;
        int items;
        if (version < 2) {
            items = ((file[at] & 0xff) << 8) | (file[at + 1] & 0xff);
            at += 2;
        } else {
            items = readInt(file, at);
            at += 4;
        }
        for (int i = 0; i < items; i++) {
            at += version < 2 ? 2 : 4;
            int construction = 0;
            if (version == 1 || version == 2) {
                construction = file[at + 1] & 0xf;
                at += 2;
            }
            at += 2;
            long base = read(file, at, baseSize);
            int baseAt = at;
            at += baseSize;
            int extents = ((file[at] & 0xff) << 8) | (file[at + 1] & 0xff);
            at += 2;
            boolean moveBase = construction == 0 && baseSize > 0 && base >= from;
            if (moveBase) {
                write(file, baseAt, baseSize, base + by);
            }
            for (int e = 0; e < extents; e++) {
                at += indexSize;
                long offset = read(file, at, offsetSize);
                if (construction == 0 && !moveBase && offsetSize > 0 && base + offset >= from) {
                    write(file, at, offsetSize, offset + by);
                }
                at += offsetSize + lengthSize;
            }
        }
    }

    /** A box in a file: where it starts, where its body starts, where it ends. */
    private static final class Box {
        final int offset;
        final int body;
        final int end;

        Box(int offset, int body, int end) {
            this.offset = offset;
            this.body = body;
            this.end = end;
        }
    }

    @NonNull
    private static Box box(@NonNull byte[] file, int at) throws IOException {
        long size = readInt(file, at) & 0xffffffffL;
        int body = at + 8;
        if (size == 1) {
            size = read(file, at + 8, 8);
            body = at + 16;
        } else if (size == 0) {
            size = file.length - at;
        }
        if (size < 8 || at + size > file.length) {
            throw new IOException("A box overruns the file at " + at);
        }
        return new Box(at, body, (int) (at + size));
    }

    /** The first box of a type between two offsets. */
    @NonNull
    private static Box find(@NonNull byte[] file, int from, int to, @NonNull String type,
            int parent) throws IOException {
        for (int at = from; at + 8 <= to; ) {
            Box box = box(file, at);
            if (type.equals(type(file, at))) {
                return box;
            }
            at = box.end;
        }
        throw new IOException("No " + type + " in the box at " + parent);
    }

    @NonNull
    private static String type(@NonNull byte[] file, int at) {
        return new String(file, at + 4, 4, StandardCharsets.US_ASCII);
    }

    private static void addToSize(@NonNull byte[] file, int at, int by) {
        ByteBuffer.wrap(file).putInt(at, readInt(file, at) + by);
    }

    @NonNull
    private static byte[] box(@NonNull String type, @NonNull byte[] body) {
        ByteBuffer box = ByteBuffer.allocate(8 + body.length);
        box.putInt(8 + body.length);
        box.put(type.getBytes(StandardCharsets.US_ASCII));
        box.put(body);
        return box.array();
    }

    /** An ICC multiLocalizedUnicodeType holding one English string. */
    @NonNull
    private static byte[] mluc(@NonNull String text) {
        byte[] utf16 = text.getBytes(StandardCharsets.UTF_16BE);
        ByteBuffer tag = ByteBuffer.allocate(28 + utf16.length);
        tag.put("mluc".getBytes(StandardCharsets.US_ASCII));
        tag.putInt(0);
        tag.putInt(1);
        tag.putInt(12);
        tag.put("enUS".getBytes(StandardCharsets.US_ASCII));
        tag.putInt(utf16.length);
        tag.putInt(28);
        tag.put(utf16);
        return tag.array();
    }

    /** An ICC XYZType. */
    @NonNull
    private static byte[] xyz(double x, double y, double z) {
        ByteBuffer tag = ByteBuffer.allocate(20);
        tag.put("XYZ ".getBytes(StandardCharsets.US_ASCII));
        tag.putInt(0);
        tag.putInt(fixed(x));
        tag.putInt(fixed(y));
        tag.putInt(fixed(z));
        return tag.array();
    }

    /** An ICC parametricCurveType of a plain gamma. */
    @NonNull
    private static byte[] para(double gamma) {
        ByteBuffer tag = ByteBuffer.allocate(16);
        tag.put("para".getBytes(StandardCharsets.US_ASCII));
        tag.putInt(0);
        tag.putShort((short) 0);
        tag.putShort((short) 0);
        tag.putInt(fixed(gamma));
        return tag.array();
    }

    /** An s15Fixed16Number. */
    private static int fixed(double value) {
        return (int) Math.round(value * 65536);
    }

    private static int readInt(@NonNull byte[] file, int at) {
        return ByteBuffer.wrap(file).getInt(at);
    }

    private static long read(@NonNull byte[] file, int at, int size) {
        long value = 0;
        for (int i = 0; i < size; i++) {
            value = (value << 8) | (file[at + i] & 0xff);
        }
        return value;
    }

    private static void write(@NonNull byte[] file, int at, int size, long value) {
        for (int i = size - 1; i >= 0; i--) {
            file[at + i] = (byte) value;
            value >>= 8;
        }
    }

    private static void writeInt(@NonNull ByteArrayOutputStream out, int value) {
        out.write(value >> 24);
        out.write(value >> 16);
        out.write(value >> 8);
        out.write(value);
    }

    @NonNull
    private static byte[] concat(@NonNull byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.write(part, 0, part.length);
        }
        return out.toByteArray();
    }
}
