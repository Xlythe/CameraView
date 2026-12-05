package com.xlythe.view.camera.viewer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * The JPEG XL DNG the tests read: a Lightroom Classic DNG 1.7 from raw.pixls.us, cut down, and
 * the same file laid out as Apple ProRAW and Samsung Expert RAW lay theirs out.
 *
 * <p>The real file keeps a lossless-JPEG CFA raw (SubIFD0), a JPEG XL enhanced linear raw
 * (SubIFD1), a 1024x683 JPEG preview (SubIFD2), and three reduced-resolution JPEG XL linear raws
 * (SubIFD3 to 5, at 2048x1365, 512x341 and 256x171, in 352-, 256x341- and 256x171-pixel tiles).
 * Its only JPEG XL images are sensor data, not rendered previews.</p>
 */
final class JxlDngFiles {
    /** The fixture's name among the test media. */
    static final String NAME = "rawpixls_canon_eos7dmk2_jxl_crop.dng";

    /** Where the fixture's IFD0 starts. */
    private static final int IFD0 = 8;

    /** Where each of IFD0's SubIFDs starts, in order. */
    static final int[] SUB_IFDS = {159978, 163076, 163652, 164056, 164774, 165316};

    /** Where the 2048x1365 linear raw's OpcodeList2 starts. */
    private static final int SUBIFD3_OPCODE_LIST_2 = 164518;

    /** The TIFF tag of what an IFD's image is. */
    private static final int NEW_SUBFILE_TYPE = 254;

    /** The TIFF tag of an image's compression. */
    private static final int COMPRESSION = 259;

    /** The TIFF tag of how an image's samples are read. */
    private static final int PHOTOMETRIC = 262;

    /** The TIFF tag of which way up the picture goes. */
    private static final int ORIENTATION = 274;

    /** The TIFF tag of IFD0's SubIFDs. */
    private static final int SUB_IFDS_TAG = 330;

    /** The DNG tag of the raw's DefaultCropOrigin. */
    private static final int DEFAULT_CROP_ORIGIN = 50719;

    /** The DNG tag of the raw's black level. */
    private static final int BLACK_LEVEL = 50714;

    /** The DNG tag of the CFA pattern. */
    private static final int CFA_PATTERN = 33422;

    /** The DNG tag of the raw's DefaultScale. */
    private static final int DEFAULT_SCALE = 50718;

    /** The DNG tag of the raw's DefaultCropSize. */
    private static final int DEFAULT_CROP_SIZE = 50720;

    /** Lightroom's private tag of its cache's version, one LONG. */
    private static final int CACHE_VERSION = 51114;

    /** DNG 1.7's tag of the JPEG XL encoder's effort, one LONG. */
    private static final int JXL_EFFORT = 52554;

    private JxlDngFiles() {}

    /**
     * The fixture made with its CFA raw, the main image, in lossless JPEG XL rather than lossless
     * JPEG, every tag kept (see NOTICE.md).
     */
    static final String CFA_NAME = "rawpixls_canon_eos7dmk2_jxl_cfa_crop.dng";

    /** The fixture as it is. */
    static byte[] real() throws IOException {
        return read(NAME);
    }

    /** The fixture with its CFA raw in JPEG XL. */
    static byte[] cfa() throws IOException {
        return read(CFA_NAME);
    }

    /**
     * The fixture with its CFA raw in JPEG XL as the largest image a viewer can show: IFD0's
     * SubIFDs cut to the CFA raw, the enhanced linear raw and the two smallest reduced-resolution
     * linear raws (512x341 and 256x171), so the 1024x683 JPEG and the 2048x1365 linear raw are
     * no longer reached. Every byte of image data is the real file's.
     *
     * @param orientation the Exif orientation IFD0 gives the picture
     */
    static byte[] cfaMain(int orientation) throws IOException {
        byte[] file = cfa();
        set(file, IFD0, ORIENTATION, orientation);
        int entry = entry(file, IFD0, SUB_IFDS_TAG);
        int array = u32(file, entry + 8);
        int[] kept = {SUB_IFDS[0], SUB_IFDS[1], SUB_IFDS[4], SUB_IFDS[5]};
        for (int i = 0; i < kept.length; i++) {
            put32(file, array + 4 * i, kept[i]);
        }
        put32(file, entry + 4, kept.length);
        return file;
    }

    /**
     * The fixture with a DefaultCrop on its 2048x1365 linear raw, which has none: 2000x1300 from
     * 16 across and 8 down. Its CacheVersion and JXLEffort entries, one LONG each, are made
     * DefaultCropOrigin and DefaultCropSize, two SHORTs each, inline.
     */
    static byte[] linearRawCropped() throws IOException {
        byte[] file = real();
        retag(file, SUB_IFDS[3], CACHE_VERSION, DEFAULT_CROP_ORIGIN, 16, 8);
        retag(file, SUB_IFDS[3], JXL_EFFORT, DEFAULT_CROP_SIZE, 2000, 1300);
        return file;
    }

    /**
     * The CFA fixture with entries added to its CFA raw's IFD, or put in place of its own: the
     * IFD is written again at the file's end, sorted, with each value too long to hold inline
     * after it, and IFD0's first SubIFD points at it.
     *
     * @param entries each a tag, a TIFF type, a count and the value's bytes, little-endian as
     *     the file is (an opcode list is big-endian inside, as it always is)
     */
    static byte[] cfaWith(Object[]... entries) throws IOException {
        return with(cfa(), 0, entries);
    }

    /**
     * The real fixture with entries added to its 2048x1365 JPEG XL linear raw's IFD (SubIFD3), or
     * put in place of its own, as {@link #cfaWith} adds them.
     */
    static byte[] linearWith(Object[]... entries) throws IOException {
        return with(real(), 3, entries);
    }

    /**
     * A file with entries added to one of IFD0's SubIFDs, or put in place of its own, as
     * {@link #cfaWith} adds them.
     *
     * @param sub which SubIFD, as {@link #SUB_IFDS} orders them
     */
    private static byte[] with(byte[] file, int sub, Object[]... entries) throws IOException {
        java.util.TreeMap<Integer, byte[]> ifd = new java.util.TreeMap<>();
        int count = u16(file, SUB_IFDS[sub]);
        for (int i = 0; i < count; i++) {
            int at = SUB_IFDS[sub] + 2 + 12 * i;
            ifd.put(u16(file, at), java.util.Arrays.copyOfRange(file, at, at + 12));
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(file);
        for (Object[] entry : entries) {
            int tag = (Integer) entry[0];
            int type = (Integer) entry[1];
            int values = (Integer) entry[2];
            byte[] value = (byte[]) entry[3];
            byte[] field = new byte[12];
            field[0] = (byte) tag;
            field[1] = (byte) (tag >> 8);
            field[2] = (byte) type;
            field[3] = (byte) (type >> 8);
            put32(field, 4, values);
            if (value.length <= 4) {
                System.arraycopy(value, 0, field, 8, value.length);
            } else {
                if (out.size() % 2 != 0) {
                    out.write(0);
                }
                put32(field, 8, out.size());
                out.write(value);
            }
            ifd.put(tag, field);
        }
        if (out.size() % 2 != 0) {
            out.write(0);
        }
        int at = out.size();
        out.write(ifd.size() & 0xFF);
        out.write(ifd.size() >> 8);
        for (byte[] field : ifd.values()) {
            out.write(field);
        }
        out.write(new byte[4]);
        byte[] result = out.toByteArray();
        int subIfds = entry(result, IFD0, SUB_IFDS_TAG);
        put32(result, u32(result, subIfds + 8) + 4 * sub, at);
        return result;
    }

    /**
     * A file with entries added to its IFD0, which holds the camera profile, put in place of its
     * own, or taken out: IFD0 is written again at the file's end, sorted, with each value too long
     * to hold inline after it, and the header points at it.
     *
     * @param entries each a tag, a TIFF type, a count and the value's bytes, little-endian as the
     *     file is; or a tag and a null type, which takes the tag out
     */
    static byte[] withIfd0(byte[] file, Object[]... entries) throws IOException {
        java.util.TreeMap<Integer, byte[]> ifd = new java.util.TreeMap<>();
        int first = u32(file, 4);
        int count = u16(file, first);
        for (int i = 0; i < count; i++) {
            int at = first + 2 + 12 * i;
            ifd.put(u16(file, at), java.util.Arrays.copyOfRange(file, at, at + 12));
        }
        byte[] next = java.util.Arrays.copyOfRange(file, first + 2 + 12 * count,
                first + 6 + 12 * count);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(file);
        for (Object[] entry : entries) {
            int tag = (Integer) entry[0];
            if (entry[1] == null) {
                ifd.remove(tag);
                continue;
            }
            int type = (Integer) entry[1];
            byte[] value = (byte[]) entry[3];
            byte[] field = new byte[12];
            field[0] = (byte) tag;
            field[1] = (byte) (tag >> 8);
            field[2] = (byte) type;
            field[3] = (byte) (type >> 8);
            put32(field, 4, (Integer) entry[2]);
            if (value.length <= 4) {
                System.arraycopy(value, 0, field, 8, value.length);
            } else {
                if (out.size() % 2 != 0) {
                    out.write(0);
                }
                put32(field, 8, out.size());
                out.write(value);
            }
            ifd.put(tag, field);
        }
        if (out.size() % 2 != 0) {
            out.write(0);
        }
        int at = out.size();
        out.write(ifd.size() & 0xFF);
        out.write(ifd.size() >> 8);
        for (byte[] field : ifd.values()) {
            out.write(field);
        }
        out.write(next);
        byte[] result = out.toByteArray();
        put32(result, 4, at);
        return result;
    }

    /** Makes an IFD entry another tag of two SHORTs, held inline. */
    private static void retag(byte[] file, int ifd, int tag, int newTag, int first, int second) {
        int entry = entry(file, ifd, tag);
        int[] fields = {newTag, 3, 2, 0, first, second};
        int[] widths = {2, 2, 2, 2, 2, 2};
        int at = entry;
        for (int i = 0; i < fields.length; i++) {
            for (int b = 0; b < widths[i]; b++) {
                file[at + b] = (byte) (fields[i] >> (8 * b));
            }
            at += widths[i];
        }
    }

    /** {@link #cfaMain} with its CFA raw's DefaultCropOrigin moved to an odd place. */
    static byte[] cfaMainOddCrop() throws IOException {
        byte[] file = cfaMain(1);
        // Two RATIONALs, horizontal then vertical: 13/1 and 15/1.
        int values = u32(file, entry(file, SUB_IFDS[0], DEFAULT_CROP_ORIGIN) + 8);
        put32(file, values, 13);
        put32(file, values + 4, 1);
        put32(file, values + 8, 15);
        put32(file, values + 12, 1);
        return file;
    }

    /** {@link #cfaMain} with a CFA pattern the add-on doesn't demosaic: green, green, red, blue. */
    static byte[] cfaMainNotBayer() throws IOException {
        byte[] file = cfaMain(1);
        int pattern = entry(file, SUB_IFDS[0], CFA_PATTERN) + 8;
        file[pattern] = 1;
        file[pattern + 1] = 1;
        file[pattern + 2] = 0;
        file[pattern + 3] = 2;
        return file;
    }

    /**
     * {@link #cfaMain} with its CFA raw's BlackLevel (four RATIONALs, one a site) made 2000, 2047,
     * 2100 and 2047, row by row.
     */
    static byte[] cfaMainBlackPattern() throws IOException {
        byte[] file = cfaMain(1);
        int values = u32(file, entry(file, SUB_IFDS[0], BLACK_LEVEL) + 8);
        int[] levels = {2000, 2047, 2100, 2047};
        for (int i = 0; i < 4; i++) {
            put32(file, values + 8 * i, levels[i]);
            put32(file, values + 8 * i + 4, 1);
        }
        return file;
    }

    /**
     * {@link #cfaMain} with its CFA raw's DefaultScale (two RATIONALs) made 2 across, for pixels
     * twice as wide as tall, which the development doesn't stretch.
     */
    static byte[] cfaMainStretched() throws IOException {
        byte[] file = cfaMain(1);
        int values = u32(file, entry(file, SUB_IFDS[0], DEFAULT_SCALE) + 8);
        put32(file, values, 2);
        put32(file, values + 4, 1);
        return file;
    }

    private static byte[] read(String name) throws IOException {
        try (InputStream in = JxlDngFiles.class.getResourceAsStream("/media/" + name)) {
            assertNotNull(name, in);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    /**
     * The fixture laid out as ProRAW and Expert RAW are: its JPEG XL linear raw is the main image
     * (NewSubFileType 16 made 0) and its CFA raw a reduced-resolution one (0 made 1); its
     * reduced-resolution JPEG XL images are rendered RGB previews (PhotometricInterpretation
     * 34892 made 2); and its JPEG preview is no longer marked JPEG (Compression 7 made 1), so
     * the JPEG XL ones are its only previews. Every byte of image data is the real file's.
     *
     * @param orientation the Exif orientation IFD0 gives the picture
     */
    static byte[] proRawShaped(int orientation) throws IOException {
        byte[] file = real();
        set(file, IFD0, ORIENTATION, orientation);
        set(file, SUB_IFDS[0], NEW_SUBFILE_TYPE, 1);
        set(file, SUB_IFDS[1], NEW_SUBFILE_TYPE, 0);
        set(file, SUB_IFDS[2], COMPRESSION, 1);
        for (int i = 3; i < 6; i++) {
            set(file, SUB_IFDS[i], PHOTOMETRIC, 2);
        }
        return file;
    }

    /**
     * The fixture with its 2048x1365 JPEG XL linear raw as the main image (NewSubFileType 1 made
     * 0), as ProRAW keeps its linear raw, and its CFA raw a reduced-resolution one (0 made 1).
     * Its 1024x683 JPEG preview stays, smaller than the raw.
     *
     * @param orientation the Exif orientation IFD0 gives the picture
     */
    static byte[] linearRawMain(int orientation) throws IOException {
        byte[] file = real();
        set(file, IFD0, ORIENTATION, orientation);
        set(file, SUB_IFDS[0], NEW_SUBFILE_TYPE, 1);
        set(file, SUB_IFDS[3], NEW_SUBFILE_TYPE, 0);
        return file;
    }

    /**
     * The fixture with the first MapPolynomial of its 2048x1365 linear raw's OpcodeList2 cut to
     * the top 100 rows, which the development doesn't do, and which may not be skipped.
     */
    static byte[] partialPolynomial() throws IOException {
        byte[] file = real();
        // The list's count, then the opcode's ID, version, flags and size, then its top and
        // left, then its bottom: big-endian, as opcode lists always are.
        int bottom = SUBIFD3_OPCODE_LIST_2 + 4 + 16 + 8;
        assertEquals(1365, (file[bottom + 2] & 0xFF) << 8 | (file[bottom + 3] & 0xFF));
        file[bottom + 2] = 0;
        file[bottom + 3] = 100;
        return file;
    }

    /** Where a tag's 12-byte entry starts in a little-endian IFD. */
    private static int entry(byte[] file, int ifd, int tag) {
        int count = u16(file, ifd);
        for (int i = 0; i < count; i++) {
            int entry = ifd + 2 + 12 * i;
            if (u16(file, entry) == tag) {
                return entry;
            }
        }
        throw new AssertionError("No tag " + tag + " in the IFD at " + ifd);
    }

    private static int u32(byte[] data, int at) {
        return u16(data, at) | u16(data, at + 2) << 16;
    }

    private static void put32(byte[] data, int at, int value) {
        for (int b = 0; b < 4; b++) {
            data[at + b] = (byte) (value >> (8 * b));
        }
    }

    /** Changes an inline SHORT or LONG value in a little-endian IFD. */
    private static void set(byte[] file, int ifd, int tag, int value) {
        int count = u16(file, ifd);
        for (int i = 0; i < count; i++) {
            int entry = ifd + 2 + 12 * i;
            if (u16(file, entry) != tag) {
                continue;
            }
            int type = u16(file, entry + 2);
            assertEquals(1, file[entry + 4] & 0xFF);
            int bytes = type == 3 ? 2 : 4;
            for (int b = 0; b < bytes; b++) {
                file[entry + 8 + b] = (byte) (value >> (8 * b));
            }
            return;
        }
        throw new AssertionError("No tag " + tag + " in the IFD at " + ifd);
    }

    private static int u16(byte[] data, int at) {
        return (data[at] & 0xFF) | (data[at + 1] & 0xFF) << 8;
    }
}
