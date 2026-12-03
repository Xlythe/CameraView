package com.xlythe.view.camera.viewer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;

import androidx.exifinterface.media.ExifInterface;
import androidx.test.core.app.ApplicationProvider;

import com.xlythe.view.camera.FakeJxlCodec;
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
import java.util.List;

/**
 * Developing a DNG's JPEG XL CFA raw, from the real Lightroom file with its CFA raw re-encoded
 * losslessly in JPEG XL: the layout and recipe from its tags, when the CFA raw is chosen over the
 * file's other images, and how its tiles are handed to the add-on. The add-on is a fake that
 * develops each tile in one colour by its place in the list. Native graphics, so the pixels are
 * real.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class CfaRawsTest {
    /** Where the CFA raw's IFD starts. */
    private static final int CFA_IFD = JxlDngFiles.SUB_IFDS[0];

    /** Where the 512x341 linear raw's IFD starts. */
    private static final int SMALL_LINEAR_RAW_IFD = JxlDngFiles.SUB_IFDS[4];

    /**
     * The white-balanced camera to linear sRGB matrix for the fixture, by rows, from the numpy
     * reference (proof/dng-jxl/scripts/develop_cfa_ref.py): Stage A's matrix times AsShotNeutral
     * 0.51665, 1, 0.566372, column by column.
     */
    private static final double[] MATRIX = {
            1.1681397, -0.3435059, 0.2845973,
            0.0865500, 1.0868286, -0.0635758,
            0.2088275, -0.1376097, 1.0385858};

    private Context mContext;

    @Before
    public void setUp() {
        mContext = ApplicationProvider.getApplicationContext();
        MediaTestFiles.useFakeJpegXl(false);
        FakeJxlCodec.cfaTileReads = new int[0];
        FakeJxlCodec.failCfa = false;
    }

    @After
    public void tearDown() {
        MediaTestFiles.useFakeJpegXl(false);
        FakeJxlCodec.failCfa = false;
    }

    private static File file(byte[] bytes) throws IOException {
        File file = File.createTempFile("cfa", ".dng");
        file.deleteOnExit();
        Files.write(file.toPath(), bytes);
        return file;
    }

    /** The CFA raw of a file, whether or not it would be chosen. */
    private static RawPreview.Found cfaRaw(byte[] bytes) throws IOException {
        try (FileInputStream in = new FileInputStream(file(bytes))) {
            for (RawPreview.Found found : RawPreview.candidates(in.getChannel(), true, true,
                    true)) {
                if (found.cfaRaw) {
                    return found;
                }
            }
        }
        throw new AssertionError("No JPEG XL CFA raw");
    }

    private static CfaRaws.Recipe recipe(byte[] bytes) throws IOException {
        RawPreview.Found raw = cfaRaw(bytes);
        try (FileInputStream in = new FileInputStream(file(bytes))) {
            return CfaRaws.recipe(in.getChannel(), raw);
        }
    }

    private static List<RawPreview.Found> choices(byte[] bytes, boolean linear, boolean cfa)
            throws IOException {
        try (FileInputStream in = new FileInputStream(file(bytes))) {
            return RawPreview.choices(in.getChannel(), true, linear, cfa);
        }
    }

    @Test
    public void theCfaRawIsFoundWithItsCrop() throws IOException {
        RawPreview.Found raw = cfaRaw(JxlDngFiles.cfa());
        assertTrue(raw.jpegXl);
        assertFalse(raw.linearRaw);
        assertEquals(CFA_IFD, raw.ifd);
        // 512x512 in four 256-pixel tiles; ActiveArea all of it, DefaultCropOrigin 12, 12 and
        // DefaultCropSize 488, 488.
        assertEquals(512, raw.imageWidth);
        assertEquals(512, raw.imageHeight);
        assertEquals(256, raw.pieceWidth);
        assertEquals(256, raw.pieceHeight);
        assertEquals(4, raw.pieceOffsets.length);
        assertEquals(12, raw.left);
        assertEquals(12, raw.top);
        assertEquals(488, raw.width);
        assertEquals(488, raw.height);
    }

    @Test
    public void theLayoutAndRecipeFollowTheFixturesTags() throws IOException {
        CfaRaws.Recipe recipe = recipe(JxlDngFiles.cfa());
        assertArrayEquals(new int[] {512, 512, 256, 256, 0, 0, 512, 512, 12, 12, 500, 500,
                0, 1, 1, 2}, recipe.layout);
        float[] numbers = recipe.numbers;
        assertEquals(CfaRaws.RECIPE_TONE + LinearRaws.TONE_SIZE, numbers.length);
        for (int site = 0; site < 4; site++) {
            assertEquals(2047, numbers[CfaRaws.RECIPE_BLACK + site], 0);
        }
        // 1 / (15100 - 2047).
        assertEquals(7.661074e-5, numbers[CfaRaws.RECIPE_SCALE], 1e-11);
        // 1 / AsShotNeutral at red, green, green and blue.
        assertEquals(1.9355463, numbers[CfaRaws.RECIPE_GAINS], 1e-6);
        assertEquals(1, numbers[CfaRaws.RECIPE_GAINS + 1], 1e-7);
        assertEquals(1, numbers[CfaRaws.RECIPE_GAINS + 2], 1e-7);
        assertEquals(1.765624, numbers[CfaRaws.RECIPE_GAINS + 3], 1e-6);
        // No opcodes: the polynomial leaves each sample as it is.
        for (int k = 0; k < LinearRaws.POLYNOMIAL_TERMS; k++) {
            assertEquals(k == 1 ? 1 : 0, numbers[CfaRaws.RECIPE_POLYNOMIAL + k], 0);
        }
        for (int i = 0; i < 9; i++) {
            assertEquals("matrix " + i, MATRIX[i], numbers[CfaRaws.RECIPE_MATRIX + i], 1e-5);
        }
        // White balanced, the camera's neutral is 1, 1, 1, which becomes grey 0.15 stops up.
        for (int row = 0; row < 3; row++) {
            double grey = 0;
            for (int column = 0; column < 3; column++) {
                grey += numbers[CfaRaws.RECIPE_MATRIX + row * 3 + column];
            }
            assertEquals("row " + row, Math.pow(2, 0.15), grey, 1e-3);
        }
        // The linear raw's tone table.
        float[] tone = new float[LinearRaws.TONE_SIZE];
        LinearRaws.toneTable(tone, 0);
        for (int i = 0; i < tone.length; i++) {
            assertEquals(tone[i], numbers[CfaRaws.RECIPE_TONE + i], 0);
        }
    }

    @Test
    public void aBlackLevelPatternGoesToItsSites() throws IOException {
        float[] numbers = recipe(JxlDngFiles.cfaMainBlackPattern()).numbers;
        assertEquals(2000, numbers[CfaRaws.RECIPE_BLACK], 0);
        assertEquals(2047, numbers[CfaRaws.RECIPE_BLACK + 1], 0);
        assertEquals(2100, numbers[CfaRaws.RECIPE_BLACK + 2], 0);
        assertEquals(2047, numbers[CfaRaws.RECIPE_BLACK + 3], 0);
        // Scaled from the largest black level, as the DNG SDK scales.
        assertEquals(1.0 / (15100 - 2100), numbers[CfaRaws.RECIPE_SCALE], 1e-11);
    }

    @Test
    public void anOddCropMovesThePartShown() throws IOException {
        RawPreview.Found raw = cfaRaw(JxlDngFiles.cfaMainOddCrop());
        assertEquals(13, raw.left);
        assertEquals(15, raw.top);
        assertEquals(488, raw.width);
        assertEquals(488, raw.height);
        int[] layout = recipe(JxlDngFiles.cfaMainOddCrop()).layout;
        assertEquals(15, layout[CfaRaws.LAYOUT_CROP]);
        assertEquals(13, layout[CfaRaws.LAYOUT_CROP + 1]);
        assertEquals(503, layout[CfaRaws.LAYOUT_CROP + 2]);
        assertEquals(501, layout[CfaRaws.LAYOUT_CROP + 3]);
    }

    @Test
    public void whatTheDevelopmentDoesNotFollowIsRefused() {
        assertThrows(IOException.class, () -> recipe(JxlDngFiles.cfaMainNotBayer()));
        assertThrows(IOException.class, () -> recipe(JxlDngFiles.cfaMainStretched()));
    }

    @Test
    public void bayerPatternsAreTheOnesDemosaiced() {
        assertTrue(CfaRaws.isBayer(new int[] {0, 1, 1, 2}));
        assertTrue(CfaRaws.isBayer(new int[] {2, 1, 1, 0}));
        assertTrue(CfaRaws.isBayer(new int[] {1, 0, 2, 1}));
        assertTrue(CfaRaws.isBayer(new int[] {1, 2, 0, 1}));
        assertFalse(CfaRaws.isBayer(new int[] {1, 1, 0, 2}));
        assertFalse(CfaRaws.isBayer(new int[] {0, 1, 1, 0}));
        assertFalse(CfaRaws.isBayer(new int[] {1, 0, 0, 1}));
        assertFalse(CfaRaws.isBayer(new int[] {0, 1, 1, 3}));
    }

    @Test
    public void theShownPartIsTheDefaultCropInsideTheActiveArea() {
        // The uncut file's CFA raw.
        assertArrayEquals(new int[] {84, 50, 5472, 3648}, RawPreview.shown(5568, 3708,
                new double[] {38, 72, 3708, 5568}, new double[] {12, 12},
                new double[] {5472, 3648}));
        // Without tags, all of it; a crop past the active area, cut to it.
        assertArrayEquals(new int[] {0, 0, 640, 480},
                RawPreview.shown(640, 480, null, null, null));
        assertArrayEquals(new int[] {10, 4, 630, 476}, RawPreview.shown(640, 480,
                new double[] {4, 0, 480, 640}, new double[] {10, 0}, new double[] {900, 900}));
        // Fractions round to whole pixels.
        assertArrayEquals(new int[] {13, 8, 100, 50}, RawPreview.shown(640, 480, null,
                new double[] {12.5, 7.5}, new double[] {99.6, 50.2}));
        // Nonsense.
        assertNull(RawPreview.shown(640, 480, new double[] {0, 0, 481, 640}, null, null));
        assertNull(RawPreview.shown(640, 480, null, new double[] {640, 0}, null));
        assertNull(RawPreview.shown(640, 480, null, new double[] {-1, 0}, null));
    }

    @Test
    public void aCfaRawIsChosenWhereItIsTheLargestAndTheAddOnDemosaics() throws IOException {
        // The real file: its 488x488 CFA raw is smaller than its 1024x683 JPEG, so the 2048x1365
        // linear raw is shown.
        List<RawPreview.Found> choices = choices(JxlDngFiles.cfa(), true, true);
        assertEquals(2, choices.size());
        assertTrue(choices.get(0).linearRaw);
        assertEquals(2048, choices.get(0).width);
        assertEquals(1024, choices.get(1).width);
        // Without the JPEG and the 2048x1365 linear raw, the CFA raw is the largest, then the
        // linear raws by size; there is no rendered preview.
        byte[] main = JxlDngFiles.cfaMain(ExifInterface.ORIENTATION_NORMAL);
        choices = choices(main, true, true);
        assertEquals(3, choices.size());
        assertTrue(choices.get(0).cfaRaw);
        assertEquals(488, choices.get(0).width);
        assertEquals(SMALL_LINEAR_RAW_IFD, choices.get(1).ifd);
        assertEquals(512, choices.get(1).width);
        assertEquals(256, choices.get(2).width);
        // An add-on that doesn't demosaic: the linear raws alone.
        choices = choices(main, true, false);
        assertEquals(2, choices.size());
        assertEquals(SMALL_LINEAR_RAW_IFD, choices.get(0).ifd);
    }

    @Test
    public void theTilesAreHandedOverOnceInOrderAndCroppedAsShown() throws IOException {
        MediaTestFiles.useFakeJpegXl(true);
        File dng = file(JxlDngFiles.cfaMain(ExifInterface.ORIENTATION_NORMAL));
        assertArrayEquals(new int[] {488, 488, 0},
                ImageSources.previewSize(mContext, ImageLocation.of(dng)));
        File developed = ImageSources.rawPreview(mContext, ImageLocation.of(dng));
        assertNotNull(developed);
        assertArrayEquals(new int[] {1, 1, 1, 1}, FakeJxlCodec.cfaTileReads);
        Bitmap bitmap = BitmapFactory.decodeFile(developed.getPath());
        assertEquals(488, bitmap.getWidth());
        assertEquals(488, bitmap.getHeight());
        // The tiles meet 256 - 12 = 244 pixels in, across and down.
        assertColor("tile 0", Color.RED, bitmap.getPixel(230, 230));
        assertColor("tile 1", Color.GREEN, bitmap.getPixel(258, 230));
        assertColor("tile 2", Color.BLUE, bitmap.getPixel(230, 258));
        assertColor("tile 3", Color.WHITE, bitmap.getPixel(258, 258));
    }

    @Test
    public void aSampleSizeCountsFromTheCropsTopLeft() throws IOException {
        MediaTestFiles.useFakeJpegXl(true);
        byte[] bytes = JxlDngFiles.cfaMainOddCrop();
        RawPreview.Found raw = cfaRaw(bytes);
        try (FileInputStream in = new FileInputStream(file(bytes))) {
            Bitmap half = JxlTiles.developCfa(in.getChannel(), raw,
                    CfaRaws.recipe(in.getChannel(), raw), 2);
            assertEquals(244, half.getWidth());
            assertEquals(244, half.getHeight());
            // Across, 13 + 2 * 121 = 255 is the first tile's last column and 13 + 2 * 122 = 257
            // the next tile's; down, 15 + 2 * 120 = 255 and 15 + 2 * 121 = 257.
            assertEquals(Color.RED, half.getPixel(121, 120));
            assertEquals(Color.GREEN, half.getPixel(122, 120));
            assertEquals(Color.BLUE, half.getPixel(121, 121));
            assertEquals(Color.WHITE, half.getPixel(122, 121));
        }
    }

    @Test
    public void aCfaRawTheDevelopmentDoesNotFollowGivesWayToTheNextLargest() throws IOException {
        MediaTestFiles.useFakeJpegXl(true);
        for (byte[] bytes : new byte[][] {JxlDngFiles.cfaMainNotBayer(),
                JxlDngFiles.cfaMainStretched()}) {
            File dng = file(bytes);
            assertArrayEquals(new int[] {512, 341, 0},
                    ImageSources.previewSize(mContext, ImageLocation.of(dng)));
            File developed = ImageSources.rawPreview(mContext, ImageLocation.of(dng));
            assertArrayEquals(new int[] {512, 341},
                    RawPreview.jpegSize(Files.readAllBytes(developed.toPath())));
        }
    }

    @Test
    public void aCfaRawTheAddOnFailsToDevelopGivesWayToTheNextLargest() throws IOException {
        MediaTestFiles.useFakeJpegXl(true);
        FakeJxlCodec.failCfa = true;
        File dng = file(JxlDngFiles.cfaMain(ExifInterface.ORIENTATION_NORMAL));
        File developed = ImageSources.rawPreview(mContext, ImageLocation.of(dng));
        assertArrayEquals(new int[] {512, 341},
                RawPreview.jpegSize(Files.readAllBytes(developed.toPath())));
    }

    @Test
    public void anAddOnThatDoesNotDemosaicShowsTheLinearRawOrNothing() throws IOException {
        File dng = file(JxlDngFiles.cfaMain(ExifInterface.ORIENTATION_NORMAL));
        MediaTestFiles.useLinearOnlyFakeJpegXl();
        assertArrayEquals(new int[] {512, 341, 0},
                ImageSources.previewSize(mContext, ImageLocation.of(dng)));
        // One that only decodes finds no rendered preview here at all.
        MediaTestFiles.useOldFakeJpegXl();
        assertNull(ImageSources.previewSize(mContext, ImageLocation.of(dng)));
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
