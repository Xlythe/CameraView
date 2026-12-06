package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Color;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;

/**
 * What a look does to a picture: the grade in its order, baked into the table the preview reads,
 * the vignette's shape, and grain that is film-like rather than noise.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class LookTest {
    private static final float TOLERANCE = 1e-4f;

    @Test
    public void aLookWithNothingSetChangesNothing() {
        Bitmap picture = gradient(40, 30);
        int[] before = pixels(picture);

        new Look.Builder().build().apply(picture);

        assertArrayEquals(before, pixels(picture));
    }

    /** Matrix, then curve, then table: each order gives a different answer here. */
    @Test
    public void theGradeIsTheMatrixThenTheCurveThenTheTable() throws IOException {
        Look look = new Look.Builder()
                // Adds 0.2.
                .setColorMatrix(ColorMatrix.brightness(0.2f))
                // Halves.
                .setToneCurve(new ToneCurve.Builder().setMaster(0, 0, 1, 0.5f).build())
                // Squares, by a 1D table fine enough to be exact at these points.
                .setLut(ColorLutTest.cube(squares1d()))
                .build();

        float[] graded = look.grade(new float[] {0.3f, 0.3f, 0.3f});

        // 0.3 + 0.2 = 0.5, halved is 0.25, squared is 0.0625.
        assertEquals(0.0625f, graded[0], 1e-3f);
    }

    /** The table holds the grade exactly at its samples, red changing fastest. */
    @Test
    public void theTableHoldsTheGradeAtEachSample() {
        Look look = new Look.Builder().setColorMatrix(ColorMatrix.sepia()).build();
        float[] table = look.table();
        int size = Look.TABLE_SIZE;
        assertEquals(size * size * size * 3, table.length);
        int red = 30;
        int green = 4;
        int blue = 17;
        float[] lattice = {red / (size - 1f), green / (size - 1f), blue / (size - 1f)};
        float[] expected = look.grade(lattice);
        int at = ColorLut.index(size, red, green, blue);
        assertArrayEquals(expected, new float[] {table[at], table[at + 1], table[at + 2]},
                TOLERANCE);
    }

    /**
     * Between samples the table is close to the grade: within two levels of 8-bit colour, the
     * most a grade loses where it runs out of gamut and is clipped between two samples.
     */
    @Test
    public void theTableIsCloseToTheGradeBetweenSamples() {
        Look look = new Look.Builder().setToneCurve(ToneCurve.contrast(1))
                .setColorMatrix(ColorMatrix.saturation(1.4f)).build();
        float[] table = look.table();
        for (float value = 0.013f; value < 1; value += 0.071f) {
            float[] rgb = {value, 1 - value, value * value};
            float[] direct = look.grade(rgb);
            float[] baked = ColorLut.trilinear(table, Look.TABLE_SIZE, rgb[0], rgb[1], rgb[2]);
            assertArrayEquals(direct, baked, 2 / 255f);
        }
    }

    @Test
    public void intensityMixesTheGradeWithTheOriginal() {
        float[] grey = ColorMatrix.grayscale();
        Look full = new Look.Builder().setColorMatrix(grey).build();
        Look half = new Look.Builder(full).setIntensity(0.5f).build();
        Look none = new Look.Builder(full).setIntensity(0).build();
        float[] red = {1, 0, 0};

        float[] graded = ColorLut.trilinear(full.table(), Look.TABLE_SIZE, 1, 0, 0);
        float[] halfway = ColorLut.trilinear(half.table(), Look.TABLE_SIZE, 1, 0, 0);
        for (int channel = 0; channel < 3; channel++) {
            assertEquals((red[channel] + graded[channel]) / 2, halfway[channel], TOLERANCE);
        }
        assertFalse("no intensity is no grade", none.hasGrade());
    }

    @Test
    public void aVignetteDarkensTheCornersAndLeavesTheCentre() {
        Bitmap picture = solid(101, 61, Color.rgb(200, 200, 200));

        new Look.Builder().setVignette(0.5f, 0.3f).build().apply(picture);

        assertEquals("the centre is untouched", 200, Color.red(picture.getPixel(50, 30)));
        int corner = Color.red(picture.getPixel(0, 0));
        assertEquals("a corner is about half as bright", 100, corner, 4);
        assertEquals("every corner alike", corner, Color.red(picture.getPixel(100, 0)));
        assertEquals(corner, Color.red(picture.getPixel(0, 60)));
        assertEquals(corner, Color.red(picture.getPixel(100, 60)));
        assertTrue("darker towards the corner",
                Color.red(picture.getPixel(20, 12)) > corner);
    }

    /** A circle in the picture's proportions: as far along either side, as dark. */
    @Test
    public void aVignetteIsRoundInThePicturesOwnProportions() {
        float across = Look.vignette(100 + 70, 50, 200, 100, 0.2f);
        float down = Look.vignette(100, 50 + 70, 200, 100, 0.2f);
        assertEquals(across, down, TOLERANCE);
        assertEquals("nothing inside the start", 0, Look.vignette(100, 50, 200, 100, 0.2f),
                TOLERANCE);
        assertEquals("all of it at a corner", 1, Look.vignette(0, 0, 200, 100, 0.2f), TOLERANCE);
    }

    @Test
    public void grainIsTheSameEachTimeAndCentredOnTheOriginal() {
        Look look = new Look.Builder().setGrain(1, 0).build();
        Bitmap first = solid(64, 64, Color.rgb(128, 128, 128));
        Bitmap second = solid(64, 64, Color.rgb(128, 128, 128));

        look.apply(first);
        look.apply(second);

        assertArrayEquals("the same picture gets the same grain", pixels(first), pixels(second));
        int[] pixels = pixels(first);
        double sum = 0;
        double squares = 0;
        for (int pixel : pixels) {
            int red = Color.red(pixel);
            assertEquals("monochrome grain", red, Color.green(pixel));
            assertEquals(red, Color.blue(pixel));
            sum += red;
            squares += red * red;
        }
        double mean = sum / pixels.length;
        double deviation = Math.sqrt(squares / pixels.length - mean * mean);
        assertEquals("grain neither brightens nor darkens", 128, mean, 3);
        assertTrue("but it is there: " + deviation, deviation > 5);
        assertTrue("and no stronger than it should be: " + deviation,
                deviation < Look.GRAIN_STRENGTH * 255);
    }

    /** Like film's: none in pure black or pure white, most in the mid-tones. */
    @Test
    public void grainLeavesBlackAndWhiteAlone() {
        Look look = new Look.Builder().setGrain(1, 0).build();
        Bitmap black = solid(16, 16, Color.BLACK);
        Bitmap white = solid(16, 16, Color.WHITE);
        int[] blackBefore = pixels(black);
        int[] whiteBefore = pixels(white);

        look.apply(black);
        look.apply(white);

        assertArrayEquals(blackBefore, pixels(black));
        assertArrayEquals(whiteBefore, pixels(white));
    }

    /** Larger grain changes less from one pixel to the next. */
    @Test
    public void largerGrainIsSmoother() {
        Bitmap fine = solid(200, 200, Color.rgb(128, 128, 128));
        Bitmap coarse = solid(200, 200, Color.rgb(128, 128, 128));

        new Look.Builder().setGrain(1, 0).build().apply(fine);
        new Look.Builder().setGrain(1, 0.05f).build().apply(coarse);

        assertTrue(neighbourDifference(coarse) * 3 < neighbourDifference(fine));
    }

    @Test
    public void alphaIsLeftAlone() {
        Bitmap picture = solid(10, 10, Color.argb(77, 120, 60, 30));

        new Look.Builder().setColorMatrix(ColorMatrix.invert()).setVignette(1, 0).build()
                .apply(picture);

        assertEquals(77, Color.alpha(picture.getPixel(5, 5)));
        assertEquals(77, Color.alpha(picture.getPixel(0, 0)));
    }

    /** The CPU and the shader hash cells the same way, so the grain has the same character. */
    @Test
    public void noiseIsSmoothBetweenCellsAndEvenAcrossThem() {
        assertEquals("a cell's corner is its own value",
                Look.hash(3, 4, 0), Look.noise(3 * 8, 4 * 8, 8, 0), TOLERANCE);
        float sum = 0;
        for (int i = 0; i < 1000; i++) {
            float value = Look.hash(i, i * 7, 1.5f);
            assertTrue(value >= -1 && value <= 1);
            sum += value;
        }
        assertEquals("as much below as above", 0, sum / 1000, 0.1f);
    }

    @Test
    public void settingsOutOfRangeAreRefused() {
        Look.Builder builder = new Look.Builder();
        assertThrows(IllegalArgumentException.class, () -> builder.setIntensity(1.5f));
        assertThrows(IllegalArgumentException.class, () -> builder.setVignette(0.5f, 1));
        assertThrows(IllegalArgumentException.class, () -> builder.setVignette(-0.1f, 0.5f));
        assertThrows(IllegalArgumentException.class, () -> builder.setGrain(0.5f, 0.1f));
        assertThrows(IllegalArgumentException.class, () -> builder.setGrain(Float.NaN, 0f));
        assertThrows(IllegalArgumentException.class,
                () -> builder.setColorMatrix(new float[9]));
    }

    @Test
    public void looksWithTheSameSettingsAreEqual() {
        Look a = new Look.Builder().setColorMatrix(ColorMatrix.sepia())
                .setToneCurve(ToneCurve.fade(0.3f)).setVignette(0.2f, 0.4f).setGrain(0.3f, 0.01f)
                .build();
        Look b = new Look.Builder(a).build();
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a, new Look.Builder(a).setIntensity(0.5f).build());
        assertNotEquals(a, new Look.Builder(a).setToneCurve(null).build());
    }

    /** A 1D table of 1001 samples, each the square of where it is. */
    /** A light glows red-orange around itself, and the dark far from it stays dark. */
    @Test
    public void halationGlowsWarmAroundALight() {
        Bitmap picture = solid(96, 96, Color.BLACK);
        paintSquare(picture, 44, 44, 8, Color.WHITE);

        new Look.Builder().setHalation(1f, 0.1f).build().apply(picture);

        int near = picture.getPixel(56, 48);
        assertTrue("a glow beside the light: " + Integer.toHexString(near), Color.red(near) > 20);
        assertTrue("warm: red over green over blue", Color.red(near) > Color.green(near)
                && Color.green(near) > Color.blue(near));
        assertEquals("the far corner stays black", Color.BLACK, picture.getPixel(2, 2));
        assertEquals("the light stays white", Color.WHITE, picture.getPixel(48, 48));
    }

    /** Nothing bright, nothing glows: a mid-grey picture comes out as it went in. */
    @Test
    public void withoutHighlightsHalationChangesNothing() {
        Bitmap picture = solid(40, 30, Color.rgb(128, 128, 128));
        int[] before = pixels(picture);

        new Look.Builder().setHalation(1f, 0.05f).build().apply(picture);

        assertArrayEquals(before, pixels(picture));
    }

    /** The intensity scales the halation with the rest of the look. */
    @Test
    public void halationFollowsTheIntensity() {
        Bitmap full = solid(96, 96, Color.BLACK);
        paintSquare(full, 44, 44, 8, Color.WHITE);
        Bitmap half = full.copy(Bitmap.Config.ARGB_8888, true);
        Look look = new Look.Builder().setHalation(1f, 0.1f).build();

        look.apply(full);
        new Look.Builder(look).setIntensity(0.5f).build().apply(half);

        assertEquals(Color.red(full.getPixel(56, 48)) / 2f, Color.red(half.getPixel(56, 48)), 2);
    }

    /**
     * A light a couple of pixels across counts the same wherever it falls in a texel of the
     * highlight map, so it glows on every frame rather than flickering as it moves.
     */
    @Test
    public void aSmallLightCountsTheSameAnywhereInItsTexel() {
        float first = 0;
        for (int offset = 0; offset < Look.HALATION_SCALE; offset += 2) {
            Bitmap picture = solid(32, 32, Color.BLACK);
            paintSquare(picture, 8 + offset, 8 + offset, 2, Color.WHITE);
            float[] map = Look.highlights(picture);
            assertEquals(16, map.length);
            float texel = map[1 * 4 + 1];
            if (offset == 0) {
                first = texel;
                assertEquals("its share of the texel", 4f / 64f, texel, 1e-4f);
            }
            assertEquals("at offset " + offset, first, texel, 1e-4f);
        }
    }

    /** The glow is strongest on the light and falls away from it. */
    @Test
    public void theGlowFallsAwayFromTheLight() {
        Bitmap picture = solid(128, 128, Color.BLACK);
        paintSquare(picture, 60, 60, 8, Color.WHITE);
        Look.Glow glow = new Look.Builder().setHalation(1f, 0.1f).build().glow(picture);

        float centre = glow.at(64, 64);
        float near = glow.at(72, 64);
        float far = glow.at(84, 64);
        assertTrue(centre > near);
        assertTrue(near > far);
        assertEquals("nothing past the disc", 0f, glow.at(110, 64), 1e-4f);
    }

    @Test
    public void halationIsPartOfTheLook() {
        Look plain = new Look.Builder().build();
        Look halated = new Look.Builder().setHalation(0.5f, 0.03f).build();
        assertNotEquals(plain, halated);
        assertEquals(halated, new Look.Builder(halated).build());
        assertEquals(halated.hashCode(), new Look.Builder(halated).build().hashCode());
        assertEquals(0.5f, halated.getHalationAmount(), TOLERANCE);
        assertEquals(0.03f, halated.getHalationSize(), TOLERANCE);
        assertThrows(IllegalArgumentException.class,
                () -> new Look.Builder().setHalation(1.5f, 0.02f));
        assertThrows(IllegalArgumentException.class,
                () -> new Look.Builder().setHalation(0.5f, 0.2f));
    }

    private static void paintSquare(Bitmap bitmap, int left, int top, int side, int color) {
        for (int y = top; y < top + side; y++) {
            for (int x = left; x < left + side; x++) {
                bitmap.setPixel(x, y, color);
            }
        }
    }

    private static String squares1d() {
        StringBuilder text = new StringBuilder("LUT_1D_SIZE 1001\n");
        for (int i = 0; i <= 1000; i++) {
            float value = i / 1000f;
            float square = value * value;
            text.append(square).append(' ').append(square).append(' ').append(square)
                    .append('\n');
        }
        return text.toString();
    }

    private static double neighbourDifference(Bitmap bitmap) {
        int[] pixels = pixels(bitmap);
        int width = bitmap.getWidth();
        double total = 0;
        int count = 0;
        for (int i = 0; i + 1 < pixels.length; i++) {
            if ((i + 1) % width == 0) {
                continue;
            }
            total += Math.abs(Color.red(pixels[i]) - Color.red(pixels[i + 1]));
            count++;
        }
        return total / count;
    }

    private static Bitmap solid(int width, int height, int color) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(color);
        return bitmap;
    }

    /** A picture with every level of red across it and green down it. */
    private static Bitmap gradient(int width, int height) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                bitmap.setPixel(x, y, Color.rgb(x * 255 / (width - 1), y * 255 / (height - 1),
                        90));
            }
        }
        return bitmap;
    }

    private static int[] pixels(Bitmap bitmap) {
        int[] pixels = new int[bitmap.getWidth() * bitmap.getHeight()];
        bitmap.getPixels(pixels, 0, bitmap.getWidth(), 0, 0, bitmap.getWidth(),
                bitmap.getHeight());
        return pixels;
    }
}
