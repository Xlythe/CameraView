package com.xlythe.view.camera.viewer;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Finds the largest JPEG a camera's raw file carries beside its sensor data, for the raws
 * Android cannot decode: Canon's CR2 and CR3, Nikon's NEF, Sony's ARW, Fujifilm's RAF, Olympus's
 * ORF and Panasonic's RW2, and a DNG on a release before Android 7.0. Most cameras embed a
 * full-size preview; some embed only a smaller one.
 *
 * <p>A DNG 1.7 may keep its previews in JPEG XL, as Apple ProRAW and Samsung Expert RAW can, in
 * strips or tiles that are each a JPEG XL codestream. Where the JPEG XL add-on is, such a preview
 * is a candidate too, if it is a rendered picture (RGB or YCbCr). A JPEG XL image in linear raw
 * form, the main image or a reduced-resolution one as Lightroom keeps beside an enhanced raw, is
 * sensor data: it is a candidate only where the add-on can develop it, and it is chosen over the
 * rendered previews only when it is larger than all of them. So is a JPEG XL CFA raw, the main
 * image as a Bayer mosaic, as Expert RAW and Lightroom keep it, where the add-on demosaics. A
 * raw's size is the part of it the DNG shows: its DefaultCrop inside its ActiveArea.</p>
 */
final class RawPreview {
    /** The charset of box and chunk names, by name, which every release has. */
    private static final Charset ASCII = Charset.forName("US-ASCII");

    /** The TIFF tag of an IFD's sub-IFDs. */
    private static final int TAG_SUB_IFDS = 0x014A;

    /** The TIFF tag of the Exif IFD. */
    private static final int TAG_EXIF_IFD = 0x8769;

    /** The TIFF tag of an IFD's compression. */
    private static final int TAG_COMPRESSION = 0x0103;

    /** The TIFF tag saying what an IFD's image is: bit 0 set for a reduced-resolution one. */
    private static final int TAG_NEW_SUBFILE_TYPE = 0x00FE;

    /** The TIFF tag of an image's width. */
    private static final int TAG_IMAGE_WIDTH = 0x0100;

    /** The TIFF tag of an image's height. */
    private static final int TAG_IMAGE_LENGTH = 0x0101;

    /** The TIFF tag of how an image's samples are read: RGB, YCbCr, CFA, linear raw. */
    private static final int TAG_PHOTOMETRIC = 0x0106;

    /** The TIFF tag of how many rows each strip holds. */
    private static final int TAG_ROWS_PER_STRIP = 0x0116;

    /** The TIFF tag of each tile's width. */
    private static final int TAG_TILE_WIDTH = 0x0142;

    /** The TIFF tag of each tile's height. */
    private static final int TAG_TILE_LENGTH = 0x0143;

    /** The TIFF tag of where each tile starts. */
    private static final int TAG_TILE_OFFSETS = 0x0144;

    /** The TIFF tag of each tile's length. */
    private static final int TAG_TILE_BYTE_COUNTS = 0x0145;

    /** DNG 1.7's compression for JPEG XL: each strip or tile is a JPEG XL codestream. */
    static final int COMPRESSION_JPEG_XL = 52546;

    /** The photometric interpretation of a rendered RGB picture. */
    private static final int PHOTOMETRIC_RGB = 2;

    /** The photometric interpretation of a rendered YCbCr picture. */
    private static final int PHOTOMETRIC_YCBCR = 6;

    /** DNG's photometric interpretation of demosaiced sensor data, which needs developing. */
    private static final int PHOTOMETRIC_LINEAR_RAW = 34892;

    /** TIFF/EP's photometric interpretation of a colour filter array, which needs demosaicing. */
    private static final int PHOTOMETRIC_CFA = 32803;

    /** The DNG tag of the sensor's unmasked pixels: top, left, bottom and right. */
    private static final int TAG_ACTIVE_AREA = 50829;

    /** The DNG tag of where the picture shown starts, across and down from the active area's. */
    private static final int TAG_DEFAULT_CROP_ORIGIN = 50719;

    /** The DNG tag of the picture shown's width and height. */
    private static final int TAG_DEFAULT_CROP_SIZE = 50720;

    /** The TIFF tag of how many samples each pixel has. */
    private static final int TAG_SAMPLES_PER_PIXEL = 0x0115;

    /** NewSubFileType's bit for a reduced-resolution version of another image. */
    private static final int SUBFILE_REDUCED = 1;

    /** The most strips or tiles a JPEG XL preview may have, against a file that lies. */
    private static final int MAX_PIECES = 4096;

    /** The TIFF tag of a single strip's offset. */
    private static final int TAG_STRIP_OFFSETS = 0x0111;

    /** The TIFF tag of a single strip's length. */
    private static final int TAG_STRIP_BYTE_COUNTS = 0x0117;

    /** The TIFF tag of an embedded JPEG's offset. */
    private static final int TAG_JPEG_OFFSET = 0x0201;

    /** The TIFF tag of an embedded JPEG's length. */
    private static final int TAG_JPEG_LENGTH = 0x0202;

    /** The Exif tag of a maker's own notes. */
    private static final int TAG_MAKER_NOTE = 0x927C;

    /** The Olympus maker note tag of its camera settings IFD. */
    private static final int TAG_OLYMPUS_CAMERA_SETTINGS = 0x2020;

    /** The Olympus camera settings tag of the preview's offset, from the maker note. */
    private static final int TAG_OLYMPUS_PREVIEW_START = 0x0101;

    /** The Olympus camera settings tag of the preview's length. */
    private static final int TAG_OLYMPUS_PREVIEW_LENGTH = 0x0102;

    /** The TIFF type of a 32-bit offset that points to an IFD. */
    private static final int TYPE_IFD = 13;

    /** The TIFF type of a 16-bit unsigned number. */
    private static final int TYPE_SHORT = 3;

    /** The TIFF type of a 32-bit unsigned number. */
    private static final int TYPE_LONG = 4;

    /** The TIFF type of an unsigned fraction. */
    private static final int TYPE_RATIONAL = 5;

    /** The TIFF type of bytes with no type. */
    private static final int TYPE_UNDEFINED = 7;

    /** The smallest blob worth looking at as an embedded JPEG. */
    private static final int MIN_JPEG = 1024;

    /** The most IFDs this walks, against loops. */
    private static final int MAX_IFDS = 64;

    /** How far into a JPEG this looks for its size. */
    private static final int MAX_HEADER = 256 * 1024;

    /** Where Fujifilm's header says its JPEG is. */
    private static final int RAF_JPEG_OFFSET = 84;

    /**
     * An embedded preview: where it is, how long, and its size if known. A JPEG is one piece; a
     * JPEG XL is the strips or tiles of its IFD, each a codestream, laid out left to right and
     * then top to bottom.
     */
    static final class Found {
        /** Where it starts in the file: its first piece, for a JPEG XL. */
        final long offset;

        /** How many bytes it is, all its pieces together for a JPEG XL. */
        final long length;

        /** Its width as shown: a raw's crop, or the whole picture; 0 if its header is unread. */
        final int width;

        /** Its height as shown, or 0. */
        final int height;

        /** The width of the image its IFD holds, which its pieces tile. */
        final int imageWidth;

        /** The height of the image its IFD holds. */
        final int imageHeight;

        /** Where the part shown starts in that image, across: a raw's crop's left, or 0. */
        final int left;

        /** Where the part shown starts in that image, down: a raw's crop's top, or 0. */
        final int top;

        /** Whether its pieces are JPEG XL codestreams rather than one JPEG. */
        final boolean jpegXl;

        /** Where each piece starts; one entry for a JPEG. */
        @NonNull
        final long[] pieceOffsets;

        /** How long each piece is. */
        @NonNull
        final long[] pieceLengths;

        /** How wide each piece is: the tile width, or the image's width for strips. */
        final int pieceWidth;

        /** How tall each piece is: the tile length, or the rows in each strip. */
        final int pieceHeight;

        /** Whether it is a linear raw, which is developed rather than decoded. */
        final boolean linearRaw;

        /** Whether it is a CFA raw, a Bayer mosaic, which is demosaiced and developed. */
        final boolean cfaRaw;

        /** Where its IFD starts, for a JPEG XL one, whose tags say how to develop it; or 0. */
        final long ifd;

        Found(long offset, long length, int width, int height) {
            this.offset = offset;
            this.length = length;
            this.width = width;
            this.height = height;
            this.imageWidth = width;
            this.imageHeight = height;
            this.left = 0;
            this.top = 0;
            this.jpegXl = false;
            this.pieceOffsets = new long[] {offset};
            this.pieceLengths = new long[] {length};
            this.pieceWidth = width;
            this.pieceHeight = height;
            this.linearRaw = false;
            this.cfaRaw = false;
            this.ifd = 0;
        }

        /** A JPEG XL preview or linear raw shown whole. */
        Found(@NonNull long[] pieceOffsets, @NonNull long[] pieceLengths, int width, int height,
                int pieceWidth, int pieceHeight, boolean linearRaw, long ifd) {
            this(pieceOffsets, pieceLengths, width, height, pieceWidth, pieceHeight, linearRaw,
                    false, ifd, new int[] {0, 0, width, height});
        }

        /**
         * A JPEG XL image of an IFD.
         *
         * @param shown the part shown: its left, top, width and height in the image
         */
        Found(@NonNull long[] pieceOffsets, @NonNull long[] pieceLengths, int imageWidth,
                int imageHeight, int pieceWidth, int pieceHeight, boolean linearRaw,
                boolean cfaRaw, long ifd, @NonNull int[] shown) {
            long total = 0;
            for (long length : pieceLengths) {
                total += length;
            }
            this.offset = pieceOffsets[0];
            this.length = total;
            this.left = shown[0];
            this.top = shown[1];
            this.width = shown[2];
            this.height = shown[3];
            this.imageWidth = imageWidth;
            this.imageHeight = imageHeight;
            this.jpegXl = true;
            this.pieceOffsets = pieceOffsets;
            this.pieceLengths = pieceLengths;
            this.pieceWidth = pieceWidth;
            this.pieceHeight = pieceHeight;
            this.linearRaw = linearRaw;
            this.cfaRaw = cfaRaw;
            this.ifd = ifd;
        }

        /** Whether it is sensor data, which is developed rather than decoded. */
        boolean isRaw() {
            return linearRaw || cfaRaw;
        }
    }

    /** The file being searched. */
    @NonNull
    private final FileChannel mChannel;

    /** Its length. */
    private final long mLength;

    /** The JPEGs found, before the largest is chosen. */
    private final List<Found> mFound = new ArrayList<>();

    /** The IFDs already walked. */
    private final Set<Long> mWalked = new HashSet<>();

    /** Whether JPEG XL previews are candidates, since something here can decode them. */
    private final boolean mJpegXl;

    /** Whether JPEG XL linear raws are candidates, since something here can develop them. */
    private final boolean mDevelopLinear;

    /** Whether JPEG XL CFA raws are candidates, since something here can develop them. */
    private final boolean mDevelopCfa;

    /** Whether a main image (NewSubFileType 0) of the file is JPEG XL compressed. */
    private boolean mJpegXlRaw;

    private RawPreview(@NonNull FileChannel channel, boolean jpegXl, boolean developLinear,
            boolean developCfa) throws IOException {
        mChannel = channel;
        mLength = channel.size();
        mJpegXl = jpegXl;
        mDevelopLinear = developLinear;
        mDevelopCfa = developCfa;
    }

    /** The largest JPEG a raw file embeds, or null if it has none or is not a raw file. */
    @WorkerThread
    @Nullable
    static Found find(@NonNull FileChannel channel) throws IOException {
        return find(channel, false);
    }

    /**
     * The largest preview a raw file embeds, or null if it has none or is not a raw file.
     *
     * @param jpegXl whether JPEG XL previews count, which they do only where the JPEG XL add-on
     *     can decode them
     */
    @WorkerThread
    @Nullable
    static Found find(@NonNull FileChannel channel, boolean jpegXl) throws IOException {
        return find(channel, jpegXl, false, false);
    }

    /**
     * The largest preview a raw file embeds, or a JPEG XL raw to develop where one is larger than
     * every rendered preview; or null if it has neither or is not a raw file.
     *
     * @param jpegXl whether JPEG XL previews count
     * @param developLinear whether JPEG XL linear raws count, which they do only where the add-on
     *     can develop them
     * @param developCfa whether JPEG XL CFA raws count, which they do only where the add-on can
     *     demosaic them
     */
    @WorkerThread
    @Nullable
    static Found find(@NonNull FileChannel channel, boolean jpegXl, boolean developLinear,
            boolean developCfa) throws IOException {
        List<Found> choices = choices(channel, jpegXl, developLinear, developCfa);
        return choices.isEmpty() ? null : choices.get(0);
    }

    /**
     * What a raw file can show, best first: each JPEG XL raw to develop that is larger than every
     * rendered preview, the largest first, and then the largest rendered preview. A raw that
     * can't be developed after all gives way to the next.
     */
    @WorkerThread
    @NonNull
    static List<Found> choices(@NonNull FileChannel channel, boolean jpegXl,
            boolean developLinear, boolean developCfa) throws IOException {
        Found best = null;
        List<Found> raws = new ArrayList<>();
        for (Found found : candidates(channel, jpegXl, developLinear, developCfa)) {
            if (found.isRaw()) {
                // Largest first, and of two the same size, the first found.
                int at = raws.size();
                while (at > 0 && pixels(raws.get(at - 1)) < pixels(found)) {
                    at--;
                }
                raws.add(at, found);
            } else if (best == null || pixels(found) > pixels(best)
                    || (pixels(found) == pixels(best) && found.length > best.length)) {
                best = found;
            }
        }
        // A rendered preview is the camera's own look, so a raw must be larger to be worth
        // developing.
        List<Found> choices = new ArrayList<>();
        for (Found raw : raws) {
            if (best == null || pixels(raw) > pixels(best)) {
                choices.add(raw);
            }
        }
        if (best != null) {
            choices.add(best);
        }
        return choices;
    }

    /** Every preview and JPEG XL raw a raw file holds that counts here, in the file's order. */
    @WorkerThread
    @NonNull
    static List<Found> candidates(@NonNull FileChannel channel, boolean jpegXl,
            boolean developLinear, boolean developCfa) throws IOException {
        RawPreview search = new RawPreview(channel, jpegXl, developLinear, developCfa);
        search.search();
        return search.mFound;
    }

    /**
     * Whether a file is a DNG whose raw image is JPEG XL compressed, as ProRAW and Expert RAW
     * can write: one no release of Android decodes, so only its previews can show it.
     */
    @WorkerThread
    static boolean isJpegXlRaw(@NonNull FileChannel channel) throws IOException {
        RawPreview search = new RawPreview(channel, false, false, false);
        search.search();
        return search.mJpegXlRaw;
    }

    private static long pixels(@NonNull Found found) {
        return (long) found.width * found.height;
    }

    private void search() throws IOException {
        byte[] head = read(0, 16);
        if (head.length < 16) {
            return;
        }
        if (startsWith(head, 0, "FUJIFILMCCD-RAW")) {
            byte[] pointer = read(RAF_JPEG_OFFSET, 8);
            if (pointer.length == 8) {
                consider(u32(pointer, 0, false), u32(pointer, 4, false));
            }
            return;
        }
        if (startsWith(head, 4, "ftyp")) {
            searchBoxes(0, mLength, 0);
            return;
        }
        boolean little = head[0] == 'I' && head[1] == 'I';
        boolean big = head[0] == 'M' && head[1] == 'M';
        if (!little && !big) {
            return;
        }
        walk(u32(head, 4, little), little, 0);
    }

    /** Walks an IFD, the IFDs after it, and those it points to, considering every JPEG. */
    private void walk(long ifd, boolean little, int depth) throws IOException {
        while (ifd > 0 && ifd + 2 <= mLength && mWalked.size() < MAX_IFDS && mWalked.add(ifd)) {
            byte[] countBytes = read(ifd, 2);
            int count = u16(countBytes, 0, little);
            byte[] entries = read(ifd + 2, count * 12 + 4);
            long jpegOffset = -1;
            long jpegLength = -1;
            long stripOffset = -1;
            long stripLength = -1;
            int compression = 0;
            Image image = new Image();
            List<Long> next = new ArrayList<>();
            for (int i = 0; i < count * 12 && i + 12 <= entries.length; i += 12) {
                int tag = u16(entries, i, little);
                int type = u16(entries, i + 2, little);
                long n = u32(entries, i + 4, little);
                long value = type == TYPE_SHORT && n == 1 ? u16(entries, i + 8, little)
                        : u32(entries, i + 8, little);
                switch (tag) {
                    case TAG_SUB_IFDS:
                        next.addAll(offsets(value, n, little));
                        break;
                    case TAG_EXIF_IFD:
                        next.add(value);
                        break;
                    case TAG_JPEG_OFFSET:
                        jpegOffset = value;
                        break;
                    case TAG_JPEG_LENGTH:
                        jpegLength = value;
                        break;
                    case TAG_STRIP_OFFSETS:
                        stripOffset = n == 1 ? value : -1;
                        image.stripOffsets = i;
                        break;
                    case TAG_STRIP_BYTE_COUNTS:
                        stripLength = n == 1 ? value : -1;
                        image.stripLengths = i;
                        break;
                    case TAG_TILE_OFFSETS:
                        image.tileOffsets = i;
                        break;
                    case TAG_TILE_BYTE_COUNTS:
                        image.tileLengths = i;
                        break;
                    case TAG_NEW_SUBFILE_TYPE:
                        image.subfileType = value;
                        break;
                    case TAG_IMAGE_WIDTH:
                        image.width = value;
                        break;
                    case TAG_IMAGE_LENGTH:
                        image.height = value;
                        break;
                    case TAG_PHOTOMETRIC:
                        image.photometric = (int) value;
                        break;
                    case TAG_SAMPLES_PER_PIXEL:
                        image.samplesPerPixel = value;
                        break;
                    case TAG_ROWS_PER_STRIP:
                        image.rowsPerStrip = value;
                        break;
                    case TAG_TILE_WIDTH:
                        image.tileWidth = value;
                        break;
                    case TAG_TILE_LENGTH:
                        image.tileHeight = value;
                        break;
                    case TAG_COMPRESSION:
                        compression = (int) value;
                        break;
                    case TAG_ACTIVE_AREA:
                        image.activeArea = i;
                        break;
                    case TAG_DEFAULT_CROP_ORIGIN:
                        image.cropOrigin = i;
                        break;
                    case TAG_DEFAULT_CROP_SIZE:
                        image.cropSize = i;
                        break;
                    case TAG_MAKER_NOTE:
                        olympus(value, n);
                        break;
                    default:
                        if (type == TYPE_IFD) {
                            next.add(value);
                        } else if (type == TYPE_UNDEFINED && n >= MIN_JPEG) {
                            // Panasonic keeps a whole JPEG as one tag's bytes.
                            consider(value, n);
                        }
                        break;
                }
            }
            if (jpegOffset > 0 && jpegLength > 0) {
                consider(jpegOffset, jpegLength);
            }
            if (stripOffset > 0 && stripLength > 0 && (compression == 6 || compression == 7
                    || compression == 99)) {
                consider(stripOffset, stripLength);
            }
            if (compression == COMPRESSION_JPEG_XL) {
                if (image.subfileType == 0) {
                    mJpegXlRaw = true;
                }
                if (image.photometric == PHOTOMETRIC_LINEAR_RAW) {
                    if (mDevelopLinear) {
                        considerLinearRaw(image, entries, little, ifd);
                    }
                } else if (image.photometric == PHOTOMETRIC_CFA) {
                    if (mDevelopCfa) {
                        considerCfaRaw(image, entries, little, ifd);
                    }
                } else if (mJpegXl && image.subfileType != 0) {
                    considerJpegXl(image, entries, little, ifd);
                }
            }
            if (depth < 4) {
                for (long child : next) {
                    walk(child, little, depth + 1);
                }
            }
            ifd = entries.length >= count * 12 + 4 ? u32(entries, count * 12, little) : 0;
        }
    }

    /** What an IFD says of its image, as far as finding a JPEG XL preview needs. */
    private static final class Image {
        /** NewSubFileType: 0 for a main image, bit 0 set for a reduced-resolution one. */
        long subfileType;

        /** Its width in pixels. */
        long width;

        /** Its height in pixels. */
        long height;

        /** How its samples are read, as TIFF's PhotometricInterpretation. */
        int photometric;

        /** How many samples each pixel has. TIFF's default is 1. */
        long samplesPerPixel = 1;

        /** The rows in each strip, or 0 if it does not say. */
        long rowsPerStrip;

        /** Each tile's width, or 0 for an image in strips. */
        long tileWidth;

        /** Each tile's height, or 0 for an image in strips. */
        long tileHeight;

        /** Where its StripOffsets entry is among the IFD's entries, or -1 if it has none. */
        int stripOffsets = -1;

        /** Where its StripByteCounts entry is, or -1. */
        int stripLengths = -1;

        /** Where its TileOffsets entry is, or -1. */
        int tileOffsets = -1;

        /** Where its TileByteCounts entry is, or -1. */
        int tileLengths = -1;

        /** Where its ActiveArea entry is, or -1. */
        int activeArea = -1;

        /** Where its DefaultCropOrigin entry is, or -1. */
        int cropOrigin = -1;

        /** Where its DefaultCropSize entry is, or -1. */
        int cropSize = -1;
    }

    /**
     * Keeps a JPEG XL preview: a reduced-resolution rendered picture whose every strip or tile
     * lies inside the file, the first starting as a JPEG XL does.
     */
    private void considerJpegXl(@NonNull Image image, @NonNull byte[] entries, boolean little,
            long ifd) throws IOException {
        if ((image.subfileType & SUBFILE_REDUCED) == 0 || (image.photometric != PHOTOMETRIC_RGB
                && image.photometric != PHOTOMETRIC_YCBCR)) {
            return;
        }
        considerPieces(image, entries, little, false, false, ifd);
    }

    /**
     * Keeps a JPEG XL linear raw to develop: the main image or a reduced-resolution one, of
     * three samples a pixel, in strips or tiles as a preview's are. An enhanced or other image
     * isn't one.
     */
    private void considerLinearRaw(@NonNull Image image, @NonNull byte[] entries, boolean little,
            long ifd) throws IOException {
        if ((image.subfileType != 0 && image.subfileType != SUBFILE_REDUCED)
                || image.samplesPerPixel != 3) {
            return;
        }
        considerPieces(image, entries, little, true, false, ifd);
    }

    /** Keeps a JPEG XL CFA raw to demosaic: the main image, of one sample a pixel. */
    private void considerCfaRaw(@NonNull Image image, @NonNull byte[] entries, boolean little,
            long ifd) throws IOException {
        if (image.subfileType != 0 || image.samplesPerPixel != 1) {
            return;
        }
        considerPieces(image, entries, little, false, true, ifd);
    }

    /**
     * Keeps a JPEG XL image whose every strip or tile lies inside the file, the first starting
     * as a JPEG XL does. A raw's ActiveArea and DefaultCrop say which part of it is shown.
     */
    private void considerPieces(@NonNull Image image, @NonNull byte[] entries, boolean little,
            boolean linearRaw, boolean cfaRaw, long ifd) throws IOException {
        if (image.width <= 0 || image.height <= 0 || image.width > Integer.MAX_VALUE
                || image.height > Integer.MAX_VALUE) {
            return;
        }
        int[] shown = {0, 0, (int) image.width, (int) image.height};
        if (linearRaw || cfaRaw) {
            shown = shown(image.width, image.height,
                    numbersEntry(entries, image.activeArea, little),
                    numbersEntry(entries, image.cropOrigin, little),
                    numbersEntry(entries, image.cropSize, little));
            if (shown == null) {
                return;
            }
        }
        boolean tiled = image.tileOffsets >= 0;
        int offsetsEntry = tiled ? image.tileOffsets : image.stripOffsets;
        int lengthsEntry = tiled ? image.tileLengths : image.stripLengths;
        long[] offsets = offsetsEntry < 0 ? null : arrayEntry(entries, offsetsEntry, little);
        long[] lengths = lengthsEntry < 0 ? null : arrayEntry(entries, lengthsEntry, little);
        long pieceWidth = tiled ? image.tileWidth : image.width;
        long pieceHeight = tiled ? image.tileHeight
                : image.rowsPerStrip > 0 ? Math.min(image.rowsPerStrip, image.height)
                : image.height;
        if (offsets == null || lengths == null || pieceWidth <= 0 || pieceHeight <= 0
                || pieceWidth > Integer.MAX_VALUE || pieceHeight > Integer.MAX_VALUE) {
            return;
        }
        long across = (image.width + pieceWidth - 1) / pieceWidth;
        long down = (image.height + pieceHeight - 1) / pieceHeight;
        if (across * down != offsets.length || offsets.length != lengths.length) {
            return;
        }
        for (int i = 0; i < offsets.length; i++) {
            if (offsets[i] <= 0 || lengths[i] < 2 || offsets[i] + lengths[i] > mLength) {
                return;
            }
        }
        byte[] head = read(offsets[0], 12);
        boolean codestream = head.length >= 2 && (head[0] & 0xFF) == 0xFF && head[1] == 0x0A;
        boolean container = head.length == 12 && head[3] == 0x0C
                && startsWith(head, 4, "JXL ");
        if (!codestream && !container) {
            return;
        }
        mFound.add(new Found(offsets, lengths, (int) image.width, (int) image.height,
                (int) pieceWidth, (int) pieceHeight, linearRaw, cfaRaw, ifd, shown));
    }

    /**
     * The part of a raw image shown, as its left, top, width and height in the image:
     * DefaultCropOrigin (across, then down) and DefaultCropSize from the ActiveArea's top left,
     * cut to the active area and rounded to whole pixels; the whole active area without them,
     * and the whole image without that. Null if they make no sense.
     *
     * @param activeArea the ActiveArea's top, left, bottom and right, or null
     * @param cropOrigin DefaultCropOrigin, or null
     * @param cropSize DefaultCropSize, or null
     */
    @VisibleForTesting
    @Nullable
    static int[] shown(long width, long height, @Nullable double[] activeArea,
            @Nullable double[] cropOrigin, @Nullable double[] cropSize) {
        double[] active = activeArea == null ? new double[] {0, 0, height, width} : activeArea;
        if (active.length != 4 || !(active[0] >= 0) || !(active[1] >= 0)
                || !(active[2] > active[0]) || !(active[3] > active[1]) || active[2] > height
                || active[3] > width) {
            return null;
        }
        long activeWidth = (long) (active[3] - active[1]);
        long activeHeight = (long) (active[2] - active[0]);
        long x = 0;
        long y = 0;
        if (cropOrigin != null) {
            if (cropOrigin.length != 2 || !(cropOrigin[0] >= 0) || !(cropOrigin[1] >= 0)) {
                return null;
            }
            x = Math.round(cropOrigin[0]);
            y = Math.round(cropOrigin[1]);
        }
        long shownWidth = activeWidth - x;
        long shownHeight = activeHeight - y;
        if (cropSize != null) {
            if (cropSize.length != 2 || !(cropSize[0] > 0) || !(cropSize[1] > 0)) {
                return null;
            }
            shownWidth = Math.min(shownWidth, Math.round(cropSize[0]));
            shownHeight = Math.min(shownHeight, Math.round(cropSize[1]));
        }
        if (shownWidth <= 0 || shownHeight <= 0) {
            return null;
        }
        return new int[] {(int) (active[1] + x), (int) (active[0] + y), (int) shownWidth,
                (int) shownHeight};
    }

    /**
     * The numbers of a SHORT, LONG or RATIONAL entry of up to four values, inline or where it
     * points; null if there is no entry, or it is another type, longer, or past the file's end.
     */
    @Nullable
    private double[] numbersEntry(@NonNull byte[] entries, int entry, boolean little)
            throws IOException {
        if (entry < 0) {
            return null;
        }
        int type = u16(entries, entry + 2, little);
        long count = u32(entries, entry + 4, little);
        int size = type == TYPE_SHORT ? 2 : type == TYPE_LONG ? 4 : type == TYPE_RATIONAL ? 8 : 0;
        if (size == 0 || count <= 0 || count > 4) {
            return null;
        }
        byte[] bytes = size * count <= 4 ? Arrays.copyOfRange(entries, entry + 8, entry + 12)
                : read(u32(entries, entry + 8, little), (int) (size * count));
        if (bytes.length < size * count) {
            return null;
        }
        double[] values = new double[(int) count];
        for (int i = 0; i < count; i++) {
            if (type == TYPE_SHORT) {
                values[i] = u16(bytes, i * 2, little);
            } else if (type == TYPE_LONG) {
                values[i] = u32(bytes, i * 4, little);
            } else {
                long denominator = u32(bytes, i * 8 + 4, little);
                values[i] = denominator == 0 ? 0
                        : (double) u32(bytes, i * 8, little) / denominator;
            }
        }
        return values;
    }

    /**
     * The numbers of the SHORT or LONG array an IFD entry holds, inline or where it points, or
     * null if it is neither type, holds too many, or runs past the end of the file.
     */
    @Nullable
    private long[] arrayEntry(@NonNull byte[] entries, int entry, boolean little)
            throws IOException {
        int type = u16(entries, entry + 2, little);
        long count = u32(entries, entry + 4, little);
        int size = type == TYPE_SHORT ? 2 : type == TYPE_LONG ? 4 : 0;
        if (size == 0 || count <= 0 || count > MAX_PIECES) {
            return null;
        }
        byte[] bytes = size * count <= 4 ? Arrays.copyOfRange(entries, entry + 8, entry + 12)
                : read(u32(entries, entry + 8, little), (int) (size * count));
        if (bytes.length < size * count) {
            return null;
        }
        long[] values = new long[(int) count];
        for (int i = 0; i < count; i++) {
            values[i] = size == 4 ? u32(bytes, i * 4, little) : u16(bytes, i * 2, little);
        }
        return values;
    }

    /** The offsets in an array of them, or the one offset given inline. */
    @NonNull
    private List<Long> offsets(long value, long count, boolean little) throws IOException {
        List<Long> offsets = new ArrayList<>();
        if (count <= 1) {
            offsets.add(value);
            return offsets;
        }
        byte[] array = read(value, (int) Math.min(count, MAX_IFDS) * 4);
        for (int i = 0; i + 4 <= array.length; i += 4) {
            offsets.add(u32(array, i, little));
        }
        return offsets;
    }

    /**
     * An Olympus maker note, whose camera settings say where the preview is, counted from the
     * note's own start.
     */
    private void olympus(long note, long length) throws IOException {
        byte[] head = read(note, 16);
        if (head.length < 16 || !startsWith(head, 0, "OLYMPUS")) {
            return;
        }
        boolean little = head[8] == 'I';
        byte[] settings = ifdEntry(note + 12, little, TAG_OLYMPUS_CAMERA_SETTINGS);
        if (settings == null) {
            return;
        }
        long base = note + u32(settings, 8, little);
        byte[] start = ifdEntry(base, little, TAG_OLYMPUS_PREVIEW_START);
        byte[] size = ifdEntry(base, little, TAG_OLYMPUS_PREVIEW_LENGTH);
        if (start != null && size != null) {
            consider(note + u32(start, 8, little), u32(size, 8, little));
        }
    }

    /** One tag's 12-byte entry in an IFD, or null. */
    @Nullable
    private byte[] ifdEntry(long ifd, boolean little, int tag) throws IOException {
        byte[] countBytes = read(ifd, 2);
        if (countBytes.length < 2) {
            return null;
        }
        int count = u16(countBytes, 0, little);
        byte[] entries = read(ifd + 2, count * 12);
        for (int i = 0; i + 12 <= entries.length; i += 12) {
            if (u16(entries, i, little) == tag) {
                byte[] entry = new byte[12];
                System.arraycopy(entries, i, entry, 0, 12);
                return entry;
            }
        }
        return null;
    }

    /**
     * ISO boxes, as Canon's CR3 is: each track's first sample, one of which is the full-size
     * JPEG, and the PRVW preview in Canon's uuid box.
     */
    private void searchBoxes(long start, long end, int depth) throws IOException {
        long at = start;
        while (at + 8 <= end) {
            byte[] header = read(at, 16);
            long size = u32(header, 0, false);
            String type = new String(header, 4, 4, ASCII);
            int headerSize = 8;
            if (size == 1 && header.length >= 16) {
                size = u64(header, 8);
                headerSize = 16;
            } else if (size == 0) {
                size = end - at;
            }
            if (size < headerSize || at + size > end) {
                return;
            }
            if (depth < 6 && ("moov".equals(type) || "trak".equals(type)
                    || "mdia".equals(type) || "minf".equals(type) || "stbl".equals(type))) {
                if ("trak".equals(type)) {
                    firstSample(at + headerSize, at + size);
                } else {
                    searchBoxes(at + headerSize, at + size, depth + 1);
                }
            } else if ("uuid".equals(type) && size > headerSize + 16 + 8) {
                // Canon's preview box: the uuid, eight bytes of its own, then PRVW.
                searchPreviewBox(at + headerSize + 16, at + size);
            }
            at += size;
        }
    }

    /** The first sample of a track, from its chunk offsets and sample sizes. */
    private void firstSample(long start, long end) throws IOException {
        long[] chunk = {-1};
        long[] sample = {-1};
        findSampleTables(start, end, chunk, sample, 0);
        if (chunk[0] > 0 && sample[0] > 0) {
            consider(chunk[0], sample[0]);
        }
    }

    private void findSampleTables(long start, long end, @NonNull long[] chunk,
            @NonNull long[] sample, int depth) throws IOException {
        long at = start;
        while (at + 8 <= end) {
            byte[] header = read(at, 24);
            long size = u32(header, 0, false);
            String type = new String(header, 4, 4, ASCII);
            if (size < 8 || at + size > end) {
                return;
            }
            if (depth < 4 && ("mdia".equals(type) || "minf".equals(type)
                    || "stbl".equals(type))) {
                findSampleTables(at + 8, at + size, chunk, sample, depth + 1);
            } else if ("stco".equals(type) && header.length >= 20 && u32(header, 12, false) > 0) {
                chunk[0] = u32(header, 16, false);
            } else if ("co64".equals(type) && header.length >= 24
                    && u32(header, 12, false) > 0) {
                chunk[0] = u64(header, 16);
            } else if ("stsz".equals(type) && header.length >= 20) {
                long fixed = u32(header, 12, false);
                if (fixed > 0) {
                    sample[0] = fixed;
                } else if (u32(header, 16, false) > 0) {
                    byte[] first = read(at + 20, 4);
                    sample[0] = first.length == 4 ? u32(first, 0, false) : -1;
                }
            }
            at += size;
        }
    }

    /** A PRVW box among those in Canon's uuid box. */
    private void searchPreviewBox(long start, long end) throws IOException {
        long at = start;
        while (at + 8 <= end) {
            byte[] header = read(at, 8);
            long size = u32(header, 0, false);
            String type = new String(header, 4, 4, ASCII);
            if (size < 8 || at + size > end) {
                // The box's own eight bytes come first; step past them once.
                at += 8;
                continue;
            }
            if ("PRVW".equals(type) && size > 8 + 16) {
                // Version, flags and dimensions, then the JPEG's length and the JPEG.
                byte[] fields = read(at + 8, 16);
                long length = u32(fields, 12, false);
                consider(at + 8 + 16, length);
                return;
            }
            at += size;
        }
    }

    /** Keeps a candidate that really is a JPEG inside the file, with its size if readable. */
    private void consider(long offset, long length) throws IOException {
        if (offset <= 0 || length < MIN_JPEG || offset + length > mLength) {
            return;
        }
        byte[] header = read(offset, (int) Math.min(length, MAX_HEADER));
        if (header.length < 4 || (header[0] & 0xFF) != 0xFF || (header[1] & 0xFF) != 0xD8
                || (header[2] & 0xFF) != 0xFF) {
            return;
        }
        int[] size = jpegSize(header);
        if (size != null) {
            mFound.add(new Found(offset, length, size[0], size[1]));
        }
    }

    /**
     * A JPEG's width and height from its frame header, zeros if it has none in reach, or null
     * for a lossless JPEG: the raw sensor data some cameras keep, which no Android decoder reads.
     */
    @VisibleForTesting
    @Nullable
    static int[] jpegSize(@NonNull byte[] jpeg) {
        int at = 2;
        while (at + 4 <= jpeg.length) {
            if ((jpeg[at] & 0xFF) != 0xFF) {
                return new int[2];
            }
            int marker = jpeg[at + 1] & 0xFF;
            if (marker == 0xFF) {
                at++;
                continue;
            }
            int length = ((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF);
            boolean frame = marker >= 0xC0 && marker <= 0xCF && marker != 0xC4
                    && marker != 0xC8 && marker != 0xCC;
            if (frame && (marker & 0x03) == 0x03) {
                return null;
            }
            if (frame && at + 9 <= jpeg.length) {
                int height = ((jpeg[at + 5] & 0xFF) << 8) | (jpeg[at + 6] & 0xFF);
                int width = ((jpeg[at + 7] & 0xFF) << 8) | (jpeg[at + 8] & 0xFF);
                return new int[] {width, height};
            }
            if (marker == 0xDA || length < 2) {
                return new int[2];
            }
            at += 2 + length;
        }
        return new int[2];
    }

    /** Up to a number of bytes at a place, fewer at the end of the file. */
    @NonNull
    private byte[] read(long position, int count) throws IOException {
        if (position < 0 || position >= mLength || count <= 0) {
            return new byte[0];
        }
        int available = (int) Math.min(count, mLength - position);
        ByteBuffer buffer = ByteBuffer.allocate(available);
        while (buffer.hasRemaining()) {
            int read = mChannel.read(buffer, position + buffer.position());
            if (read < 0) {
                break;
            }
        }
        byte[] bytes = new byte[buffer.position()];
        System.arraycopy(buffer.array(), 0, bytes, 0, bytes.length);
        return bytes;
    }

    private static boolean startsWith(@NonNull byte[] data, int at, @NonNull String text) {
        byte[] ascii = text.getBytes(ASCII);
        if (at + ascii.length > data.length) {
            return false;
        }
        for (int i = 0; i < ascii.length; i++) {
            if (data[at + i] != ascii[i]) {
                return false;
            }
        }
        return true;
    }

    private static int u16(@NonNull byte[] data, int at, boolean little) {
        if (at + 2 > data.length) {
            return 0;
        }
        int a = data[at] & 0xFF;
        int b = data[at + 1] & 0xFF;
        return little ? a | (b << 8) : (a << 8) | b;
    }

    private static long u32(@NonNull byte[] data, int at, boolean little) {
        if (at + 4 > data.length) {
            return 0;
        }
        long value = 0;
        for (int i = 0; i < 4; i++) {
            int b = data[at + (little ? 3 - i : i)] & 0xFF;
            value = (value << 8) | b;
        }
        return value;
    }

    private static long u64(@NonNull byte[] data, int at) {
        return (u32(data, at, false) << 32) | u32(data, at + 4, false);
    }
}
