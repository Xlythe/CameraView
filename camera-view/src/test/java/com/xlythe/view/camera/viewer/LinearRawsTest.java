package com.xlythe.view.camera.viewer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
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
 * Developing a DNG's JPEG XL linear raw, from the real Lightroom file: the recipe's numbers from
 * its tags, which linear raw is chosen over which preview, and how the developed tiles are laid
 * together. The add-on is a fake that develops each tile as four coloured quarters. Native
 * graphics, so the pixels are real.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class LinearRawsTest {
    /** Where the 2048x1365 linear raw's IFD starts. */
    private static final int LINEAR_RAW_IFD = JxlDngFiles.SUB_IFDS[3];

    /** Where the 688x736 enhanced linear raw's IFD starts. */
    private static final int ENHANCED_IFD = JxlDngFiles.SUB_IFDS[1];

    /**
     * The camera to linear sRGB matrix for the fixture, by rows, from the numpy reference
     * (proof/dng-jxl/scripts/develop_ref.py), which works it out from the same tags apart from
     * this code: the white AsShotNeutral 0.51665, 1, 0.566372 stands for, about 4960 K, weighs
     * the standard light A calibration 0.2426 and the D65 one 0.7574 by inverse temperature;
     * then the forward matrices so weighed, Bradford D50 to D65, and BaselineExposure 0.15.
     */
    private static final double[] MATRIX = {
            2.2609885, -0.3435059, 0.5024918,
            0.1675216, 1.0868286, -0.1122510,
            0.4041952, -0.1376097, 1.8337520};

    @Before
    public void setUp() {
        MediaTestFiles.useFakeJpegXl(false);
    }

    @After
    public void tearDown() {
        MediaTestFiles.useFakeJpegXl(false);
    }

    private static File file(byte[] bytes) throws IOException {
        File file = File.createTempFile("linear", ".dng");
        file.deleteOnExit();
        Files.write(file.toPath(), bytes);
        return file;
    }

    private static RawPreview.Found find(byte[] bytes, boolean develop) throws IOException {
        try (FileInputStream in = new FileInputStream(file(bytes))) {
            return RawPreview.find(in.getChannel(), true, develop, false);
        }
    }

    private static float[] recipe(byte[] bytes, RawPreview.Found raw) throws IOException {
        try (FileInputStream in = new FileInputStream(file(bytes))) {
            return LinearRaws.recipe(in.getChannel(), raw);
        }
    }

    @Test
    public void theRecipeFollowsTheFixturesTags() throws IOException {
        byte[] real = JxlDngFiles.real();
        RawPreview.Found raw = find(real, true);
        float[] recipe = recipe(real, raw);
        assertEquals(LinearRaws.RECIPE_TONE + LinearRaws.TONE_SIZE, recipe.length);
        // No BlackLevel or WhiteLevel: 0 and 65535, its 16 bits' largest value, which the add-on
        // decodes as 1.
        for (int plane = 0; plane < 3; plane++) {
            assertEquals(1, recipe[LinearRaws.RECIPE_SCALE + plane], 1e-6);
            assertEquals(0, recipe[LinearRaws.RECIPE_OFFSET + plane], 1e-6);
        }
        // OpcodeList2's three MapPolynomials, of degree 3, one a plane.
        double[][] polynomials = {
                {0.0017828458456161666, 0.01418443628532594, 0, 0.21276654427988909},
                {0.004324725071049071, 0.032631815854971664, 0, 0.489477237824575},
                {0.003124393214594644, 0.02325973945737939, 0, 0.3488960918606908}};
        for (int plane = 0; plane < 3; plane++) {
            for (int k = 0; k < LinearRaws.POLYNOMIAL_TERMS; k++) {
                assertEquals("plane " + plane + " term " + k, k < 4 ? polynomials[plane][k] : 0,
                        recipe[LinearRaws.RECIPE_POLYNOMIALS
                                + plane * LinearRaws.POLYNOMIAL_TERMS + k], 1e-7);
            }
        }
        for (int i = 0; i < 9; i++) {
            assertEquals("matrix " + i, MATRIX[i], recipe[LinearRaws.RECIPE_MATRIX + i], 1e-5);
        }
        // By hand: the camera's neutral, scaled so green is 1, becomes grey 0.15 stops above 1.
        // ForwardMatrix2's rows sum to D50's white within 1e-4, so the three agree within 1e-3.
        double[] neutral = {0.51665, 1, 0.566372};
        for (int row = 0; row < 3; row++) {
            double grey = 0;
            for (int column = 0; column < 3; column++) {
                grey += recipe[LinearRaws.RECIPE_MATRIX + row * 3 + column] * neutral[column];
            }
            assertEquals("row " + row, Math.pow(2, 0.15), grey, 1e-3);
        }
        // The tone table: 0 and 1 stay, and the filmic curve lifts the mid-tones. Linear 0.25
        // (entry 1023 of 4095) comes out at 0.712 in sRGB's encoding, against 0.537 without it.
        assertEquals(0, recipe[LinearRaws.RECIPE_TONE], 1e-7);
        assertEquals(1, recipe[recipe.length - 1], 1e-6);
        assertEquals(0.71189374, recipe[LinearRaws.RECIPE_TONE + 1023], 1e-6);
        assertEquals(0.88952506, recipe[LinearRaws.RECIPE_TONE + 2048], 1e-6);
        for (int i = LinearRaws.RECIPE_TONE + 1; i < recipe.length; i++) {
            assertTrue("rising at " + i, recipe[i] > recipe[i - 1]);
        }
    }

    @Test
    public void theEnhancedRawsBlackLevelIsMappedToZero() throws IOException {
        // The enhanced linear raw: BlackLevel 8884 on all three planes, no opcodes.
        byte[] real = JxlDngFiles.real();
        RawPreview.Found enhanced = new RawPreview.Found(new long[] {754942},
                new long[] {441351}, 688, 736, 688, 736, true, ENHANCED_IFD);
        float[] recipe = recipe(real, enhanced);
        for (int plane = 0; plane < 3; plane++) {
            // 65535 / (65535 - 8884) and -8884 / (65535 - 8884).
            assertEquals(1.1568198, recipe[LinearRaws.RECIPE_SCALE + plane], 1e-6);
            assertEquals(-0.1568198, recipe[LinearRaws.RECIPE_OFFSET + plane], 1e-6);
            int at = LinearRaws.RECIPE_POLYNOMIALS + plane * LinearRaws.POLYNOMIAL_TERMS;
            assertEquals(0, recipe[at], 0);
            assertEquals(1, recipe[at + 1], 0);
            assertEquals(0, recipe[at + 2], 0);
        }
        for (int i = 0; i < 9; i++) {
            assertEquals(MATRIX[i], recipe[LinearRaws.RECIPE_MATRIX + i], 1e-5);
        }
    }

    @Test
    public void aPolynomialOverPartOfThePictureIsNotDeveloped() throws IOException {
        byte[] partial = JxlDngFiles.partialPolynomial();
        RawPreview.Found raw = find(partial, true);
        assertThrows(IOException.class, () -> recipe(partial, raw));
    }

    @Test
    public void aLinearRawLargerThanEveryPreviewIsChosenWhereTheAddOnDevelops()
            throws IOException {
        // The real file: its 2048x1365 reduced-resolution linear raw over its 1024x683 JPEG.
        RawPreview.Found found = find(JxlDngFiles.real(), true);
        assertTrue(found.linearRaw);
        assertTrue(found.jpegXl);
        assertEquals(2048, found.width);
        assertEquals(1365, found.height);
        assertEquals(24, found.pieceOffsets.length);
        assertEquals(LINEAR_RAW_IFD, found.ifd);
        // Where nothing develops, the JPEG.
        found = find(JxlDngFiles.real(), false);
        assertFalse(found.linearRaw);
        assertEquals(1024, found.width);
        // Laid out as ProRAW: the main linear raw, 688x736, is smaller than the 2048x1365 JPEG
        // XL preview, which is the camera's own look, so the preview stays.
        found = find(JxlDngFiles.proRawShaped(ExifInterface.ORIENTATION_NORMAL), true);
        assertFalse(found.linearRaw);
        assertEquals(2048, found.width);
        // The linear raw as the main image is chosen as the reduced-resolution one is.
        found = find(JxlDngFiles.linearRawMain(ExifInterface.ORIENTATION_NORMAL), true);
        assertTrue(found.linearRaw);
        assertEquals(LINEAR_RAW_IFD, found.ifd);
    }

    @Test
    public void theDevelopedTilesAreLaidWhereTheirRowAndColumnSay() throws IOException {
        // The fake develops each 352-pixel tile as four quarters: cyan, magenta, white and black
        // from the top left. The last column and row are padded past the picture.
        MediaTestFiles.useFakeJpegXl(true);
        Context context = ApplicationProvider.getApplicationContext();
        File dng = file(JxlDngFiles.real());
        File developed = ImageSources.rawPreview(context, ImageLocation.of(dng));
        assertNotNull(developed);
        Bitmap bitmap = BitmapFactory.decodeFile(developed.getPath());
        assertEquals(2048, bitmap.getWidth());
        assertEquals(1365, bitmap.getHeight());
        int[][] tiles = {{0, 0}, {1, 0}, {5, 0}, {0, 3}, {5, 3}, {3, 1}};
        for (int[] tile : tiles) {
            int left = tile[0] * 352;
            int top = tile[1] * 352;
            String where = "tile " + tile[0] + "," + tile[1];
            assertColor(where + " top left", Color.CYAN, bitmap.getPixel(left + 60, top + 60));
            assertColor(where + " top right", Color.MAGENTA,
                    bitmap.getPixel(Math.min(left + 240, 2047), top + 60));
            assertColor(where + " bottom left", Color.WHITE,
                    bitmap.getPixel(left + 60, Math.min(top + 240, 1364)));
        }
        assertArrayEquals(new int[] {2048, 1365, 0},
                ImageSources.previewSize(context, ImageLocation.of(dng)));
    }

    @Test
    public void aSampleSizeDevelopsEachTileSmaller() throws IOException {
        MediaTestFiles.useFakeJpegXl(true);
        byte[] real = JxlDngFiles.real();
        File dng = file(real);
        try (FileInputStream in = new FileInputStream(dng)) {
            RawPreview.Found raw = RawPreview.find(in.getChannel(), true, true, false);
            Bitmap half = JxlTiles.develop(in.getChannel(), raw,
                    LinearRaws.recipe(in.getChannel(), raw), 2);
            assertEquals(1024, half.getWidth());
            assertEquals(683, half.getHeight());
            // Tile 1,0 now starts at 176: its quarters at 176 and 264.
            assertColor("tile 1,0 top left", Color.CYAN, half.getPixel(176 + 30, 30));
            assertColor("tile 1,0 top right", Color.MAGENTA, half.getPixel(176 + 120, 30));
            assertColor("tile 0,0 top right", Color.MAGENTA, half.getPixel(170, 30));
            // The last row of tiles, 176 high at this size, is cut at 683.
            assertColor("tile 0,3 top left", Color.CYAN, half.getPixel(30, 528 + 30));
            assertColor("tile 0,3 bottom left", Color.WHITE, half.getPixel(30, 682));
        }
    }

    @Test
    public void aLinearRawsDefaultCropIsWhatIsShown() throws IOException {
        // 2000x1300 from 16 across and 8 down: each 352-pixel tile lands 16 left and 8 up.
        MediaTestFiles.useFakeJpegXl(true);
        Context context = ApplicationProvider.getApplicationContext();
        byte[] cropped = JxlDngFiles.linearRawCropped();
        RawPreview.Found raw = find(cropped, true);
        assertEquals(16, raw.left);
        assertEquals(8, raw.top);
        assertEquals(2048, raw.imageWidth);
        File dng = file(cropped);
        assertArrayEquals(new int[] {2000, 1300, 0},
                ImageSources.previewSize(context, ImageLocation.of(dng)));
        Bitmap bitmap = BitmapFactory.decodeFile(
                ImageSources.rawPreview(context, ImageLocation.of(dng)).getPath());
        assertEquals(2000, bitmap.getWidth());
        assertEquals(1300, bitmap.getHeight());
        assertColor("tile 0,0 top right", Color.MAGENTA, bitmap.getPixel(300, 30));
        assertColor("tile 1,0 top left", Color.CYAN, bitmap.getPixel(336 + 30, 30));
        assertColor("tile 0,0 bottom left", Color.WHITE, bitmap.getPixel(30, 300));
        assertColor("tile 0,1 top left", Color.CYAN, bitmap.getPixel(30, 344 + 30));
    }

    @Test
    public void aLinearRawThatCannotBeDevelopedGivesWayToThePreview() throws IOException {
        MediaTestFiles.useFakeJpegXl(true);
        Context context = ApplicationProvider.getApplicationContext();
        File dng = file(JxlDngFiles.partialPolynomial());
        assertArrayEquals(new int[] {1024, 683, 0},
                ImageSources.previewSize(context, ImageLocation.of(dng)));
        File preview = ImageSources.rawPreview(context, ImageLocation.of(dng));
        assertArrayEquals(new int[] {1024, 683},
                RawPreview.jpegSize(Files.readAllBytes(preview.toPath())));
    }

    @Test
    public void aJpegXlCfaRawShowsItsLinearRawDevelopedOrItsPreview() throws IOException {
        // Its main image, the CFA raw, is JPEG XL now, but its 488x488 crop is smaller than the
        // 1024x683 JPEG, so the largest linear raw is developed, or without that the JPEG shows.
        Context context = ApplicationProvider.getApplicationContext();
        MediaTestFiles.useFakeJpegXl(true);
        File dng = file(JxlDngFiles.cfa());
        assertTrue(ImageSources.isJpegXlRaw(context, ImageLocation.of(dng)));
        assertArrayEquals(new int[] {2048, 1365, 0},
                ImageSources.previewSize(context, ImageLocation.of(dng)));
        MediaTestFiles.useOldFakeJpegXl();
        assertArrayEquals(new int[] {1024, 683, 0},
                ImageSources.previewSize(context, ImageLocation.of(dng)));
    }

    /** A JPEG's pixel is close to a colour, allowing for its loss. */
    private static void assertColor(String message, int expected, int actual) {
        int tolerance = 40;
        assertTrue(message + ": " + Integer.toHexString(actual),
                Math.abs(Color.red(expected) - Color.red(actual)) <= tolerance
                        && Math.abs(Color.green(expected) - Color.green(actual)) <= tolerance
                        && Math.abs(Color.blue(expected) - Color.blue(actual)) <= tolerance);
    }

    /** Robertson's method finds the colour temperatures of the CIE illuminants' whites. */
    @Test
    public void aWhitesTemperatureIsFoundByRobertsonsMethod() {
        assertEquals(6504, LinearRaws.temperatureOf(new double[] {0.31271, 0.32902}), 5);
        assertEquals(2856, LinearRaws.temperatureOf(new double[] {0.44757, 0.40745}), 5);
        assertEquals(5003, LinearRaws.temperatureOf(new double[] {0.34567, 0.35850}), 5);
        assertEquals(2850, LinearRaws.temperature(17), 0);
        assertEquals(6500, LinearRaws.temperature(21), 0);
        assertEquals(0, LinearRaws.temperature(255), 0);
    }
}
