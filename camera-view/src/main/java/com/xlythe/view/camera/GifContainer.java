package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.util.ArrayList;
import java.util.List;

/**
 * A GIF: the description in its comment extensions, and XMP in the application extension
 * Adobe's specification gives it, which holds the packet's bytes as they are and ends with a
 * "magic trailer" that walks any GIF reader past them. It also says how many frames it shows in
 * turn.
 *
 * <p>Writing copies every block as it is but the old comments and packet, and puts the new
 * ones just ahead of the first frame, where readers that stop at the frames, as Pillow does,
 * still find them; the frames and their timing never change. A GIF87a becomes a GIF89a, the
 * version extensions arrived in.</p>
 */
final class GifContainer extends MediaContainer {
    /** The block that starts an image. */
    private static final int IMAGE = 0x2C;

    /** The block that starts an extension. */
    private static final int EXTENSION = 0x21;

    /** The block that ends the file. */
    private static final int TRAILER = 0x3B;

    /** The label of a graphic control extension, which goes with the frame after it. */
    private static final int GRAPHIC_CONTROL = 0xF9;

    /** The label of a plain text extension, a frame of text. */
    private static final int PLAIN_TEXT = 0x01;

    /** The label of a comment extension. */
    private static final int COMMENT = 0xFE;

    /** The label of an application extension. */
    private static final int APPLICATION = 0xFF;

    /** The application identifier and authentication code of the XMP extension. */
    private static final String XMP_APPLICATION = "XMP DataXMP";

    /** The most a sub-block holds. */
    private static final int MAX_SUB_BLOCK = 255;

    /** How many frames the file holds. */
    private final int mFrames;

    /** Whether the file can be written: it was opened to write, and its blocks all read. */
    private final boolean mWritable;

    /** The comments' text, joined by line breaks, as read or as changed since, or null. */
    @Nullable
    private String mComment;

    /** The packet, as read or as changed. */
    @NonNull
    private final Xmp mXmp;

    /** The extensions a save leaves out, each a start and an end, in order. */
    @NonNull
    private final List<long[]> mOldMetadata;

    /** Where the trailer is. */
    private final long mTrailer;

    /**
     * Where the first frame starts, with the graphic control extension that goes with it, or
     * the trailer when there is none.
     */
    private final long mFirstFrame;

    private GifContainer(@NonNull Structure structure, boolean writable) {
        mFrames = structure.frames;
        mWritable = writable && structure.trailer >= 0;
        mComment = structure.comment;
        mXmp = structure.xmp == null ? Xmp.empty() : structure.xmp;
        mOldMetadata = structure.metadata;
        mTrailer = structure.trailer;
        mFirstFrame = structure.firstFrame >= 0 ? structure.firstFrame : structure.trailer;
    }

    /** Reads a GIF's structure, its frames, comments and packet. */
    @WorkerThread
    @NonNull
    static GifContainer read(@NonNull ByteSource source, boolean writable) throws IOException {
        return new GifContainer(new Structure(source), writable);
    }

    /** How many images a GIF holds, counted until its trailer or the first block it cannot read. */
    @VisibleForTesting
    @WorkerThread
    static int frames(@NonNull ByteSource source) throws IOException {
        return new Structure(source).frames;
    }

    /** One walk over a GIF's blocks. */
    private static final class Structure {
        /** How many images were found. */
        int frames;

        /** Every comment's text, joined by line breaks, or null. */
        @Nullable
        String comment;

        /** The first XMP packet, or null. */
        @Nullable
        Xmp xmp;

        /** The comment and XMP extensions, each a start and an end. */
        @NonNull
        final List<long[]> metadata = new ArrayList<>();

        /** Where the trailer is, or -1 if a block could not be read before one was found. */
        long trailer = -1;

        /**
         * Where the first frame starts, with any graphic control extension ahead of it, or -1
         * if there is none.
         */
        long firstFrame = -1;

        @WorkerThread
        Structure(@NonNull ByteSource source) throws IOException {
            byte[] screen = source.bytesUpTo(0, 13);
            if (screen.length < 13) {
                return;
            }
            long at = 13;
            int flags = Bytes.u8(screen, 10);
            if ((flags & 0x80) != 0) {
                at += 3L << ((flags & 0x07) + 1);
            }
            long length = source.length();
            StringBuilder comments = null;
            while (at >= 0 && at < length) {
                int block = Bytes.u8(source.bytesUpTo(at, 1), 0);
                if (block == IMAGE) {
                    byte[] descriptor = source.bytesUpTo(at, 10);
                    if (descriptor.length < 10) {
                        break;
                    }
                    if (firstFrame < 0) {
                        firstFrame = at;
                    }
                    frames++;
                    at += 10;
                    int local = Bytes.u8(descriptor, 9);
                    if ((local & 0x80) != 0) {
                        at += 3L << ((local & 0x07) + 1);
                    }
                    // The LZW code size, then the data's sub-blocks.
                    at = skipSubBlocks(source, at + 1);
                } else if (block == EXTENSION) {
                    byte[] head = source.bytesUpTo(at, 14);
                    int label = head.length > 1 ? Bytes.u8(head, 1) : -1;
                    long end = skipSubBlocks(source, at + 2);
                    if (end < 0) {
                        break;
                    }
                    if ((label == GRAPHIC_CONTROL || label == PLAIN_TEXT) && firstFrame < 0) {
                        firstFrame = at;
                    }
                    if (label == COMMENT) {
                        String text = text(subBlocks(source, at + 2, end));
                        comments = comments == null ? new StringBuilder(text)
                                : comments.append('\n').append(text);
                        metadata.add(new long[] {at, end});
                    } else if (label == APPLICATION && head.length == 14 && head[2] == 11
                            && Bytes.startsWith(head, 3, XMP_APPLICATION)) {
                        if (xmp == null) {
                            xmp = Xmp.parse(packet(source.bytes(at + 14, end - at - 14)));
                        }
                        metadata.add(new long[] {at, end});
                    }
                    at = end;
                } else {
                    if (block == TRAILER) {
                        trailer = at;
                    }
                    // Otherwise something no reader understands, which leaves the file unwritten.
                    break;
                }
            }
            comment = comments == null || comments.toString().trim().isEmpty() ? null
                    : comments.toString();
        }
    }

    /** Where a run of sub-blocks ends, or -1 if it runs past the file. */
    private static long skipSubBlocks(@NonNull ByteSource source, long at) throws IOException {
        long length = source.length();
        while (at < length) {
            int size = Bytes.u8(source.bytesUpTo(at, 1), 0);
            at += 1 + size;
            if (size == 0) {
                return at;
            }
        }
        return -1;
    }

    /** The data of the sub-blocks between two places, joined. */
    @NonNull
    private static byte[] subBlocks(@NonNull ByteSource source, long at, long end)
            throws IOException {
        byte[] bytes = source.bytes(at, end - at);
        ByteArrayOutputStream out = new ByteArrayOutputStream(bytes.length);
        int i = 0;
        while (i < bytes.length) {
            int size = Bytes.u8(bytes, i);
            out.write(bytes, i + 1, Math.min(size, bytes.length - i - 1));
            i += 1 + size;
        }
        return out.toByteArray();
    }

    /** A comment's text: UTF-8 where it is, as some writers use, and Latin-1 otherwise. */
    @NonNull
    private static String text(@NonNull byte[] bytes) {
        try {
            return Bytes.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException notUtf8) {
            return new String(bytes, Bytes.LATIN_1);
        }
    }

    /**
     * The packet in an XMP extension's data: everything before the magic trailer, or, in one
     * written without it, everything up to the packet's end.
     */
    @NonNull
    private static byte[] packet(@NonNull byte[] data) {
        byte[] trailer = magicTrailer();
        int end = Bytes.indexOf(data, new byte[] {trailer[0], trailer[1], trailer[2], trailer[3]},
                0);
        if (end < 0) {
            int close = Bytes.lastIndexOf(data, "?>".getBytes(Bytes.LATIN_1));
            end = close < 0 ? data.length : close + 2;
        }
        byte[] packet = new byte[end];
        System.arraycopy(data, 0, packet, 0, end);
        return packet;
    }

    /**
     * Adobe's 257 bytes after a packet: 0x01, then every value from 0xFF down to 0x00. A reader
     * that takes the packet's bytes for sub-block sizes lands somewhere in them, and from
     * anywhere in them skips to the final 0x00, which ends the extension.
     */
    @VisibleForTesting
    @NonNull
    static byte[] magicTrailer() {
        byte[] trailer = new byte[257];
        trailer[0] = 1;
        for (int i = 1; i < trailer.length; i++) {
            trailer[i] = (byte) (256 - i);
        }
        return trailer;
    }

    @Override
    int format() {
        return MediaTags.FORMAT_GIF;
    }

    @Override
    int kind() {
        return MediaTags.KIND_IMAGE;
    }

    @Override
    boolean animated() {
        return mFrames > 1;
    }

    @Override
    boolean keeps(@Field int field) {
        return mWritable && field == DESCRIPTION;
    }

    @Override
    boolean hasNativeHome(@Field int field) {
        return field == DESCRIPTION;
    }

    @Nullable
    @Override
    String text(@Field int field) {
        return field == DESCRIPTION ? mComment : null;
    }

    /**
     * {@inheritDoc}
     *
     * <p>A comment holds 7-bit ASCII, as GIF89a defines it, so other text is refused.</p>
     */
    @Override
    boolean setText(@Field int field, @Nullable String value) {
        if (field != DESCRIPTION) {
            return false;
        }
        boolean ascii = true;
        if (value != null) {
            for (int i = 0; i < value.length() && ascii; i++) {
                char c = value.charAt(i);
                ascii = c < 0x7F && (c >= 0x20 || c == '\n' || c == '\r' || c == '\t');
            }
        }
        mComment = ascii ? value : null;
        markDirty();
        return ascii;
    }

    @NonNull
    @Override
    Xmp xmp() {
        return mXmp;
    }

    @Override
    int maxXmpBytes() {
        return mWritable ? Integer.MAX_VALUE : NO_XMP;
    }

    @Override
    void save(@NonNull File file) throws IOException {
        if (!mWritable) {
            throw new IOException("This GIF cannot be written");
        }
        byte[] metadata = metadata();
        try (ByteSource source = ByteSource.of(file)) {
            MediaFiles.replace(file, out -> {
                byte[] header = source.bytes(0, 6);
                if (metadata.length > 0 && Bytes.startsWith(header, 0, "GIF87a")) {
                    header = "GIF89a".getBytes(Bytes.LATIN_1);
                }
                out.write(header);
                long at = 6;
                boolean written = false;
                for (long[] old : mOldMetadata) {
                    if (!written && mFirstFrame <= old[0]) {
                        MediaFiles.copy(source, at, mFirstFrame, out);
                        out.write(metadata);
                        at = mFirstFrame;
                        written = true;
                    }
                    MediaFiles.copy(source, at, old[0], out);
                    at = old[1];
                }
                if (!written) {
                    MediaFiles.copy(source, at, mFirstFrame, out);
                    out.write(metadata);
                    at = mFirstFrame;
                }
                MediaFiles.copy(source, at, source.length(), out);
            });
        }
        saved();
    }

    /** The comment and XMP extensions to write, either of them left out when empty. */
    @NonNull
    private byte[] metadata() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (mComment != null) {
            out.write(EXTENSION);
            out.write(COMMENT);
            byte[] text = mComment.getBytes(Bytes.LATIN_1);
            for (int at = 0; at < text.length; at += MAX_SUB_BLOCK) {
                int size = Math.min(MAX_SUB_BLOCK, text.length - at);
                out.write(size);
                out.write(text, at, size);
            }
            out.write(0);
        }
        if (!mXmp.isEmpty()) {
            out.write(EXTENSION);
            out.write(APPLICATION);
            out.write(11);
            byte[] identifier = XMP_APPLICATION.getBytes(Bytes.LATIN_1);
            out.write(identifier, 0, identifier.length);
            byte[] packet = mXmp.toBytes();
            out.write(packet, 0, packet.length);
            byte[] trailer = magicTrailer();
            out.write(trailer, 0, trailer.length);
            out.write(0);
        }
        return out.toByteArray();
    }
}
