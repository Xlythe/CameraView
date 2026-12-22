package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;

/**
 * Writes the thumbnail Exif keeps in IFD1, which camera2 and CameraX leave out and androidx's
 * ExifInterface cannot write.
 *
 * <p>IFD1 and the thumbnail are appended to the end of the APP1 segment and IFD0's next-directory
 * pointer is aimed at them, so no existing offset moves. A thumbnail that would take the segment
 * past its 64KB limit is refused rather than truncated.</p>
 */
final class ExifThumbnail {
    private static final int TAG_COMPRESSION = 0x0103;
    private static final int TAG_ORIENTATION = 0x0112;
    private static final int TAG_X_RESOLUTION = 0x011A;
    private static final int TAG_Y_RESOLUTION = 0x011B;
    private static final int TAG_RESOLUTION_UNIT = 0x0128;
    private static final int TAG_JPEG_INTERCHANGE_FORMAT = 0x0201;
    private static final int TAG_JPEG_INTERCHANGE_FORMAT_LENGTH = 0x0202;

    private static final int TYPE_SHORT = 3;
    private static final int TYPE_LONG = 4;
    private static final int TYPE_RATIONAL = 5;

    private static final int COMPRESSION_JPEG = 6;
    private static final int RESOLUTION_UNIT_INCHES = 2;
    private static final int ENTRY_BYTES = 12;

    /** Directory, next pointer and the two resolution rationals, before any thumbnail. */
    @VisibleForTesting static final int DIRECTORY_OVERHEAD = 2 + 7 * ENTRY_BYTES + 4 + 16;

    private ExifThumbnail() {}

    /**
     * How many bytes a thumbnail may occupy in this file, or -1 if it can take none. Worth asking
     * before encoding one, since a maker note can leave little room.
     */
    static int roomForThumbnail(@NonNull byte[] jpeg) {
        ExifSegment.Segment segment = ExifSegment.find(jpeg);
        if (segment == null) {
            return -1;
        }
        int pointerOffset = nextIfdPointerOffset(jpeg, segment);
        if (pointerOffset < 0) {
            return -1;
        }
        int room = segment.room();
        if (ExifSegment.u32(jpeg, pointerOffset, segment.littleEndian) == 0) {
            room -= DIRECTORY_OVERHEAD;
        } else if (!vacant(jpeg, segment, pointerOffset)) {
            return -1;
        }
        return room > 0 ? room : -1;
    }

    /**
     * The thumbnail IFD1 names, as the JPEG it is.
     *
     * @return a copy of its bytes, or null when the file has none
     */
    @Nullable
    static byte[] thumbnailBytes(@NonNull byte[] jpeg) {
        ExifSegment.Segment segment = ExifSegment.find(jpeg);
        Existing existing = segment == null ? null : findExistingThumbnail(jpeg, segment);
        if (existing == null) {
            return null;
        }
        int start = segment.tiffOffset + existing.offset;
        return Arrays.copyOfRange(jpeg, start, start + existing.length);
    }

    /** Reclaim a trailing thumbnail. Keep foreign IFD1 fields and links for reattachment. */
    @Nullable
    static byte[] detach(@NonNull byte[] jpeg) {
        ExifSegment.Segment segment = ExifSegment.find(jpeg);
        if (segment == null) {
            return null;
        }
        Existing existing = findExistingThumbnail(jpeg, segment);
        if (existing == null) {
            return null;
        }
        int pointer = nextIfdPointerOffset(jpeg, segment);
        int ifd = ExifSegment.directory(jpeg, segment, pointer);
        int next = ExifSegment.nextPointerOffset(jpeg, segment, ifd);
        int start = segment.tiffOffset + existing.offset;
        if (start + existing.length != segment.end() || start < pointer + 4 || start < next + 4) {
            return null;
        }
        // Only discard the directory and rationals if they exactly match our own layout.
        if (ifd >= pointer + 4 && start - ifd == DIRECTORY_OVERHEAD
                && isGeneratedDirectory(jpeg, segment, ifd, next)) {
            byte[] out = ExifSegment.resize(jpeg, segment, ifd);
            ExifSegment.putU32(out, pointer, 0, segment.littleEndian);
            return out;
        }
        byte[] out = ExifSegment.resize(jpeg, segment, start);
        setRange(out, segment, ifd, 0, 0);
        return out;
    }

    private static boolean isGeneratedDirectory(byte[] jpeg, ExifSegment.Segment segment,
            int ifd, int next) {
        int[] tags = {TAG_COMPRESSION, TAG_ORIENTATION, TAG_X_RESOLUTION, TAG_Y_RESOLUTION,
                TAG_RESOLUTION_UNIT, TAG_JPEG_INTERCHANGE_FORMAT, TAG_JPEG_INTERCHANGE_FORMAT_LENGTH};
        boolean little = segment.littleEndian;
        if (next != ifd + 2 + tags.length * ENTRY_BYTES || ExifSegment.u32(jpeg, next, little) != 0) {
            return false;
        }
        for (int i = 0; i < tags.length; i++) {
            int at = ifd + 2 + i * ENTRY_BYTES;
            if (ExifSegment.u16(jpeg, at, little) != tags[i]) {
                return false;
            }
        }
        return ExifSegment.u32(jpeg, ifd + 2 + 2 * ENTRY_BYTES + 8, little)
                == next + 4 - segment.tiffOffset
                && ExifSegment.u32(jpeg, ifd + 2 + 3 * ENTRY_BYTES + 8, little)
                == next + 12 - segment.tiffOffset;
    }

    private static boolean vacant(byte[] jpeg, ExifSegment.Segment segment, int pointer) {
        int ifd = ExifSegment.directory(jpeg, segment, pointer);
        int offset = ExifSegment.findEntry(jpeg, segment, ifd, TAG_JPEG_INTERCHANGE_FORMAT);
        int size = ExifSegment.findEntry(jpeg, segment, ifd, TAG_JPEG_INTERCHANGE_FORMAT_LENGTH);
        return offset >= 0 && size >= 0
                && ExifSegment.u32(jpeg, offset + 8, segment.littleEndian) == 0
                && ExifSegment.u32(jpeg, size + 8, segment.littleEndian) == 0;
    }

    private static void setRange(byte[] jpeg, ExifSegment.Segment segment, int ifd,
            int start, int length) {
        int offset = ExifSegment.findEntry(jpeg, segment, ifd, TAG_JPEG_INTERCHANGE_FORMAT);
        int size = ExifSegment.findEntry(jpeg, segment, ifd, TAG_JPEG_INTERCHANGE_FORMAT_LENGTH);
        ExifSegment.putU32(jpeg, offset + 8, start, segment.littleEndian);
        ExifSegment.putU32(jpeg, size + 8, length, segment.littleEndian);
    }

    /**
     * Where IFD0's "next directory" pointer lives, which is the field IFD1 hangs from.
     *
     * @return the absolute offset of the four-byte pointer, or -1 if the directory is malformed
     */
    @VisibleForTesting
    static int nextIfdPointerOffset(@NonNull byte[] jpeg, @NonNull ExifSegment.Segment segment) {
        return ExifSegment.nextPointerOffset(jpeg, segment, ExifSegment.ifd0(jpeg, segment));
    }

    /**
     * A thumbnail already in the file, and whether anything says what it is. Some pipelines
     * rewrite IFD1 without its Compression tag, as a Pixel 7 Pro does, leaving a thumbnail no
     * reader recognises.
     */
    @VisibleForTesting
    static final class Existing {
        final int offset;
        final int length;
        final boolean declared;

        Existing(int offset, int length, boolean declared) {
            this.offset = offset;
            this.length = length;
            this.declared = declared;
        }
    }

    /**
     * Finds a thumbnail that IFD1 already points at.
     *
     * @return what is there, or null when no second directory exists or it names no thumbnail
     */
    @Nullable
    @VisibleForTesting
    static Existing findExistingThumbnail(
            @NonNull byte[] jpeg, @NonNull ExifSegment.Segment segment) {
        int pointerOffset = nextIfdPointerOffset(jpeg, segment);
        if (pointerOffset < 0) {
            return null;
        }
        int ifd1 = ExifSegment.directory(jpeg, segment, pointerOffset);
        if (ExifSegment.nextPointerOffset(jpeg, segment, ifd1) < 0) {
            return null;
        }
        int count = ExifSegment.entryCount(jpeg, segment, ifd1);
        int offset = 0;
        int length = 0;
        boolean declared = false;
        for (int i = 0; i < count; i++) {
            int entry = ifd1 + 2 + i * ENTRY_BYTES;
            int tag = ExifSegment.u16(jpeg, entry, segment.littleEndian);
            if (tag == TAG_JPEG_INTERCHANGE_FORMAT) {
                offset = (int) ExifSegment.u32(jpeg, entry + 8, segment.littleEndian);
            } else if (tag == TAG_JPEG_INTERCHANGE_FORMAT_LENGTH) {
                length = (int) ExifSegment.u32(jpeg, entry + 8, segment.littleEndian);
            } else if (tag == TAG_COMPRESSION) {
                declared = ExifSegment.u16(jpeg, entry + 8, segment.littleEndian)
                        == COMPRESSION_JPEG;
            }
        }
        if (offset <= 0 || length <= 0
                || (long) segment.tiffOffset + offset + length > segment.end()) {
            return null;
        }
        return new Existing(offset, length, declared);
    }

    /** Whether IFD1 names a thumbnail in this file, declared or not. */
    static boolean hasThumbnail(@NonNull byte[] jpeg) {
        ExifSegment.Segment segment = ExifSegment.find(jpeg);
        return segment != null && findExistingThumbnail(jpeg, segment) != null;
    }

    /** Repair an existing IFD1 without losing its other entries or moving the image bytes. */
    @Nullable
    static byte[] declareExistingThumbnail(@NonNull byte[] jpeg, int orientation) {
        ExifSegment.Segment segment = ExifSegment.find(jpeg);
        if (segment == null) {
            return null;
        }
        Existing existing = findExistingThumbnail(jpeg, segment);
        if (existing == null || existing.declared) {
            return null;
        }
        Map<Integer, ExifTags.Value> fields = new TreeMap<>();
        fields.put(TAG_COMPRESSION,
                new ExifTags.Value(TYPE_SHORT, 1, new byte[] {0, COMPRESSION_JPEG}));
        fields.put(TAG_ORIENTATION,
                new ExifTags.Value(TYPE_SHORT, 1, new byte[] {0, (byte) orientation}));
        return ExifTags.writeDirectory(jpeg, segment, nextIfdPointerOffset(jpeg, segment), fields);
    }

    /**
     * Returns the JPEG with the given thumbnail attached, or null when it cannot be: it is not a
     * JPEG, has no Exif, already has a thumbnail, or has no room for one.
     *
     * @param jpeg the JPEG containing the Exif block
     * @param thumbnail a complete JPEG, small enough to leave the segment under its limit
     * @param orientation the Exif orientation the thumbnail shares with the full image
     */
    @Nullable
    static byte[] attach(@NonNull byte[] jpeg, @NonNull byte[] thumbnail, int orientation) {
        ExifSegment.Segment segment = ExifSegment.find(jpeg);
        if (segment == null) {
            return null;
        }
        int pointerOffset = nextIfdPointerOffset(jpeg, segment);
        if (pointerOffset < 0 || thumbnail.length == 0 || thumbnail.length > segment.room()) {
            return null;
        }
        if (ExifSegment.u32(jpeg, pointerOffset, segment.littleEndian) != 0) {
            if (!vacant(jpeg, segment, pointerOffset)) {
                return null;
            }
            int ifd = ExifSegment.directory(jpeg, segment, pointerOffset);
            byte[] out = ExifSegment.resize(jpeg, segment, segment.end() + thumbnail.length);
            setRange(out, segment, ifd, segment.end() - segment.tiffOffset, thumbnail.length);
            System.arraycopy(thumbnail, 0, out, segment.end(), thumbnail.length);
            byte[] repaired = declareExistingThumbnail(out, orientation);
            return repaired == null ? out : repaired;
        }

        // Compression, JPEGInterchangeFormat and its length are required, and ImageWidth and
        // ImageLength are forbidden for a compressed thumbnail (CIPA DC-008 Table 21).
        int entries = 7;
        // Each rational is eight bytes held outside the entry, since only four fit inside one.
        int directoryBytes = 2 + entries * ENTRY_BYTES + 4;
        int rationalBytes = 16;
        int insertAt = segment.end();
        byte[] out = ExifSegment.resize(jpeg, segment, insertAt + DIRECTORY_OVERHEAD + thumbnail.length);
        if (out == null) {
            return null;
        }

        boolean little = segment.littleEndian;
        int ifd1 = insertAt - segment.tiffOffset;
        int rationals = ifd1 + directoryBytes;
        int thumbAt = rationals + rationalBytes;

        int at = insertAt;
        ExifSegment.putU16(out, at, entries, little);
        at += 2;
        at = putEntry(out, at, TAG_COMPRESSION, TYPE_SHORT, 1, COMPRESSION_JPEG, little);
        at = putEntry(out, at, TAG_ORIENTATION, TYPE_SHORT, 1, orientation, little);
        at = putEntry(out, at, TAG_X_RESOLUTION, TYPE_RATIONAL, 1, rationals, little);
        at = putEntry(out, at, TAG_Y_RESOLUTION, TYPE_RATIONAL, 1, rationals + 8, little);
        at = putEntry(out, at, TAG_RESOLUTION_UNIT, TYPE_SHORT, 1, RESOLUTION_UNIT_INCHES, little);
        at = putEntry(out, at, TAG_JPEG_INTERCHANGE_FORMAT, TYPE_LONG, 1, thumbAt, little);
        at = putEntry(out, at, TAG_JPEG_INTERCHANGE_FORMAT_LENGTH, TYPE_LONG, 1,
                thumbnail.length, little);
        // IFD1 is the last directory, so its own next pointer is zero.
        ExifSegment.putU32(out, at, 0, little);

        int rationalAt = segment.tiffOffset + rationals;
        ExifSegment.putU32(out, rationalAt, 72, little);
        ExifSegment.putU32(out, rationalAt + 4, 1, little);
        ExifSegment.putU32(out, rationalAt + 8, 72, little);
        ExifSegment.putU32(out, rationalAt + 12, 1, little);

        System.arraycopy(thumbnail, 0, out, segment.tiffOffset + thumbAt, thumbnail.length);
        ExifSegment.putU32(out, pointerOffset, ifd1, little);
        return out;
    }

    /**
     * Writes one 12-byte directory entry. Every value here is a SHORT, a LONG or an offset, so it
     * fits the four-byte field, a SHORT in its first two bytes.
     */
    private static int putEntry(@NonNull byte[] out, int at, int tag, int type, int count,
            int value, boolean little) {
        ExifSegment.putU16(out, at, tag, little);
        ExifSegment.putU16(out, at + 2, type, little);
        ExifSegment.putU32(out, at + 4, count, little);
        if (type == TYPE_SHORT) {
            ExifSegment.putU16(out, at + 8, value, little);
            ExifSegment.putU16(out, at + 10, 0, little);
        } else {
            ExifSegment.putU32(out, at + 8, value, little);
        }
        return at + ENTRY_BYTES;
    }
}
