package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.exifinterface.media.ExifInterface;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A JPEG XL picture, in either of its two forms.
 *
 * <p>A bare codestream starts FF 0A and has no place for metadata. The container starts with
 * the "JXL " signature box. It keeps Exif in an "Exif" box, as a four-byte offset to the TIFF
 * header followed by the TIFF block, and XMP in an "xml " box. Either can instead be stored
 * Brotli-compressed in a "brob" box, which is read where the JPEG XL add-on is, and replaced by
 * an ordinary box when it is written. Without the add-on a file with one keeps that kind of
 * metadata as it is, since a new box would mean dropping one whose contents are unknown, or
 * leaving two for readers to choose between.</p>
 *
 * <p>A box whose new contents fit where the old ones were is written over them, padded to the
 * same size, and the rest of the file stays as it was. Otherwise the file is written again, and
 * a bare codestream becomes a container, with its codestream in a "jxlc" box after the new
 * metadata.</p>
 *
 * <p>A JPEG reconstruction box ("jbrd") rebuilds the JPEG a file was made from. It takes that
 * JPEG's Exif and XMP from their boxes, at the sizes it recorded, so a rewrite that changes
 * either size drops it: the picture decodes as before, but the original JPEG cannot be
 * rebuilt.</p>
 *
 * <p>Which way up the picture goes is in the codestream's own header, which decoders follow
 * rather than the Exif. It is read from there, and written there when the header has a place
 * for it.</p>
 */
final class JxlContainer extends ExifImageContainer {
    /** The signature box that begins the container. */
    static final byte[] SIGNATURE = {0, 0, 0, 0x0C, 'J', 'X', 'L', ' ', 0x0D, 0x0A, (byte) 0x87,
            0x0A};

    /** The box types this reads and writes. */
    private static final String EXIF = "Exif";
    private static final String XML = "xml ";

    /** A Brotli-compressed box: the type of the box it stands for, then that box compressed. */
    private static final String BROTLI = "brob";

    /** The JPEG reconstruction box, which records the Exif and XMP sizes it rebuilds around. */
    private static final String JPEG_RECONSTRUCTION = "jbrd";

    /** The codestream whole, and the codestream in parts, each after a four-byte index. */
    private static final String CODESTREAM = "jxlc";
    private static final String PARTIAL_CODESTREAM = "jxlp";

    /** How many bytes come before the TIFF header's offset in an Exif box. */
    private static final int EXIF_OFFSET_BYTES = 4;

    /** How many bytes of the codestream hold its header as far as the orientation, at most. */
    private static final int HEADER_BYTES = 16;

    /** The most a metadata box may hold to be read: far more than any real Exif or XMP. */
    private static final long MAX_METADATA_BYTES = 16L * 1024 * 1024;

    /** How an XMP packet's closing wrapper begins: padding goes ahead of it. */
    private static final byte[] PACKET_END = {'<', '?', 'x', 'p', 'a', 'c', 'k', 'e', 't', ' ',
            'e', 'n', 'd'};

    /** The largest box an eight-byte header can describe. */
    private static final long MAX_SMALL_BOX = 0xFFFFFFFFL;

    /** The width of each aspect ratio a size header names, over its height; 0 says nothing. */
    private static final long[] RATIO_WIDTH = {0, 1, 12, 4, 3, 16, 5, 2};
    private static final long[] RATIO_HEIGHT = {1, 1, 10, 3, 2, 9, 4, 1};

    /** How many bits each of the four choices of a size in the header has. */
    private static final int[] SIZE_BITS = {9, 13, 18, 30};

    /** What the codestream's header says, as far as the orientation. */
    @VisibleForTesting
    static final class Header {
        /** The picture's width as stored, before it is turned. */
        final long width;

        /** Its height as stored. */
        final long height;

        /** Which way up it goes, as an Exif orientation: 1 when the header does not say. */
        final int orientation;

        /**
         * Where the orientation's three bits start, counted from the codestream's first bit, or
         * -1 when the header has no place for one.
         */
        final int orientationBit;

        Header(long width, long height, int orientation, int orientationBit) {
            this.width = width;
            this.height = height;
            this.orientation = orientation;
            this.orientationBit = orientationBit;
        }
    }

    /** Where everything is in a file, read again at each save. */
    private static final class Layout {
        /** Whether the file is a bare codestream, with no boxes. */
        final boolean bare;

        /** Its boxes in order, or none for a bare codestream. */
        @NonNull
        final List<IsoBoxes.Box> boxes;

        /** For each box, the type of box a brob stands for, or null for any other box. */
        @NonNull
        final List<String> compressed;

        /** The codestream's pieces in order, each as {start, end} in the file. */
        @NonNull
        final List<long[]> codestream;

        Layout(boolean bare, @NonNull List<IsoBoxes.Box> boxes, @NonNull List<String> compressed,
                @NonNull List<long[]> codestream) {
            this.bare = bare;
            this.boxes = boxes;
            this.compressed = compressed;
            this.codestream = codestream;
        }

        /** Whether a brob stands for a box of a type. */
        boolean hasCompressed(@NonNull String type) {
            return compressed.contains(type);
        }

        /** The first box of a type, or null. */
        @Nullable
        IsoBoxes.Box first(@NonNull String type) {
            return IsoBoxes.find(boxes, type);
        }

        /** How many boxes there are of a type. */
        int count(@NonNull String type) {
            int count = 0;
            for (IsoBoxes.Box box : boxes) {
                if (type.equals(box.type)) {
                    count++;
                }
            }
            return count;
        }
    }

    /** Whether the file is a bare codestream, with no boxes. */
    private final boolean mBare;

    /** The bare TIFF block of the Exif box, or null. */
    @Nullable
    private final byte[] mTiff;

    /** Whether the Exif is in a box this cannot read, so it is kept as it is. */
    private final boolean mExifUnreadable;

    /** The packet, as read or as changed since. */
    @NonNull
    private final Xmp mXmp;

    /** Whether the XMP is in a box this cannot read, so it is kept as it is. */
    private final boolean mXmpUnreadable;

    /** Whether the packet has changed. */
    private boolean mXmpDirty;

    /** The codestream's header, or null if it could not be read. */
    @Nullable
    private final Header mHeader;

    /** An orientation to write into the codestream's header at the next save, or 0. */
    private int mNewOrientation;

    private JxlContainer(boolean bare, @Nullable byte[] tiff, boolean exifUnreadable,
            @NonNull Xmp xmp, boolean xmpUnreadable, @Nullable Header header, boolean writable)
            throws IOException {
        super(writable);
        mBare = bare;
        mTiff = tiff;
        mExifUnreadable = exifUnreadable;
        mXmp = xmp;
        mXmpUnreadable = xmpUnreadable;
        mHeader = header;
        setReadExif(tiff == null ? null : readTiff(tiff));
    }

    /** Whether a file starts as a bare codestream does. */
    static boolean isCodestream(@NonNull byte[] head) {
        return head.length >= 2 && Bytes.u8(head, 0) == 0xFF && Bytes.u8(head, 1) == 0x0A;
    }

    /** Whether a file starts with the container's signature box. */
    static boolean isContainer(@NonNull byte[] head) {
        return Bytes.startsWith(head, 0, SIGNATURE);
    }

    @WorkerThread
    @NonNull
    static JxlContainer read(@NonNull ByteSource source, boolean writable) throws IOException {
        Layout layout = layout(source);
        byte[] tiff = null;
        boolean exifSeen = false;
        boolean exifUnreadable = false;
        Xmp xmp = null;
        boolean xmlSeen = false;
        boolean xmpUnreadable = false;
        // The first box of each kind is read, compressed or not. Any box of a kind that cannot be
        // read, such as a compressed one without the add-on, keeps that kind as it is.
        for (int i = 0; i < layout.boxes.size(); i++) {
            IsoBoxes.Box box = layout.boxes.get(i);
            String compressed = layout.compressed.get(i);
            String type = compressed != null ? compressed : box.type;
            if (!EXIF.equals(type) && !XML.equals(type)) {
                continue;
            }
            byte[] contents = compressed != null ? decompressed(source, box)
                    : contents(source, box);
            if (EXIF.equals(type)) {
                byte[] read = exifTiff(contents);
                exifUnreadable |= read == null;
                if (!exifSeen) {
                    tiff = read;
                }
                exifSeen = true;
            } else {
                xmpUnreadable |= contents == null;
                if (!xmlSeen && contents != null) {
                    xmp = Xmp.parse(contents);
                }
                xmlSeen = true;
            }
        }
        return new JxlContainer(layout.bare, exifUnreadable ? null : tiff, exifUnreadable,
                xmp == null || xmpUnreadable ? Xmp.empty() : xmp, xmpUnreadable,
                header(head(source, layout.codestream)), writable);
    }

    /** Where everything is in a file. */
    @WorkerThread
    @NonNull
    private static Layout layout(@NonNull ByteSource source) throws IOException {
        byte[] head = source.bytesUpTo(0, SIGNATURE.length);
        if (isCodestream(head)) {
            return new Layout(true, Collections.<IsoBoxes.Box>emptyList(),
                    Collections.<String>emptyList(),
                    Collections.singletonList(new long[] {0, source.length()}));
        }
        if (!isContainer(head)) {
            throw new IOException("Not a JPEG XL file");
        }
        List<IsoBoxes.Box> boxes = IsoBoxes.children(source, 0, source.length());
        List<String> compressed = new ArrayList<>();
        List<long[]> codestream = new ArrayList<>();
        for (IsoBoxes.Box box : boxes) {
            compressed.add(BROTLI.equals(box.type) && box.dataSize() >= 4
                    ? Bytes.fourCc(source.bytes(box.data(), 4), 0) : null);
            if (CODESTREAM.equals(box.type)) {
                codestream.add(new long[] {box.data(), box.end()});
            } else if (PARTIAL_CODESTREAM.equals(box.type) && box.dataSize() >= 4) {
                codestream.add(new long[] {box.data() + 4, box.end()});
            }
        }
        return new Layout(false, boxes, compressed, codestream);
    }

    /**
     * What a brob box holds, decompressed by the JPEG XL add-on, or null where it is not here or
     * the box is not Brotli.
     */
    @WorkerThread
    @Nullable
    private static byte[] decompressed(@NonNull ByteSource source, @NonNull IsoBoxes.Box box)
            throws IOException {
        byte[] contents = contents(source, box);
        if (contents == null || contents.length <= 4) {
            return null;
        }
        return JpegXl.decompress(Arrays.copyOfRange(contents, 4, contents.length));
    }

    /** A metadata box's contents, or null if it is too large to be metadata. */
    @WorkerThread
    @Nullable
    private static byte[] contents(@NonNull ByteSource source, @NonNull IsoBoxes.Box box)
            throws IOException {
        return box.dataSize() > MAX_METADATA_BYTES ? null
                : source.bytes(box.data(), box.dataSize());
    }

    /**
     * The TIFF block of an Exif box's contents, found from the offset before it, or null if
     * there is none where it says.
     */
    @VisibleForTesting
    @Nullable
    static byte[] exifTiff(@Nullable byte[] contents) {
        if (contents == null || contents.length < EXIF_OFFSET_BYTES) {
            return null;
        }
        long offset = Bytes.u32(contents, 0);
        if (offset > contents.length - EXIF_OFFSET_BYTES) {
            return null;
        }
        return tiffOf(Arrays.copyOfRange(contents, EXIF_OFFSET_BYTES + (int) offset,
                contents.length));
    }

    /** The first bytes of the codestream, across its parts. */
    @WorkerThread
    @NonNull
    private static byte[] head(@NonNull ByteSource source, @NonNull List<long[]> codestream)
            throws IOException {
        byte[] head = new byte[0];
        for (long[] piece : codestream) {
            if (head.length >= HEADER_BYTES) {
                break;
            }
            int count = (int) Math.min(HEADER_BYTES - head.length, piece[1] - piece[0]);
            head = Bytes.concat(head, source.bytesUpTo(piece[0], count));
        }
        return head;
    }

    /** Where a byte of the codestream is in the file. */
    private static long fileOffset(@NonNull List<long[]> codestream, int at) throws IOException {
        long remaining = at;
        for (long[] piece : codestream) {
            if (remaining < piece[1] - piece[0]) {
                return piece[0] + remaining;
            }
            remaining -= piece[1] - piece[0];
        }
        throw new IOException("The codestream ends before its header does");
    }

    /**
     * Reads the codestream's size header and as much of its image metadata as says which way up
     * the picture goes.
     *
     * @return the header, or null if this is not a codestream or it is cut short
     */
    @VisibleForTesting
    @Nullable
    static Header header(@NonNull byte[] codestream) {
        if (!isCodestream(codestream)) {
            return null;
        }
        BitReader bits = new BitReader(codestream, 16);
        try {
            boolean small = bits.read(1) == 1;
            long height = small ? (bits.read(5) + 1) * 8L : bits.size();
            int ratio = bits.read(3);
            long width = ratio != 0 ? height * RATIO_WIDTH[ratio] / RATIO_HEIGHT[ratio]
                    : small ? (bits.read(5) + 1) * 8L : bits.size();
            // all_default, then extra_fields, which is where the orientation is kept.
            if (bits.read(1) == 0 && bits.read(1) == 1) {
                int at = bits.position();
                return new Header(width, height, bits.read(3) + 1, at);
            }
            return new Header(width, height, 1, -1);
        } catch (IOException cutShort) {
            return null;
        }
    }

    /** Reads a codestream's bits, which are packed starting from each byte's lowest. */
    private static final class BitReader {
        /** What is read. */
        @NonNull
        private final byte[] mData;

        /** The next bit to read. */
        private int mBit;

        BitReader(@NonNull byte[] data, int bit) {
            mData = data;
            mBit = bit;
        }

        /** The next bits, the first read as the lowest. */
        int read(int count) throws IOException {
            int value = 0;
            for (int i = 0; i < count; i++, mBit++) {
                if (mBit >> 3 >= mData.length) {
                    throw new IOException("The codestream's header is cut short");
                }
                value |= ((mData[mBit >> 3] >> (mBit & 7)) & 1) << i;
            }
            return value;
        }

        /** A width or height that is not a multiple of eight: two bits choose how many follow. */
        long size() throws IOException {
            return read(SIZE_BITS[read(2)]) + 1L;
        }

        /** Where the next bit is. */
        int position() {
            return mBit;
        }
    }

    @Override
    int format() {
        return MediaTags.FORMAT_JXL;
    }

    @Override
    int kind() {
        return MediaTags.KIND_IMAGE;
    }

    @Nullable
    @Override
    byte[] tiffBlock() {
        return mTiff;
    }

    @Override
    boolean canWriteExif() {
        return !mExifUnreadable && super.canWriteExif();
    }

    @Override
    boolean keeps(@Field int field) {
        if (field == ORIENTATION) {
            return isWritable() && mHeader != null && mHeader.orientationBit >= 0;
        }
        return super.keeps(field);
    }

    @NonNull
    @Override
    Xmp xmp() {
        return mXmp;
    }

    @Override
    int maxXmpBytes() {
        return isWritable() && !mXmpUnreadable ? Integer.MAX_VALUE : NO_XMP;
    }

    @Override
    void xmpChanged() {
        super.xmpChanged();
        mXmpDirty = true;
    }

    @Override
    int orientation() {
        if (mNewOrientation != 0) {
            return mNewOrientation;
        }
        return mHeader == null ? 0 : mHeader.orientation;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The codestream's header is changed, which decoders follow. An Exif orientation tag, where
     * the file has one, is changed to match, for readers that look there.
     */
    @Override
    boolean setOrientation(int orientation) throws IOException {
        if (!keeps(ORIENTATION)) {
            return false;
        }
        mNewOrientation = orientation;
        markDirty();
        Exif exif = exif();
        if (exif != null && exif.getAttribute(ExifInterface.TAG_ORIENTATION) != null) {
            Exif writable = writableExif();
            if (writable != null) {
                writable.setAttribute(ExifInterface.TAG_ORIENTATION,
                        Integer.toString(orientation));
            }
        }
        return true;
    }

    @Override
    void save(@NonNull File file) throws IOException {
        byte[] tiff = saveWrappedExif();
        byte[] exif = tiff == null ? null : Bytes.concat(new byte[EXIF_OFFSET_BYTES], tiff);
        byte[] packet = mXmpDirty ? (mXmp.isEmpty() ? new byte[0] : mXmp.toBytes()) : null;
        Map<Long, byte[]> inPlace;
        try (ByteSource source = ByteSource.of(file)) {
            Layout layout = layout(source);
            TreeMap<Long, Byte> patches = mNewOrientation == 0 ? new TreeMap<Long, Byte>()
                    : orientationPatches(source, layout, mNewOrientation);
            inPlace = inPlace(layout, exif, packet, patches);
            if (inPlace == null) {
                rewrite(file, source, layout, exif, packet, patches);
            }
        }
        if (inPlace != null && !inPlace.isEmpty()) {
            try (RandomAccessFile out = new RandomAccessFile(file, "rw")) {
                for (Map.Entry<Long, byte[]> write : inPlace.entrySet()) {
                    out.seek(write.getKey());
                    out.write(write.getValue());
                }
            }
        }
        mXmpDirty = false;
        mNewOrientation = 0;
        saved();
    }

    /** The bytes that change in the codestream's header for a new orientation, by file offset. */
    @WorkerThread
    @NonNull
    private static TreeMap<Long, Byte> orientationPatches(@NonNull ByteSource source,
            @NonNull Layout layout, int orientation) throws IOException {
        byte[] head = head(source, layout.codestream);
        Header header = header(head);
        if (header == null || header.orientationBit < 0) {
            throw new IOException("The codestream's header has no place for an orientation");
        }
        byte[] changed = head.clone();
        for (int i = 0; i < 3; i++) {
            int bit = header.orientationBit + i;
            int mask = 1 << (bit & 7);
            changed[bit >> 3] = (byte) ((((orientation - 1) >> i) & 1) != 0
                    ? changed[bit >> 3] | mask : changed[bit >> 3] & ~mask);
        }
        TreeMap<Long, Byte> patches = new TreeMap<>();
        for (int i = 0; i < head.length; i++) {
            if (changed[i] != head[i]) {
                patches.put(fileOffset(layout.codestream, i), changed[i]);
            }
        }
        return patches;
    }

    /**
     * The writes that save the changes without moving anything, or null if they cannot: a box
     * to be removed or added, one that has outgrown its place, or one with a compressed copy or
     * a second box of its type beside it.
     */
    @Nullable
    private static Map<Long, byte[]> inPlace(@NonNull Layout layout, @Nullable byte[] exif,
            @Nullable byte[] packet, @NonNull TreeMap<Long, Byte> patches) {
        Map<Long, byte[]> writes = new TreeMap<>();
        for (Map.Entry<Long, Byte> patch : patches.entrySet()) {
            writes.put(patch.getKey(), new byte[] {patch.getValue()});
        }
        if (exif != null) {
            IsoBoxes.Box box = soleBox(layout, EXIF);
            if (box == null || box.dataSize() < exif.length) {
                return null;
            }
            writes.put(box.data(), Arrays.copyOf(exif, (int) box.dataSize()));
        }
        if (packet != null) {
            IsoBoxes.Box box = soleBox(layout, XML);
            if (packet.length == 0 || box == null || box.dataSize() < packet.length) {
                return null;
            }
            writes.put(box.data(), padPacket(packet, (int) box.dataSize()));
        }
        return writes;
    }

    /** The one box of a type, or null if there is none, or more, or a compressed one too. */
    @Nullable
    private static IsoBoxes.Box soleBox(@NonNull Layout layout, @NonNull String type) {
        if (layout.bare || layout.count(type) != 1 || layout.hasCompressed(type)) {
            return null;
        }
        IsoBoxes.Box box = layout.first(type);
        return box == null || box.dataSize() > MAX_METADATA_BYTES ? null : box;
    }

    /**
     * A packet padded with spaces to a size, inside its wrapper where it has one, which is where
     * XMP keeps the padding that lets it be edited in place.
     */
    @VisibleForTesting
    @NonNull
    static byte[] padPacket(@NonNull byte[] packet, int size) {
        int at = Bytes.lastIndexOf(packet, PACKET_END);
        if (at < 0) {
            at = packet.length;
        }
        byte[] padded = new byte[size];
        int padding = size - packet.length;
        System.arraycopy(packet, 0, padded, 0, at);
        Arrays.fill(padded, at, at + padding, (byte) ' ');
        System.arraycopy(packet, at, padded, at + padding, packet.length - at);
        return padded;
    }

    /**
     * Writes the file again: a container with the new boxes where the old ones were, or ahead of
     * the codestream for a kind of box that is new to it.
     */
    @WorkerThread
    private static void rewrite(@NonNull File file, @NonNull ByteSource source,
            @NonNull Layout layout, @Nullable byte[] exif, @Nullable byte[] packet,
            @NonNull TreeMap<Long, Byte> patches) throws IOException {
        IsoBoxes.Box oldExif = layout.first(EXIF);
        IsoBoxes.Box oldXml = layout.first(XML);
        boolean reconstruction = layout.first(JPEG_RECONSTRUCTION) != null;
        // A JPEG reconstruction box rebuilds around the Exif and XMP at the sizes they had, so
        // contents that still fit keep them, padded, and any other change drops it. A
        // compressed box being replaced is a change of size too.
        final byte[] exifContents = exif == null ? null
                : reconstruction ? fitted(exif, oldExif, false) : exif;
        final byte[] xmlContents = packet == null ? null
                : reconstruction ? fitted(packet, oldXml, true) : packet;
        final boolean dropReconstruction = changesSize(exifContents, oldExif)
                || changesSize(xmlContents, oldXml)
                || exifContents != null && layout.hasCompressed(EXIF)
                || xmlContents != null && layout.hasCompressed(XML);
        MediaFiles.replace(file, out -> {
            boolean exifPlaced = exifContents == null;
            boolean xmlPlaced = xmlContents == null;
            if (layout.bare) {
                out.write(SIGNATURE);
                out.write(ftyp());
                writeNew(out, EXIF, exifContents);
                writeNew(out, XML, xmlContents);
                long length = source.length();
                out.write(boxHeader(CODESTREAM, length));
                copy(source, 0, length, out, patches);
                return;
            }
            for (int i = 0; i < layout.boxes.size(); i++) {
                IsoBoxes.Box box = layout.boxes.get(i);
                // A brob stands for the box it holds, so it goes with that kind of box.
                String replaced = BROTLI.equals(box.type) ? layout.compressed.get(i) : box.type;
                if (EXIF.equals(replaced) && exifContents != null) {
                    if (!exifPlaced) {
                        writeNew(out, EXIF, exifContents);
                        exifPlaced = true;
                    }
                    continue;
                }
                if (XML.equals(replaced) && xmlContents != null) {
                    if (!xmlPlaced) {
                        writeNew(out, XML, xmlContents);
                        xmlPlaced = true;
                    }
                    continue;
                }
                if (JPEG_RECONSTRUCTION.equals(box.type) && dropReconstruction) {
                    continue;
                }
                if (CODESTREAM.equals(box.type) || PARTIAL_CODESTREAM.equals(box.type)) {
                    // Metadata new to the file goes ahead of the codestream, where a reader
                    // finds it without reading the picture.
                    if (!exifPlaced) {
                        writeNew(out, EXIF, exifContents);
                        exifPlaced = true;
                    }
                    if (!xmlPlaced) {
                        writeNew(out, XML, xmlContents);
                        xmlPlaced = true;
                    }
                }
                copyBox(source, box, out, patches);
            }
            if (!exifPlaced) {
                writeNew(out, EXIF, exifContents);
            }
            if (!xmlPlaced) {
                writeNew(out, XML, xmlContents);
            }
        });
    }

    /**
     * New contents padded to the size of the box they replace where they fit, so a JPEG
     * reconstruction box still finds them the size it recorded; otherwise as they are.
     */
    @NonNull
    private static byte[] fitted(@NonNull byte[] contents, @Nullable IsoBoxes.Box old,
            boolean packet) {
        if (old == null || contents.length == 0 || old.dataSize() < contents.length
                || old.dataSize() > MAX_METADATA_BYTES) {
            return contents;
        }
        return packet ? padPacket(contents, (int) old.dataSize())
                : Arrays.copyOf(contents, (int) old.dataSize());
    }

    /** Whether new contents, which may be empty to remove the box, differ in size from a box's. */
    private static boolean changesSize(@Nullable byte[] contents, @Nullable IsoBoxes.Box old) {
        return contents != null && old != null && old.dataSize() != contents.length;
    }

    /** Writes a box unless its contents are empty, which removes it. */
    private static void writeNew(@NonNull OutputStream out, @NonNull String type,
            @Nullable byte[] contents) throws IOException {
        if (contents != null && contents.length > 0) {
            out.write(boxHeader(type, contents.length));
            out.write(contents);
        }
    }

    /** A box's header, with a 64-bit size when an ordinary one cannot hold it. */
    @NonNull
    private static byte[] boxHeader(@NonNull String type, long contents) {
        if (contents + 8 <= MAX_SMALL_BOX) {
            byte[] header = new byte[8];
            Bytes.put32(header, 0, contents + 8);
            System.arraycopy(Bytes.fourCc(type), 0, header, 4, 4);
            return header;
        }
        byte[] header = new byte[16];
        Bytes.put32(header, 0, 1);
        System.arraycopy(Bytes.fourCc(type), 0, header, 4, 4);
        Bytes.put64(header, 8, contents + 16);
        return header;
    }

    /** The ftyp box a new container gets: the "jxl " brand, version 0, compatible with itself. */
    @NonNull
    private static byte[] ftyp() {
        return IsoBoxes.box("ftyp", Bytes.fourCc("jxl "), new byte[4], Bytes.fourCc("jxl "));
    }

    /**
     * Copies a box as it is, but for a box that ran to the end of the file, which is given its
     * size, since something may now follow it.
     */
    @WorkerThread
    private static void copyBox(@NonNull ByteSource source, @NonNull IsoBoxes.Box box,
            @NonNull OutputStream out, @NonNull TreeMap<Long, Byte> patches) throws IOException {
        if (box.toEnd) {
            out.write(boxHeader(box.type, box.dataSize()));
            copy(source, box.data(), box.end(), out, patches);
        } else {
            copy(source, box.offset, box.end(), out, patches);
        }
    }

    /** Copies a range of the file, with some of its bytes changed. */
    @WorkerThread
    private static void copy(@NonNull ByteSource source, long from, long to,
            @NonNull OutputStream out, @NonNull TreeMap<Long, Byte> patches) throws IOException {
        long at = from;
        for (Map.Entry<Long, Byte> patch : patches.subMap(from, to).entrySet()) {
            MediaFiles.copy(source, at, patch.getKey(), out);
            out.write(patch.getValue());
            at = patch.getKey() + 1;
        }
        MediaFiles.copy(source, at, to, out);
    }
}
