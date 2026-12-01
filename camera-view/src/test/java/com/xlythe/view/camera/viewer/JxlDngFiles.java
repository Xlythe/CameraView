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
    private static final int[] SUB_IFDS = {159978, 163076, 163652, 164056, 164774, 165316};

    /** The TIFF tag of what an IFD's image is. */
    private static final int NEW_SUBFILE_TYPE = 254;

    /** The TIFF tag of an image's compression. */
    private static final int COMPRESSION = 259;

    /** The TIFF tag of how an image's samples are read. */
    private static final int PHOTOMETRIC = 262;

    /** The TIFF tag of which way up the picture goes. */
    private static final int ORIENTATION = 274;

    private JxlDngFiles() {}

    /** The fixture as it is. */
    static byte[] real() throws IOException {
        try (InputStream in = JxlDngFiles.class.getResourceAsStream("/media/" + NAME)) {
            assertNotNull(NAME, in);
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
