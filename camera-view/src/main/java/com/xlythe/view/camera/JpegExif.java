package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/** Positions in the primary JPEG, before or after ExifInterface rewrites its metadata. */
final class JpegExif {
    private final long length;
    @Nullable private JpegContainer.Segment exif;
    @Nullable private JpegContainer.Segment mpf;

    JpegExif(@NonNull ByteSource source) throws IOException {
        length = source.length();
        JpegContainer.scan(source, 0, segment -> {
            if (exif == null && segment.is(JpegContainer.APP1, JpegContainer.EXIF_IDENTIFIER)) {
                exif = segment;
            }
            if (mpf == null && segment.is(JpegContainer.APP2, JpegContainer.MPF_IDENTIFIER)) {
                mpf = segment;
            }
            return exif == null || mpf == null;
        });
    }

    /** Supply just the Exif APP1 in a minimal JPEG to the byte-array helpers. */
    @NonNull
    byte[] block(@NonNull ByteSource source) throws IOException {
        if (exif == null) {
            return new byte[] {(byte) 0xFF, (byte) JpegContainer.SOI};
        }
        byte[] jpeg = new byte[2 + 4 + exif.length + 2];
        jpeg[0] = (byte) 0xFF;
        jpeg[1] = (byte) JpegContainer.SOI;
        source.readFully(exif.offset, jpeg, 2, 4 + exif.length);
        jpeg[jpeg.length - 2] = (byte) 0xFF;
        jpeg[jpeg.length - 1] = (byte) JpegContainer.EOI;
        return jpeg;
    }

    /**
     * Replace APP1 and fix the MP index for both stages of the save together. Equal-length
     * changes touch only metadata. Otherwise stream the unchanged ranges to a sibling file.
     */
    void write(@NonNull File file, @NonNull ByteSource source, @NonNull JpegExif before,
            @Nullable byte[] block) throws IOException {
        // Strip the synthetic SOI and EOI. The replacement includes the marker and length.
        int delta = block == null || exif == null ? 0 : block.length - 4 - (4 + exif.length);
        byte[] index = shiftedIndex(source, before, delta);
        if (delta == 0) {
            if (block == null && index == null) {
                return;
            }
            try (RandomAccessFile out = new RandomAccessFile(file, "rw")) {
                if (block != null && exif != null) {
                    out.seek(exif.offset);
                    out.write(block, 2, block.length - 4);
                }
                if (index != null) {
                    out.seek(mpf.payload());
                    out.write(index);
                }
            }
            return;
        }
        MediaFiles.replace(file, out -> {
            long at = 0;
            if (index != null && mpf.offset < exif.offset) {
                MediaFiles.copy(source, at, mpf.payload(), out);
                out.write(index);
                at = mpf.end();
            }
            MediaFiles.copy(source, at, exif.offset, out);
            out.write(block, 2, block.length - 4);
            at = exif.end();
            if (index != null && mpf.offset > exif.offset) {
                MediaFiles.copy(source, at, mpf.payload(), out);
                out.write(index);
                at = mpf.end();
            }
            MediaFiles.copy(source, at, length, out);
        });
    }

    @Nullable
    private byte[] shiftedIndex(ByteSource source, JpegExif before, int delta) throws IOException {
        if (mpf != null && before.mpf != null) {
            long moved = mpf.offset - before.mpf.offset;
            if (exif != null && exif.offset < mpf.offset) {
                moved += delta;
            }
            byte[] payload = source.bytes(mpf.payload(), mpf.length);
            if (JpegContainer.shiftMpf(payload, length - before.length + delta, moved)) {
                return payload;
            }
        }
        return null;
    }
}
