package com.xlythe.view.camera.viewer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;

import androidx.exifinterface.media.ExifInterface;
import androidx.test.core.app.ApplicationProvider;

import com.xlythe.view.camera.MediaTestFiles;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;

/**
 * A DNG 1.7's JPEG XL images, from a real Lightroom file: its linear raws aren't previews, and,
 * laid out as ProRAW is, its rendered JPEG XL preview's tiles are decoded by the add-on and laid
 * where their row and column say. Native graphics, so the pixels are real.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class RawPreviewJpegXlTest {
    @Before
    public void setUp() {
        MediaTestFiles.useFakeJpegXl(false);
    }

    @After
    public void tearDown() {
        MediaTestFiles.useFakeJpegXl(false);
    }

    private static File file(byte[] bytes) throws IOException {
        File file = File.createTempFile("jxl", ".dng");
        file.deleteOnExit();
        Files.write(file.toPath(), bytes);
        return file;
    }

    private static RawPreview.Found find(byte[] bytes, boolean jpegXl) throws IOException {
        try (FileInputStream in = new FileInputStream(file(bytes))) {
            return RawPreview.find(in.getChannel(), jpegXl);
        }
    }

    private static boolean isJpegXlRaw(byte[] bytes) throws IOException {
        try (FileInputStream in = new FileInputStream(file(bytes))) {
            return RawPreview.isJpegXlRaw(in.getChannel());
        }
    }

    @Test
    public void lightroomsJpegXlImagesAreSensorDataSoItsJpegIsThePreview() throws IOException {
        // Its reduced-resolution JPEG XL images are linear raws, the largest 2048x1365: larger
        // than the JPEG, but not a picture until they are developed.
        byte[] real = JxlDngFiles.real();
        RawPreview.Found found = find(real, true);
        assertNotNull(found);
        assertFalse(found.jpegXl);
        assertEquals(1024, found.width);
        assertEquals(683, found.height);
        assertEquals(297170, found.offset);
        assertEquals(43513, found.length);
        // Its main raw image is lossless JPEG; only the enhanced one is JPEG XL.
        assertFalse(isJpegXlRaw(real));
    }

    @Test
    public void aJpegXlPreviewIsACandidateOnlyWhereTheAddOnIs() throws IOException {
        byte[] shaped = JxlDngFiles.proRawShaped(ExifInterface.ORIENTATION_NORMAL);
        RawPreview.Found found = find(shaped, true);
        assertNotNull(found);
        assertTrue(found.jpegXl);
        assertEquals(2048, found.width);
        assertEquals(1365, found.height);
        assertEquals(352, found.pieceWidth);
        assertEquals(352, found.pieceHeight);
        assertEquals(24, found.pieceOffsets.length);
        assertEquals(340684, found.pieceOffsets[0]);
        assertEquals(1142, found.pieceLengths[0]);
        assertEquals(83559, found.length);
        assertTrue(isJpegXlRaw(shaped));

        // Without the add-on, a JPEG XL preview counts for nothing, and the file has no other.
        assertNull(find(shaped, false));
    }

    @Test
    public void theTilesAreDecodedAndLaidWhereTheirRowAndColumnSay() throws IOException {
        // The fake add-on decodes each 352-pixel tile as four quarters: red, green, blue and
        // yellow from the top left. The last column and row are padded past the picture.
        MediaTestFiles.useFakeJpegXl(true);
        Context context = ApplicationProvider.getApplicationContext();
        File dng = file(JxlDngFiles.proRawShaped(ExifInterface.ORIENTATION_NORMAL));
        File preview = ImageSources.rawPreview(context, ImageLocation.of(dng));
        assertNotNull(preview);
        Bitmap bitmap = BitmapFactory.decodeFile(preview.getPath());
        assertEquals(2048, bitmap.getWidth());
        assertEquals(1365, bitmap.getHeight());
        int[][] tiles = {{0, 0}, {1, 0}, {5, 0}, {0, 3}, {5, 3}, {2, 2}};
        for (int[] tile : tiles) {
            int left = tile[0] * 352;
            int top = tile[1] * 352;
            String where = "tile " + tile[0] + "," + tile[1];
            assertColor(where + " top left", Color.RED, bitmap.getPixel(left + 60, top + 60));
            assertColor(where + " top right", Color.GREEN,
                    bitmap.getPixel(Math.min(left + 240, 2047), top + 60));
            assertColor(where + " bottom left", Color.BLUE,
                    bitmap.getPixel(left + 60, Math.min(top + 240, 1364)));
        }
        // The edge's padding is left out: the last column shows 288 of its 352 pixels.
        assertColor("last column", Color.GREEN, bitmap.getPixel(2047, 60));
        // Made once, then found again.
        long made = preview.lastModified();
        assertEquals(preview, ImageSources.rawPreview(context, ImageLocation.of(dng)));
        assertEquals(made, preview.lastModified());
    }

    @Test
    public void theRealFileOpensFromItsJpegWithoutAnAddOnThatDevelops() throws IOException {
        Context context = ApplicationProvider.getApplicationContext();
        for (boolean addOn : new boolean[] {false, true}) {
            if (addOn) {
                MediaTestFiles.useOldFakeJpegXl();
            } else {
                MediaTestFiles.useFakeJpegXl(false);
            }
            File preview = ImageSources.rawPreview(context, ImageLocation.of(
                    file(JxlDngFiles.real())));
            assertNotNull(preview);
            byte[] copied = Files.readAllBytes(preview.toPath());
            assertEquals(43513, copied.length);
            assertArrayEquals(new int[] {1024, 683}, RawPreview.jpegSize(copied));
        }
    }

    /** A JPEG's pixel is close to a colour, allowing for its loss. */
    private static void assertColor(String message, int expected, int actual) {
        int tolerance = 40;
        assertTrue(message + ": " + Integer.toHexString(actual),
                Math.abs(Color.red(expected) - Color.red(actual)) <= tolerance
                        && Math.abs(Color.green(expected) - Color.green(actual)) <= tolerance
                        && Math.abs(Color.blue(expected) - Color.blue(actual)) <= tolerance);
    }
}
