package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * Puts new top-level elements into a Matroska segment, as mkvpropedit does: where the old one
 * was, or in the room Void elements leave ahead of the clusters, or at the end of the segment,
 * with the SeekHead pointed at where each one went. The clusters and cues never move, since
 * cues and seek entries find them by where they are.
 *
 * <p>Only a segment that nothing finds by position, with neither a SeekHead nor cues, as a live
 * recording has, is written again whole, with the new elements ahead of its first cluster.</p>
 */
final class MatroskaWriter {
    /** The Void element's ID, which marks room that holds nothing. */
    static final int ID_VOID = 0xEC;
    /** The CRC-32 element's ID, which checks the rest of the element it is first in. */
    static final int ID_CRC32 = 0xBF;
    /** The SeekHead element's ID. */
    static final int ID_SEEK_HEAD = 0x114D9B74;
    /** The Seek element's ID. */
    static final int ID_SEEK = 0x4DBB;
    /** The SeekID element's ID. */
    static final int ID_SEEK_ID = 0x53AB;
    /** The SeekPosition element's ID. */
    static final int ID_SEEK_POSITION = 0x53AC;
    /** The Cues element's ID. */
    static final int ID_CUES = 0x1C53BB6B;

    /** Room left after elements a whole rewrite puts in, so the next change fits in place. */
    private static final int PADDING = 256;

    /** The largest SeekHead this rewrites. */
    private static final long MAX_SEEK_HEAD = 64 * 1024;

    private MatroskaWriter() {}

    /** A top-level element of the segment. */
    @VisibleForTesting
    static final class Element {
        /** Its ID, with its marker bits. */
        final int id;

        /** Where its header starts. */
        final long start;

        /** Where it ends. */
        final long end;

        Element(int id, long start, long end) {
            this.id = id;
            this.start = start;
            this.end = end;
        }
    }

    /** Where the segment is, and the elements in it. */
    @VisibleForTesting
    static final class Layout {
        /** Where the segment's size is. */
        long sizeAt;

        /** How many bytes the segment's size takes. */
        int sizeLength;

        /** Where the segment's data starts, which seek positions count from. */
        long data;

        /** Where the segment ends: the end of the file when its size is not known. */
        long end;

        /** Whether the segment's size is not known. */
        boolean unknownSize;

        /** Whether every element to the end of the segment has a known size. */
        boolean complete = true;

        /** The top-level elements, in order, up to the first of unknown size. */
        @NonNull
        final List<Element> elements = new ArrayList<>();

        /** Where the first cluster is, or the end of what was read if there is none. */
        long firstCluster;

        /** The first element with an ID, or null. */
        @Nullable
        Element first(int id) {
            for (Element element : elements) {
                if (element.id == id) {
                    return element;
                }
            }
            return null;
        }
    }

    /** Reads where the segment and its top-level elements are. */
    @WorkerThread
    @NonNull
    @VisibleForTesting
    static Layout layout(@NonNull ByteSource source) throws IOException {
        long length = source.length();
        long at = 0;
        while (at < length) {
            MatroskaContainer.Header header = MatroskaContainer.header(source, at);
            if (header == null) {
                break;
            }
            if (header.id == MatroskaContainer.ID_SEGMENT) {
                Layout layout = new Layout();
                layout.data = header.data;
                layout.sizeLength = (int) (header.data - at - idLength(header.id));
                layout.sizeAt = header.data - layout.sizeLength;
                layout.unknownSize = header.size == MatroskaContainer.UNKNOWN_SIZE;
                layout.end = layout.unknownSize ? length : header.data + header.size;
                if (layout.end > length) {
                    throw new IOException("A segment that runs past the file");
                }
                long child = layout.data;
                layout.firstCluster = -1;
                while (child < layout.end) {
                    MatroskaContainer.Header element = MatroskaContainer.header(source, child);
                    if (element == null || element.size == MatroskaContainer.UNKNOWN_SIZE
                            || element.data + element.size > layout.end) {
                        layout.complete = false;
                        if (element != null && element.id == MatroskaContainer.ID_CLUSTER
                                && layout.firstCluster < 0) {
                            layout.firstCluster = child;
                        }
                        break;
                    }
                    layout.elements.add(new Element(element.id, child,
                            element.data + element.size));
                    if (element.id == MatroskaContainer.ID_CLUSTER && layout.firstCluster < 0) {
                        layout.firstCluster = child;
                    }
                    child = element.data + element.size;
                }
                if (layout.firstCluster < 0) {
                    layout.firstCluster = child;
                }
                return layout;
            }
            if (header.size == MatroskaContainer.UNKNOWN_SIZE) {
                break;
            }
            at = header.data + header.size;
        }
        throw new IOException("No segment");
    }

    /**
     * Puts new top-level elements into the file in place of the old ones, or takes them out.
     *
     * @param replacements each element's new bytes by its ID, or an empty array to take it out
     * @throws IOException if there is no room for them anywhere the file can be written
     */
    @WorkerThread
    static void write(@NonNull File file, @NonNull Map<Integer, byte[]> replacements)
            throws IOException {
        Layout layout;
        long length;
        Plan plan;
        try (ByteSource source = ByteSource.of(file)) {
            layout = layout(source);
            length = source.length();
            plan = plan(source, layout, length, replacements);
        }
        if (plan != null) {
            plan.apply(file);
        } else if (layout.first(ID_SEEK_HEAD) == null && layout.first(ID_CUES) == null) {
            rewrite(file, layout, replacements);
        } else {
            throw new IOException("No room in the segment for its metadata");
        }
    }

    // ---------- In place ----------

    /** A run of the file that holds nothing, as a Void or as an element taken out. */
    private static final class Room {
        /** Where it starts. */
        long start;

        /** Where it ends. */
        long end;

        Room(long start, long end) {
            this.start = start;
            this.end = end;
        }

        long size() {
            return end - start;
        }
    }

    /** Bytes to write somewhere in the file. */
    private static final class Patch {
        /** Where they go. */
        final long at;

        /** What they are. */
        @NonNull
        final byte[] bytes;

        Patch(long at, @NonNull byte[] bytes) {
            this.at = at;
            this.bytes = bytes;
        }
    }

    /** What to write where, and what to add at the end of the segment. */
    private static final class Plan {
        /** Bytes to write, each with where it goes, in the order they are written. */
        final List<Patch> patches = new ArrayList<>();

        /** What is added at the end of the segment. */
        final ByteArrayOutputStream appended = new ByteArrayOutputStream();

        /** Where the end of the segment is. */
        long end;

        /** Where the segment's size is, to grow it, or -1 to leave it. */
        long sizeAt = -1;

        /** How many bytes the segment's size takes. */
        int sizeLength;

        /** Where the segment's data starts, which its size counts from. */
        long data;

        @WorkerThread
        void apply(@NonNull File file) throws IOException {
            try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
                if (appended.size() > 0) {
                    raf.seek(end);
                    raf.write(appended.toByteArray());
                    if (sizeAt >= 0) {
                        raf.seek(sizeAt);
                        raf.write(vint(end + appended.size() - data, sizeLength));
                    }
                }
                for (Patch patch : patches) {
                    raf.seek(patch.at);
                    raf.write(patch.bytes);
                }
            }
        }
    }

    /** Works out where everything goes, or returns null if it cannot all go in place. */
    @WorkerThread
    @Nullable
    private static Plan plan(@NonNull ByteSource source, @NonNull Layout layout, long length,
            @NonNull Map<Integer, byte[]> replacements) throws IOException {
        Plan plan = new Plan();
        plan.end = layout.end;
        plan.data = layout.data;
        List<Room> rooms = new ArrayList<>();
        for (Element element : layout.elements) {
            if (element.id == ID_VOID) {
                addRoom(rooms, element.start, element.end);
            }
        }
        Element seekHeadElement = layout.first(ID_SEEK_HEAD);
        SeekHead seekHead = seekHeadElement == null
                || seekHeadElement.end - seekHeadElement.start > MAX_SEEK_HEAD ? null
                : SeekHead.parse(source.bytes(seekHeadElement.start,
                        seekHeadElement.end - seekHeadElement.start));
        boolean seekHeadRequired = false;
        List<Integer> movedAhead = new ArrayList<>();
        boolean appendable = layout.complete && layout.end == length;
        for (Map.Entry<Integer, byte[]> replacement : replacements.entrySet()) {
            int id = replacement.getKey();
            byte[] bytes = replacement.getValue();
            Element old = layout.first(id);
            if (bytes.length == 0) {
                if (old != null) {
                    voidOut(plan, rooms, old.start, old.end);
                    if (seekHead != null) {
                        seekHead.remove(id);
                    }
                }
                continue;
            }
            if (old != null) {
                Room room = new Room(old.start, old.end);
                for (Room free : rooms) {
                    if (free.start == room.end) {
                        room.end = free.end;
                    }
                }
                if (fits(bytes.length, room.size())) {
                    put(plan, rooms, room, bytes, false);
                    continue;
                }
                voidOut(plan, rooms, old.start, old.end);
            }
            Room room = frontRoom(rooms, layout, seekHeadElement, bytes.length);
            if (room != null) {
                long at = put(plan, rooms, room, bytes, true);
                if (seekHead != null) {
                    seekHead.move(id, at - layout.data);
                    movedAhead.add(id);
                }
                continue;
            }
            if (!appendable || seekHead == null) {
                // Nothing would find it after the clusters without a seek entry.
                return null;
            }
            long at = layout.end + plan.appended.size();
            plan.appended.write(bytes, 0, bytes.length);
            seekHead.put(id, at - layout.data);
            seekHeadRequired = true;
        }
        if (plan.appended.size() > 0) {
            if (layout.unknownSize) {
                plan.sizeAt = -1;
            } else {
                long size = layout.end + plan.appended.size() - layout.data;
                if (size >= (1L << (7 * layout.sizeLength)) - 1) {
                    return null;
                }
                plan.sizeAt = layout.sizeAt;
                plan.sizeLength = layout.sizeLength;
            }
        }
        if (seekHead != null && seekHead.changed) {
            Room room = new Room(seekHeadElement.start, seekHeadElement.end);
            for (Room free : rooms) {
                if (free.start == room.end) {
                    room.end = free.end;
                }
            }
            byte[] bytes = seekHead.toBytes();
            if (!fits(bytes.length, room.size())) {
                if (seekHeadRequired) {
                    return null;
                }
                // Readers find what is ahead of the clusters without an entry, so the entries
                // that moved there go rather than point to room that holds nothing now.
                for (int id : movedAhead) {
                    seekHead.remove(id);
                }
                bytes = seekHead.toBytes();
            }
            if (fits(bytes.length, room.size())) {
                put(plan, rooms, room, bytes, false);
            }
        }
        return plan;
    }

    /**
     * Room ahead of the first cluster for an element of a size: the smallest that fits, leaving
     * the room just after the SeekHead to last, since it may need to grow into it.
     */
    @Nullable
    private static Room frontRoom(@NonNull List<Room> rooms, @NonNull Layout layout,
            @Nullable Element seekHead, int size) {
        Room best = null;
        for (Room room : rooms) {
            if (room.end > layout.firstCluster || !fits(size, room.size())) {
                continue;
            }
            boolean afterSeekHead = seekHead != null && room.start == seekHead.end;
            boolean bestAfterSeekHead = best != null && seekHead != null
                    && best.start == seekHead.end;
            if (best == null || (bestAfterSeekHead && !afterSeekHead)
                    || (bestAfterSeekHead == afterSeekHead && room.size() < best.size())) {
                best = room;
            }
        }
        return best;
    }

    /** Whether bytes of a size fit room of another: exactly, or with room for a Void after. */
    private static boolean fits(long size, long room) {
        return size == room || size + 2 <= room;
    }

    /**
     * Puts bytes in room, the rest of it made a Void: before them when asked, so the room left
     * stays beside whatever is in front of it, and otherwise after.
     *
     * @return where the bytes went
     */
    private static long put(@NonNull Plan plan, @NonNull List<Room> rooms, @NonNull Room room,
            @NonNull byte[] bytes, boolean atEnd) {
        long left = room.size() - bytes.length;
        long at = atEnd ? room.end - bytes.length : room.start;
        removeRoom(rooms, room.start, room.end);
        plan.patches.add(new Patch(at, bytes));
        if (left > 0) {
            long voidAt = atEnd ? room.start : room.start + bytes.length;
            plan.patches.add(new Patch(voidAt, voidOf(left)));
            addRoom(rooms, voidAt, voidAt + left);
        }
        return at;
    }

    /** Makes an element's place a Void, its old bytes cleared, and room for others. */
    private static void voidOut(@NonNull Plan plan, @NonNull List<Room> rooms, long start,
            long end) {
        plan.patches.add(new Patch(start, voidOf(end - start)));
        addRoom(rooms, start, end);
    }

    /** Adds room, joined to any it touches. */
    private static void addRoom(@NonNull List<Room> rooms, long start, long end) {
        Room added = new Room(start, end);
        Iterator<Room> iterator = rooms.iterator();
        while (iterator.hasNext()) {
            Room room = iterator.next();
            if (room.end == added.start || room.start == added.end
                    || (room.start < added.end && added.start < room.end)) {
                added.start = Math.min(added.start, room.start);
                added.end = Math.max(added.end, room.end);
                iterator.remove();
            }
        }
        rooms.add(added);
    }

    /** Takes room away. */
    private static void removeRoom(@NonNull List<Room> rooms, long start, long end) {
        List<Room> kept = new ArrayList<>();
        for (Room room : rooms) {
            if (room.end <= start || room.start >= end) {
                kept.add(room);
                continue;
            }
            if (room.start < start) {
                kept.add(new Room(room.start, start));
            }
            if (room.end > end) {
                kept.add(new Room(end, room.end));
            }
        }
        rooms.clear();
        rooms.addAll(kept);
    }

    /** A Void element of a total size of at least two bytes, its data cleared. */
    @NonNull
    @VisibleForTesting
    static byte[] voidOf(long total) {
        int sizeLength = 1;
        while (sizeLength < 8 && total - 1 - sizeLength >= (1L << (7 * sizeLength)) - 1) {
            sizeLength++;
        }
        long data = total - 1 - sizeLength;
        byte[] bytes = new byte[(int) total];
        bytes[0] = (byte) ID_VOID;
        System.arraycopy(vint(data, sizeLength), 0, bytes, 1, sizeLength);
        return bytes;
    }

    /** The SeekHead, as entries that can be moved, added and taken out. */
    private static final class SeekHead {
        /** Each entry's position by the ID it finds, in order. */
        final Map<Integer, Long> entries = new LinkedHashMap<>();

        /** Whether it had a CRC-32 element, which it keeps. */
        boolean crc;

        /** Whether an entry has changed. */
        boolean changed;

        @NonNull
        static SeekHead parse(@NonNull byte[] element) {
            SeekHead seekHead = new SeekHead();
            MatroskaContainer.Header header = MatroskaContainer.header(element, 0,
                    element.length);
            if (header == null) {
                return seekHead;
            }
            for (MatroskaContainer.Header child : MatroskaContainer.children(element, header)) {
                if (child.id == ID_CRC32) {
                    seekHead.crc = true;
                } else if (child.id == ID_SEEK) {
                    int id = -1;
                    long position = -1;
                    for (MatroskaContainer.Header field
                            : MatroskaContainer.children(element, child)) {
                        if (field.id == ID_SEEK_ID && field.size <= 4) {
                            id = (int) MatroskaContainer.unsigned(element, field);
                        } else if (field.id == ID_SEEK_POSITION) {
                            position = MatroskaContainer.unsigned(element, field);
                        }
                    }
                    if (id != -1 && position >= 0 && !seekHead.entries.containsKey(id)) {
                        seekHead.entries.put(id, position);
                    }
                }
            }
            return seekHead;
        }

        /** Points an entry the SeekHead has to a new position. */
        void move(int id, long position) {
            if (entries.containsKey(id)) {
                put(id, position);
            }
        }

        /** Points an entry to a position, adding it if it is new. */
        void put(int id, long position) {
            Long old = entries.put(id, position);
            changed |= old == null || old != position;
        }

        void remove(int id) {
            changed |= entries.remove(id) != null;
        }

        @NonNull
        byte[] toBytes() {
            ByteArrayOutputStream seeks = new ByteArrayOutputStream();
            for (Map.Entry<Integer, Long> entry : entries.entrySet()) {
                byte[] seek = element(ID_SEEK, element(ID_SEEK_ID, idBytes(entry.getKey())),
                        element(ID_SEEK_POSITION, uint(entry.getValue())));
                seeks.write(seek, 0, seek.length);
            }
            byte[] data = seeks.toByteArray();
            if (crc) {
                CRC32 checksum = new CRC32();
                checksum.update(data);
                byte[] value = new byte[4];
                Bytes.put32le(value, 0, checksum.getValue());
                data = Bytes.concat(element(ID_CRC32, value), data);
            }
            return element(ID_SEEK_HEAD, data);
        }
    }

    // ---------- Whole ----------

    /**
     * Writes the file again, for a segment nothing finds by position: the new elements go
     * where the old ones were, or ahead of the first cluster, with some room after them.
     */
    @WorkerThread
    private static void rewrite(@NonNull File file, @NonNull Layout layout,
            @NonNull Map<Integer, byte[]> replacements) throws IOException {
        try (ByteSource source = ByteSource.of(file)) {
            MediaFiles.replace(file, out -> {
                ByteArrayOutputStream front = new ByteArrayOutputStream();
                Map<Integer, byte[]> left = new LinkedHashMap<>(replacements);
                long at = layout.data;
                for (Element element : layout.elements) {
                    if (element.start >= layout.firstCluster) {
                        break;
                    }
                    byte[] replacement = left.remove(element.id);
                    if (replacement != null) {
                        front.write(replacement, 0, replacement.length);
                    } else if (!replacements.containsKey(element.id)) {
                        front.write(source.bytes(element.start, element.end - element.start));
                    }
                    at = element.end;
                }
                for (byte[] added : left.values()) {
                    front.write(added, 0, added.length);
                }
                byte[] padding = voidOf(PADDING);
                front.write(padding, 0, padding.length);
                long tail = layout.end - at;
                MediaFiles.copy(source, 0, layout.sizeAt, out);
                if (layout.unknownSize) {
                    MediaFiles.copy(source, layout.sizeAt, layout.data, out);
                } else {
                    long size = front.size() + tail;
                    int sizeLength = Math.max(layout.sizeLength, vintLength(size));
                    out.write(vint(size, sizeLength));
                }
                out.write(front.toByteArray());
                // Later elements of these IDs, after the clusters, are left out too.
                long copied = at;
                for (Element element : layout.elements) {
                    if (element.start >= at && replacements.containsKey(element.id)) {
                        MediaFiles.copy(source, copied, element.start, out);
                        out.write(voidOf(element.end - element.start));
                        copied = element.end;
                    }
                }
                MediaFiles.copy(source, copied, source.length(), out);
            });
        }
    }

    // ---------- EBML ----------

    /** An element of an ID holding data. */
    @NonNull
    static byte[] element(int id, @NonNull byte[]... data) {
        byte[] body = Bytes.concat(data);
        return Bytes.concat(idBytes(id), vint(body.length, vintLength(body.length)), body);
    }

    /** An element holding text. */
    @NonNull
    static byte[] text(int id, @NonNull String value) {
        return element(id, value.getBytes(Bytes.UTF_8));
    }

    /** An element holding an unsigned integer. */
    @NonNull
    static byte[] unsigned(int id, long value) {
        return element(id, uint(value));
    }

    /** An unsigned integer in as few bytes as hold it, at least one. */
    @NonNull
    private static byte[] uint(long value) {
        int length = 1;
        while (length < 8 && (value >>> (8 * length)) != 0) {
            length++;
        }
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) {
            bytes[length - 1 - i] = (byte) (value >>> (8 * i));
        }
        return bytes;
    }

    /** An ID's bytes, with its marker bits, in as many bytes as it takes. */
    @NonNull
    private static byte[] idBytes(int id) {
        int length = idLength(id);
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) {
            bytes[length - 1 - i] = (byte) (id >>> (8 * i));
        }
        return bytes;
    }

    private static int idLength(int id) {
        return (id & 0xFF000000) != 0 ? 4 : (id & 0xFF0000) != 0 ? 3 : (id & 0xFF00) != 0 ? 2
                : 1;
    }

    /** The fewest bytes a size takes, never all ones, which means a size not known. */
    static int vintLength(long value) {
        int length = 1;
        while (length < 8 && value >= (1L << (7 * length)) - 1) {
            length++;
        }
        return length;
    }

    /** A size in a number of bytes, with its marker bit. */
    @NonNull
    static byte[] vint(long value, int length) {
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) {
            bytes[length - 1 - i] = (byte) (value >>> (8 * i));
        }
        bytes[0] |= (byte) (0x80 >>> (length - 1));
        return bytes;
    }
}
