package com.xlythe.view.camera.viewer;

import static com.xlythe.view.camera.viewer.CfaCorrectionsTest.entry;
import static com.xlythe.view.camera.viewer.CfaCorrectionsTest.list;
import static com.xlythe.view.camera.viewer.CfaCorrectionsTest.opcode;
import static com.xlythe.view.camera.viewer.CfaCorrectionsTest.records;
import static com.xlythe.view.camera.viewer.CfaCorrectionsTest.shortEntry;
import static com.xlythe.view.camera.viewer.CfaCorrectionsTest.vignette;
import static com.xlythe.view.camera.viewer.CfaCorrectionsTest.warp;
import static com.xlythe.view.camera.viewer.CfaCorrectionsTest.warp2;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Rect;

import com.xlythe.view.camera.FakeJxlCodec;
import com.xlythe.view.camera.JpegXl;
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
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

/**
 * The corrections a JPEG XL linear raw is developed with: its interleaving and opcodes, read from
 * the real fixture's 2048x1365 linear raw with entries added to its IFD, laid out as the add-on
 * reads them; what an add-on that doesn't correct linear raws does instead; and how a corrected
 * one is handed to the add-on, whole and by region. The add-on is the fake, which develops each
 * pixel in the colour of the tile under it.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class LinearCorrectionsTest {
    /** The DNG tags of the three opcode lists. */
    private static final int LIST_1 = 51008;
    private static final int LIST_2 = 51009;
    private static final int LIST_3 = 51022;

    /** The linear raw's width, height and tile side. */
    private static final int WIDTH = 2048;
    private static final int HEIGHT = 1365;
    private static final int TILE = 352;

    @Before
    public void setUp() {
        MediaTestFiles.useFakeJpegXl(true);
        FakeJxlCodec.lastLinearCorrections = null;
        FakeJxlCodec.lastLinearLayout = null;
        FakeJxlCodec.correctedLinearDevelopments = 0;
        FakeJxlCodec.linearTileReads = new int[0];
    }

    @After
    public void tearDown() {
        MediaTestFiles.useFakeJpegXl(false);
    }

    /** A MapPolynomial over the whole raw, of some planes. */
    private static byte[] polynomial(int plane, int planes, double... coefficients) {
        ByteBuffer p = ByteBuffer.allocate(36 + 8 * coefficients.length)
                .order(ByteOrder.BIG_ENDIAN);
        p.putInt(0).putInt(0).putInt(HEIGHT).putInt(WIDTH).putInt(plane).putInt(planes)
                .putInt(1).putInt(1).putInt(coefficients.length - 1);
        for (double c : coefficients) {
            p.putDouble(c);
        }
        return opcode(8, 0, p.array());
    }

    /** A GainMap of 2x3 points over the whole raw, of some planes, from a map of some. */
    private static byte[] gainMap(int plane, int planes, int mapPlanes, int flags) {
        ByteBuffer p = ByteBuffer.allocate(76 + 4 * 6 * mapPlanes).order(ByteOrder.BIG_ENDIAN);
        p.putInt(0).putInt(0).putInt(HEIGHT).putInt(WIDTH);
        p.putInt(plane).putInt(planes).putInt(1).putInt(1);
        p.putInt(2).putInt(3);
        p.putDouble(1.0).putDouble(0.5).putDouble(0).putDouble(0);
        p.putInt(mapPlanes);
        for (int i = 0; i < 6 * mapPlanes; i++) {
            p.putFloat(1 + i / 100f);
        }
        return opcode(9, flags, p.array());
    }

    private static File file(byte[] bytes) throws IOException {
        File file = File.createTempFile("linear-corrections", ".dng");
        file.deleteOnExit();
        Files.write(file.toPath(), bytes);
        return file;
    }

    private static RawPreview.Found find(FileInputStream in) throws IOException {
        RawPreview.Found raw = RawPreview.find(in.getChannel(), true, true, false);
        assertNotNull(raw);
        assertTrue(raw.linearRaw);
        return raw;
    }

    /** The recipe as an add-on that follows tables does or doesn't correct. */
    private static LinearRaws.Recipe recipe(byte[] bytes, boolean correct) throws IOException {
        try (FileInputStream in = new FileInputStream(file(bytes))) {
            return LinearRaws.of(in.getChannel(), find(in), true, correct);
        }
    }

    /** The recipe's polynomial for a plane. */
    private static float[] polynomialOf(LinearRaws.Recipe recipe, int plane) {
        int at = LinearRaws.RECIPE_POLYNOMIALS + plane * LinearRaws.POLYNOMIAL_TERMS;
        return Arrays.copyOfRange(recipe.numbers, at, at + LinearRaws.POLYNOMIAL_TERMS);
    }

    @Test
    public void aRawWithNothingToCorrectHasNoCorrections() throws IOException {
        byte[] real = JxlDngFiles.real();
        LinearRaws.Recipe corrected = recipe(real, true);
        assertNull(corrected.corrections);
        // Its three MapPolynomials, one a plane, stay the recipe's, as before.
        LinearRaws.Recipe before = recipe(real, false);
        assertArrayEquals(before.numbers, corrected.numbers, 0);
        assertEquals(0.21276654f, polynomialOf(corrected, 0)[3], 1e-7);
        // Its width, height and tiles, its active area (the whole image) and its part shown.
        assertArrayEquals(new int[] {WIDTH, HEIGHT, TILE, TILE, 0, 0, HEIGHT, WIDTH, 0, 0,
                HEIGHT, WIDTH}, corrected.layout);
    }

    @Test
    public void gainMapsAndPolynomialsKeepTheirOrderAndPlanes() throws IOException {
        LinearRaws.Recipe recipe = recipe(JxlDngFiles.linearWith(entry(LIST_2, list(
                polynomial(0, 3, 0.01, 0.99), gainMap(0, 3, 3, 0), polynomial(2, 1, 0, 1.1),
                gainMap(5, 1, 1, 1)))), true);
        List<float[]> records = records(recipe.corrections);
        // The GainMap of plane 5 touches none of the raw's three, and is followed by nothing.
        assertEquals(3, records.size());
        float[] first = records.get(0);
        assertEquals(CfaRaws.CORRECT_POLYNOMIAL, (int) first[0]);
        assertEquals(1 + 2 + LinearRaws.POLYNOMIAL_TERMS, first.length);
        assertArrayEquals(new float[] {0, 3, 0.01f, 0.99f, 0, 0}, Arrays.copyOfRange(first, 1,
                7), 1e-8f);
        float[] gain = records.get(1);
        assertEquals(CfaRaws.CORRECT_GAIN_MAP, (int) gain[0]);
        // Top, left, bottom, right, plane, planes, pitches, points, spacing, origin, map planes.
        assertArrayEquals(new float[] {0, 0, HEIGHT, WIDTH, 0, 3, 1, 1, 2, 3, 1, 0.5f, 0, 0, 3},
                Arrays.copyOfRange(gain, 1, 16), 0);
        assertEquals(15 + 18, gain.length - 1);
        assertEquals(1.17f, gain[gain.length - 1], 1e-6);
        assertArrayEquals(new float[] {CfaRaws.CORRECT_POLYNOMIAL, 2, 1, 0, 1.1f, 0, 0, 0, 0, 0,
                0, 0}, records.get(2), 1e-7f);
        // The corrections carry the polynomials, so the recipe's are the identity.
        for (int plane = 0; plane < 3; plane++) {
            assertArrayEquals(new float[] {0, 1, 0, 0, 0, 0, 0, 0, 0},
                    polynomialOf(recipe, plane), 0);
        }
    }

    @Test
    public void badPixelsOnALinearRawAreNotApplied() throws IOException {
        // FixBadPixelsConstant and FixBadPixelsList are a Bayer CFA's: skipped where they may be.
        byte[] constant = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putInt(0).putInt(1)
                .array();
        assertNull(recipe(JxlDngFiles.linearWith(entry(LIST_1, list(opcode(4, 1, constant)))),
                true).corrections);
        assertThrows(IOException.class, () -> recipe(JxlDngFiles.linearWith(entry(LIST_1,
                list(opcode(4, 0, constant)))), true));
        byte[] listed = ByteBuffer.allocate(12 + 8).order(ByteOrder.BIG_ENDIAN).putInt(1)
                .putInt(1).putInt(0).putInt(60).putInt(300).array();
        assertThrows(IOException.class, () -> recipe(JxlDngFiles.linearWith(entry(LIST_2,
                list(opcode(5, 0, listed)))), true));
    }

    /** Asserts the records start with the fixture's three MapPolynomials, one a plane. */
    private static void assertFixturesPolynomials(List<float[]> records) {
        double[] cubes = {0.21276654427988909, 0.489477237824575, 0.3488960918606908};
        for (int plane = 0; plane < 3; plane++) {
            float[] record = records.get(plane);
            assertEquals(CfaRaws.CORRECT_POLYNOMIAL, (int) record[0]);
            assertEquals(plane, record[1], 0);
            assertEquals(1, record[2], 0);
            assertEquals(cubes[plane], record[6], 1e-7);
        }
    }

    @Test
    public void opcodeList3IsKeptInOrder() throws IOException {
        // The fixture's own OpcodeList2 comes first, its polynomials carried by the corrections.
        List<float[]> records = records(recipe(JxlDngFiles.linearWith(entry(LIST_3, list(
                vignette(0, 0.3, 0.5, 0.5), warp(3), vignette(1, 0.2, 0.4, 0.6)))), true)
                .corrections);
        assertEquals(6, records.size());
        assertFixturesPolynomials(records);
        assertEquals(CfaRaws.CORRECT_VIGNETTE, (int) records.get(3)[0]);
        assertEquals(0.3f, records.get(3)[1], 1e-7);
        assertEquals(CfaRaws.CORRECT_WARP, (int) records.get(4)[0]);
        assertEquals(1.002f, records.get(4)[13], 1e-6);
        assertEquals(CfaRaws.CORRECT_VIGNETTE, (int) records.get(5)[0]);
        records = records(recipe(JxlDngFiles.linearWith(entry(LIST_3, list(
                warp2(1, 0, 0.9, false)))), true).corrections);
        assertEquals(4, records.size());
        assertEquals(CfaRaws.CORRECT_WARP_2, (int) records.get(3)[0]);
        assertEquals(0.9f, records.get(3)[19], 1e-7);
        // A second warp may not be followed, and may not be skipped here.
        assertThrows(IOException.class, () -> recipe(JxlDngFiles.linearWith(entry(LIST_3,
                list(warp(1), warp2(1, 0, 1, false)))), true));
    }

    @Test
    public void interleavingIsCorrectedOrRefused() throws IOException {
        byte[] bytes = JxlDngFiles.linearWith(shortEntry(50975, 2), shortEntry(52547, 3));
        List<float[]> records = records(recipe(bytes, true).corrections);
        assertEquals(4, records.size());
        assertArrayEquals(new float[] {CfaRaws.CORRECT_INTERLEAVE, 2, 3}, records.get(0), 0);
        assertFixturesPolynomials(records.subList(1, 4));
        // Without an add-on that corrects, interleaved samples would be laid out scrambled.
        assertThrows(IOException.class, () -> recipe(bytes, false));
    }

    @Test
    public void anAddOnThatDoesNotCorrectLinearRawsSkipsOptionalOpcodesAsBefore()
            throws IOException {
        byte[] optional = JxlDngFiles.linearWith(entry(LIST_2, list(gainMap(0, 3, 1, 1))),
                entry(LIST_3, list(vignette(1, 0.3, 0.5, 0.5))));
        LinearRaws.Recipe recipe = recipe(optional, false);
        assertNull(recipe.corrections);
        assertArrayEquals(new float[] {0, 1, 0, 0, 0, 0, 0, 0, 0}, polynomialOf(recipe, 1), 0);
        byte[] required = JxlDngFiles.linearWith(entry(LIST_2, list(gainMap(0, 3, 1, 0))));
        assertThrows(IOException.class, () -> recipe(required, false));
        assertNotNull(recipe(required, true).corrections);
        // The fake corrects linear raws; an add-on from before doesn't.
        assertTrue(JpegXl.canCorrectLinearRaws());
        MediaTestFiles.useLinearOnlyFakeJpegXl();
        assertFalse(JpegXl.canCorrectLinearRaws());
        try (FileInputStream in = new FileInputStream(file(optional))) {
            RawPreview.Found raw = find(in);
            LinearRaws.Recipe asBefore = LinearRaws.of(in.getChannel(), raw);
            assertNull(asBefore.corrections);
            assertNotNull(JxlTiles.develop(in.getChannel(), raw, asBefore, 4));
            assertEquals(0, FakeJxlCodec.correctedLinearDevelopments);
        }
        try (FileInputStream in = new FileInputStream(file(required))) {
            assertThrows(IOException.class, () -> LinearRaws.of(in.getChannel(), find(in)));
        }
    }

    @Test
    public void aCorrectedRawIsHandedItsCorrectionsWholeAndByRegion() throws IOException {
        byte[] bytes = JxlDngFiles.linearWith(entry(LIST_2, list(gainMap(0, 3, 3, 1))));
        try (FileInputStream in = new FileInputStream(file(bytes))) {
            RawPreview.Found raw = find(in);
            LinearRaws.Recipe recipe = LinearRaws.of(in.getChannel(), raw);
            assertNotNull(recipe.corrections);
            // Whole, it is developed 1024 pixels square at a time, each its own part shown.
            Bitmap whole = JxlTiles.develop(in.getChannel(), raw, recipe, 1);
            assertEquals(WIDTH, whole.getWidth());
            assertEquals(HEIGHT, whole.getHeight());
            assertEquals(4, FakeJxlCodec.correctedLinearDevelopments);
            assertArrayEquals(recipe.corrections, FakeJxlCodec.lastLinearCorrections, 0);
            assertArrayEquals(new int[] {1024, 1024, HEIGHT, WIDTH},
                    Arrays.copyOfRange(FakeJxlCodec.lastLinearLayout, 8, 12));
            // Each pixel in the colour of its tile, wherever the parts meet.
            int[][] places = {{0, 0, 0}, {400, 10, 1}, {1023, 1023, 14}, {1024, 1024, 14},
                    {1500, 1300, 22}};
            for (int[] place : places) {
                assertEquals(FakeJxlCodec.CFA_TILE_COLORS[place[2] % 4],
                        whole.getPixel(place[0], place[1]));
            }
            whole.recycle();
            // A region asks for only the tiles under it.
            Bitmap region = JxlTiles.developRegion(in.getChannel(), raw, recipe,
                    new Rect(2 * TILE, TILE, 3 * TILE, 2 * TILE), 1);
            assertEquals(TILE, region.getWidth());
            assertArrayEquals(new int[] {TILE, 2 * TILE, 2 * TILE, 3 * TILE},
                    Arrays.copyOfRange(FakeJxlCodec.lastLinearLayout, 8, 12));
            for (int i = 0; i < FakeJxlCodec.linearTileReads.length; i++) {
                assertEquals("tile " + i, i == 8 ? 1 : 0, FakeJxlCodec.linearTileReads[i]);
            }
            // At 1/2, the whole is a quarter the size, from four parts again.
            FakeJxlCodec.correctedLinearDevelopments = 0;
            Bitmap half = JxlTiles.develop(in.getChannel(), raw, recipe, 2);
            assertEquals(WIDTH / 2, half.getWidth());
            assertEquals((HEIGHT + 1) / 2, half.getHeight());
            assertEquals(4, FakeJxlCodec.correctedLinearDevelopments);
        }
    }
}
