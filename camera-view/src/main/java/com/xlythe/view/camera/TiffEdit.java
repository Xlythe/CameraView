package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Changes a TIFF's own metadata without moving a byte of it, as a DNG or any other TIFF needs:
 * its strips, tiles and maker notes are found by where they are in the file.
 *
 * <p>IFD0, and the Exif and GPS directories when they change, are written again at the end of
 * the file. Every entry a change leaves alone still points where it did, and the header is
 * pointed at the new IFD0, so the old directories are simply no longer read.</p>
 *
 * <p>The Exif fields themselves are changed the way every other format's are, in a small TIFF
 * of just the descriptive tags wrapped in a JPEG. What changed is found by comparing it with the
 * same block saved without changes, so the tags the Exif writer drops or rewrites on every save
 * are left as the file has them.</p>
 */
final class TiffEdit {
    /** The IFD0 tags the small TIFF carries: what describes the picture, not its layout. */
    private static final Set<Integer> DESCRIPTIVE = new HashSet<>(Arrays.asList(
            0x010E, // ImageDescription
            0x010F, // Make
            0x0110, // Model
            0x0112, // Orientation
            0x0131, // Software
            0x0132, // DateTime
            0x013B, // Artist
            0x8298)); // Copyright

    /** The IFD0 tag of DateTime, which a save stamps. */
    private static final int TAG_DATE_TIME = 0x0132;

    /** The IFD0 tag that points to the Exif directory. */
    private static final int TAG_EXIF = 0x8769;

    /** The IFD0 tag that points to the GPS directory. */
    private static final int TAG_GPS = 0x8825;

    /** The Exif tag that points to the interoperability directory. */
    private static final int TAG_INTEROPERABILITY = 0xA005;

    /** The Exif tag of a camera maker's notes, which may point into the file by offset. */
    static final int TAG_MAKER_NOTE = 0x927C;

    /** The IFD0 tag that holds an XMP packet. */
    static final int TAG_XMP = 700;

    /** A type: an unsigned byte. */
    private static final int TYPE_BYTE = 1;

    /** A type: an unsigned 32-bit integer. */
    private static final int TYPE_LONG = 4;

    /** A type: an unsigned rational. */
    private static final int TYPE_RATIONAL = 5;

    /** A type: a signed rational. */
    private static final int TYPE_SRATIONAL = 10;

    /** A type: UTF-8 text, which Exif 3.0 added for the title and the photographer. */
    private static final int TYPE_UTF8 = 129;

    /** The bytes of one value of each type, by its number. */
    private static final int[] TYPE_SIZES = {0, 1, 1, 2, 4, 8, 1, 1, 2, 4, 8, 4, 8, 4};

    /** The largest value the small TIFF carries; a larger one stays as the file has it. */
    private static final int MAX_CARRIED = 4096;

    /** The most entries a directory may have before it is taken for something else. */
    private static final int MAX_ENTRIES = 4096;

    /** The largest offset a classic TIFF can hold. */
    private static final long MAX_OFFSET = 0xFFFFFFFFL;

    /** IFD0, as an index into a TIFF's directories. */
    private static final int IFD0 = 0;

    /** The Exif directory, as an index into a TIFF's directories. */
    private static final int EXIF = 1;

    /** The GPS directory, as an index into a TIFF's directories. */
    private static final int GPS = 2;

    private TiffEdit() {}

    /** One entry of a directory. */
    @VisibleForTesting
    static final class Entry {
        /** Its tag. */
        final int tag;

        /** Its type, as TIFF numbers them. */
        final int type;

        /** How many values it holds. */
        final long count;

        /** Its value field as stored: the value itself when it fits, or where the value is. */
        @NonNull
        final byte[] field;

        /** Its value in the file's byte order, or null if it was too large to read. */
        @Nullable
        final byte[] value;

        /** Whether the value is to be written, rather than left where the field points. */
        final boolean fresh;

        Entry(int tag, int type, long count, @NonNull byte[] field, @Nullable byte[] value,
                boolean fresh) {
            this.tag = tag;
            this.type = type;
            this.count = count;
            this.field = field;
            this.value = value;
            this.fresh = fresh;
        }

        /** A new entry, whose value is written wherever it goes. */
        @NonNull
        static Entry of(int tag, int type, long count, @NonNull byte[] value) {
            return new Entry(tag, type, count, new byte[4], value, true);
        }

        /** How many bytes the value takes, or -1 for a type TIFF does not define. */
        long length() {
            int size = typeSize(type);
            return size > 0 ? count * size : -1;
        }

        /** Whether this entry says the same as another, in the same byte order. */
        boolean sameAs(@NonNull Entry other) {
            return type == other.type && count == other.count && value != null
                    && Arrays.equals(value, other.value);
        }
    }

    /** One directory: its entries by tag, and where the next directory is. */
    @VisibleForTesting
    static final class Directory {
        /** The entries, by tag. */
        @NonNull
        final Map<Integer, Entry> entries = new TreeMap<>();

        /** The 4 bytes that say where the next directory is, as stored. */
        @NonNull
        byte[] next = new byte[4];
    }

    /** A TIFF's byte order and the directories this changes. */
    @VisibleForTesting
    static final class Tiff {
        /** Whether it is little-endian. */
        final boolean little;

        /** IFD0, the Exif directory and the GPS directory; either of the last two may be null. */
        @NonNull
        final Directory[] directories = new Directory[3];

        Tiff(boolean little) {
            this.little = little;
        }

        /** IFD0. */
        @NonNull
        Directory ifd0() {
            return directories[IFD0];
        }

        /** The Exif directory, or null. */
        @Nullable
        Directory exif() {
            return directories[EXIF];
        }
    }

    // ---------- Reading ----------

    /**
     * Reads a TIFF's IFD0 and the Exif and GPS directories it points to. A value is read when it
     * is no larger than a limit, and otherwise only where it is is kept.
     *
     * @throws IOException if it is not a classic TIFF, or a directory runs past the file
     */
    @WorkerThread
    @NonNull
    @VisibleForTesting
    static Tiff read(@NonNull ByteSource source, long maxValue) throws IOException {
        byte[] header = source.bytesUpTo(0, 8);
        if (header.length < 8 || !ExifImageContainer.isTiffHeader(header, 0)) {
            throw new IOException("Not a classic TIFF");
        }
        Tiff tiff = new Tiff(header[0] == 'I');
        tiff.directories[IFD0] = directory(source, tiff.little, u32(header, 4, tiff.little),
                maxValue);
        Entry exif = tiff.directories[IFD0].entries.get(TAG_EXIF);
        if (exif != null) {
            tiff.directories[EXIF] = directory(source, tiff.little,
                    u32(exif.field, 0, tiff.little), maxValue);
        }
        Entry gps = tiff.directories[IFD0].entries.get(TAG_GPS);
        if (gps != null) {
            tiff.directories[GPS] = directory(source, tiff.little,
                    u32(gps.field, 0, tiff.little), maxValue);
        }
        return tiff;
    }

    @WorkerThread
    @NonNull
    private static Directory directory(@NonNull ByteSource source, boolean little, long at,
            long maxValue) throws IOException {
        if (at < 8 || at + 2 > source.length()) {
            throw new IOException("A directory outside the file");
        }
        int count = u16(source.bytes(at, 2), 0, little);
        if (count > MAX_ENTRIES || at + 2 + count * 12L + 4 > source.length()) {
            throw new IOException("A directory that runs past the file");
        }
        byte[] entries = source.bytes(at + 2, count * 12L + 4);
        Directory directory = new Directory();
        for (int i = 0; i < count; i++) {
            int e = i * 12;
            int tag = u16(entries, e, little);
            int type = u16(entries, e + 2, little);
            long values = u32(entries, e + 4, little);
            byte[] field = Arrays.copyOfRange(entries, e + 8, e + 12);
            long length = new Entry(tag, type, values, field, null, false).length();
            byte[] value = null;
            if (length >= 0 && length <= 4) {
                value = Arrays.copyOf(field, (int) length);
            } else if (length > 4 && length <= maxValue) {
                long offset = u32(field, 0, little);
                if (offset + length <= source.length()) {
                    value = source.bytes(offset, length);
                }
            }
            directory.entries.put(tag, new Entry(tag, type, values, field, value, false));
        }
        directory.next = Arrays.copyOfRange(entries, count * 12, count * 12 + 4);
        return directory;
    }

    /** Whether the Exif directory holds a camera maker's notes, as a camera's raw format does. */
    static boolean hasMakerNote(@NonNull Tiff tiff) {
        Directory exif = tiff.exif();
        return exif != null && exif.entries.containsKey(TAG_MAKER_NOTE);
    }

    // ---------- The small TIFF ----------

    /**
     * The descriptive tags of a TIFF as a small TIFF of their own, in the same byte order, for
     * the Exif writer to change: IFD0's description, maker, model, orientation, software, time,
     * artist and copyright, and the Exif and GPS directories but for the maker's notes and any
     * value too large to carry.
     */
    @NonNull
    @VisibleForTesting
    static byte[] descriptive(@NonNull Tiff tiff) {
        Directory[] small = new Directory[3];
        small[IFD0] = new Directory();
        for (Entry entry : tiff.ifd0().entries.values()) {
            if (DESCRIPTIVE.contains(entry.tag) && entry.value != null) {
                small[IFD0].entries.put(entry.tag, carried(entry));
            }
        }
        for (int d = EXIF; d <= GPS; d++) {
            if (tiff.directories[d] == null) {
                continue;
            }
            small[d] = new Directory();
            for (Entry entry : tiff.directories[d].entries.values()) {
                if (entry.value != null && entry.value.length <= MAX_CARRIED
                        && entry.tag != TAG_MAKER_NOTE && entry.tag != TAG_INTEROPERABILITY) {
                    small[d].entries.put(entry.tag, carried(entry));
                }
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[8], 0, 8);
        long ifd0 = write(out, 0, small, tiff.little);
        byte[] block = out.toByteArray();
        block[0] = (byte) (tiff.little ? 'I' : 'M');
        block[1] = block[0];
        put16(block, 2, 42, tiff.little);
        put32(block, 4, ifd0, tiff.little);
        return block;
    }

    /** An entry whose value goes wherever it is written. */
    @NonNull
    private static Entry carried(@NonNull Entry entry) {
        return new Entry(entry.tag, entry.type, entry.count, new byte[4], entry.value, true);
    }

    // ---------- Changing ----------

    /**
     * Writes changes into a TIFF: the Exif writer's, found by comparing the block it saved with
     * the same block saved unchanged, and a new XMP packet.
     *
     * @param edited the small TIFF as the Exif writer saved it with changes, or null for none
     * @param unchanged the same small TIFF saved with no changes, or null when edited is
     * @param xmp the new packet, empty to remove it, or null to leave it as it is
     */
    @WorkerThread
    static void save(@NonNull File file, @Nullable byte[] edited, @Nullable byte[] unchanged,
            @Nullable byte[] xmp) throws IOException {
        Tiff tiff;
        long length;
        try (ByteSource source = ByteSource.of(file)) {
            tiff = read(source, 0);
            length = source.length();
        }
        boolean changed = false;
        if (edited != null && unchanged != null) {
            Tiff after = read(ByteSource.of(edited), Integer.MAX_VALUE);
            Tiff before = read(ByteSource.of(unchanged), Integer.MAX_VALUE);
            for (int d = IFD0; d <= GPS; d++) {
                changed |= apply(tiff, d, before.directories[d], after.directories[d],
                        after.little);
            }
        }
        if (xmp != null) {
            if (xmp.length == 0) {
                tiff.ifd0().entries.remove(TAG_XMP);
            } else {
                tiff.ifd0().entries.put(TAG_XMP, Entry.of(TAG_XMP, TYPE_BYTE, xmp.length, xmp));
            }
            changed = true;
        }
        if (changed) {
            append(file, length, tiff);
        }
    }

    /**
     * Puts into one of a TIFF's directories what changed between two saves of the small TIFF,
     * in the TIFF's byte order. DateTime follows the edited save, which stamps it, as every save
     * of a picture does.
     *
     * @return whether anything changed
     */
    private static boolean apply(@NonNull Tiff tiff, int which, @Nullable Directory before,
            @Nullable Directory after, boolean fromLittle) {
        Map<Integer, Entry> was = before == null ? Collections.<Integer, Entry>emptyMap()
                : before.entries;
        Map<Integer, Entry> is = after == null ? Collections.<Integer, Entry>emptyMap()
                : after.entries;
        Set<Integer> tags = new HashSet<>(was.keySet());
        tags.addAll(is.keySet());
        boolean changed = false;
        for (int tag : tags) {
            if (tag == TAG_EXIF || tag == TAG_GPS || tag == TAG_INTEROPERABILITY
                    || tag == TAG_MAKER_NOTE || (which == IFD0 && !DESCRIPTIVE.contains(tag))) {
                continue;
            }
            Entry old = was.get(tag);
            Entry now = is.get(tag);
            Directory directory = tiff.directories[which];
            if (now == null) {
                if ((old != null || tag == TAG_DATE_TIME) && directory != null
                        && directory.entries.remove(tag) != null) {
                    changed = true;
                }
            } else if (now.value != null
                    && (old == null || !now.sameAs(old) || tag == TAG_DATE_TIME)) {
                if (directory == null) {
                    directory = new Directory();
                    tiff.directories[which] = directory;
                }
                byte[] value = fromLittle == tiff.little ? now.value
                        : reversed(now.value, now.type);
                directory.entries.put(tag, Entry.of(tag, now.type, now.count, value));
                changed = true;
            }
        }
        return changed;
    }

    /** The bytes of one value of a type, or 0 for a type TIFF does not define. */
    private static int typeSize(int type) {
        if (type == TYPE_UTF8) {
            return 1;
        }
        return type > 0 && type < TYPE_SIZES.length ? TYPE_SIZES[type] : 0;
    }

    /** Each value of a type with its bytes the other way round, for the other byte order. */
    @NonNull
    private static byte[] reversed(@NonNull byte[] value, int type) {
        int size = Math.max(1, typeSize(type));
        if (type == TYPE_RATIONAL || type == TYPE_SRATIONAL) {
            // Two numbers of four bytes each.
            size = 4;
        }
        byte[] out = value.clone();
        for (int at = 0; size > 1 && at + size <= out.length; at += size) {
            for (int i = 0; i < size / 2; i++) {
                byte swap = out[at + i];
                out[at + i] = out[at + size - 1 - i];
                out[at + size - 1 - i] = swap;
            }
        }
        return out;
    }

    /** Appends the directories to the file, and points its header at the new IFD0. */
    @WorkerThread
    private static void append(@NonNull File file, long length, @NonNull Tiff tiff)
            throws IOException {
        for (int d = EXIF; d <= GPS; d++) {
            if (tiff.directories[d] != null && tiff.directories[d].entries.isEmpty()) {
                tiff.directories[d] = null;
                tiff.ifd0().entries.remove(d == EXIF ? TAG_EXIF : TAG_GPS);
            }
        }
        // A directory starts on a word boundary.
        long start = length + (length & 1);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long ifd0 = write(out, start, tiff.directories, tiff.little);
        if (start + out.size() > MAX_OFFSET) {
            throw new IOException("No room in a classic TIFF for its metadata");
        }
        byte[] pointer = new byte[4];
        put32(pointer, 0, ifd0, tiff.little);
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.seek(length);
            if (start > length) {
                raf.write(0);
            }
            raf.write(out.toByteArray());
            raf.seek(4);
            raf.write(pointer);
        }
    }

    /**
     * Writes the GPS and Exif directories that are given, then IFD0 pointing to them, each
     * followed by its fresh values that do not fit in their entries.
     *
     * @param base where in the file the output starts
     * @return where IFD0 is
     */
    private static long write(@NonNull ByteArrayOutputStream out, long base,
            @NonNull Directory[] directories, boolean little) {
        Directory ifd0 = directories[IFD0];
        for (int d = GPS; d >= EXIF; d--) {
            if (directories[d] == null) {
                continue;
            }
            long at = writeDirectory(out, base, directories[d], little);
            byte[] field = new byte[4];
            put32(field, 0, at, little);
            int tag = d == EXIF ? TAG_EXIF : TAG_GPS;
            ifd0.entries.put(tag, new Entry(tag, TYPE_LONG, 1, field, null, false));
        }
        return writeDirectory(out, base, ifd0, little);
    }

    /** Writes a directory and the fresh values that do not fit their entries; returns where. */
    private static long writeDirectory(@NonNull ByteArrayOutputStream out, long base,
            @NonNull Directory directory, boolean little) {
        if ((out.size() & 1) != 0) {
            out.write(0);
        }
        long at = base + out.size();
        int count = directory.entries.size();
        byte[] table = new byte[2 + count * 12 + 4];
        put16(table, 0, count, little);
        ByteArrayOutputStream values = new ByteArrayOutputStream();
        long valuesAt = at + table.length;
        int i = 0;
        for (Entry entry : directory.entries.values()) {
            int e = 2 + i * 12;
            put16(table, e, entry.tag, little);
            put16(table, e + 2, entry.type, little);
            put32(table, e + 4, entry.count, little);
            if (entry.fresh && entry.value != null) {
                if (entry.value.length <= 4) {
                    System.arraycopy(entry.value, 0, table, e + 8, entry.value.length);
                } else {
                    put32(table, e + 8, valuesAt + values.size(), little);
                    values.write(entry.value, 0, entry.value.length);
                    if ((values.size() & 1) != 0) {
                        values.write(0);
                    }
                }
            } else {
                System.arraycopy(entry.field, 0, table, e + 8, 4);
            }
            i++;
        }
        System.arraycopy(directory.next, 0, table, table.length - 4, 4);
        out.write(table, 0, table.length);
        byte[] data = values.toByteArray();
        out.write(data, 0, data.length);
        return at;
    }

    // ---------- Bytes ----------

    private static int u16(@NonNull byte[] data, int at, boolean little) {
        return little ? Bytes.u16le(data, at) : Bytes.u16(data, at);
    }

    private static long u32(@NonNull byte[] data, int at, boolean little) {
        return little ? Bytes.u32le(data, at) : Bytes.u32(data, at);
    }

    private static void put16(@NonNull byte[] out, int at, int value, boolean little) {
        if (little) {
            Bytes.put16le(out, at, value);
        } else {
            Bytes.put16(out, at, value);
        }
    }

    private static void put32(@NonNull byte[] out, int at, long value, boolean little) {
        if (little) {
            Bytes.put32le(out, at, value);
        } else {
            Bytes.put32(out, at, value);
        }
    }
}
