package com.xlythe.view.camera.viewer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.xlythe.view.camera.FakeJxlCodec;
import com.xlythe.view.camera.MediaTestFiles;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.GraphicsMode;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * The corrections a JPEG XL CFA raw is developed with: its interleaving and opcodes, read from the
 * CFA fixture with entries added to its raw's IFD, laid out as the add-on reads them; and what an
 * add-on that doesn't correct does instead.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class CfaCorrectionsTest {
    /** TIFF's SHORT. */
    private static final int SHORT = 3;

    /** TIFF's UNDEFINED, which opcode lists are. */
    private static final int UNDEFINED = 7;

    /** The DNG tags of the three opcode lists. */
    private static final int LIST_1 = 51008;
    private static final int LIST_2 = 51009;
    private static final int LIST_3 = 51022;

    @Before
    public void setUp() {
        MediaTestFiles.useFakeJpegXl(true);
        FakeJxlCodec.lastCorrections = null;
        FakeJxlCodec.correctedDevelopments = 0;
        FakeJxlCodec.cfaDevelopments = 0;
        FakeJxlCodec.failCfa = false;
    }

    @After
    public void tearDown() {
        MediaTestFiles.useFakeJpegXl(false);
    }

    /** An opcode: its ID, version, flags, size and parameters, big-endian. */
    private static byte[] opcode(int id, int flags, byte[] parameters) {
        return ByteBuffer.allocate(16 + parameters.length).order(ByteOrder.BIG_ENDIAN)
                .putInt(id).putInt(0x01030000).putInt(flags).putInt(parameters.length)
                .put(parameters).array();
    }

    private static byte[] list(byte[]... opcodes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0);
        out.write(0);
        out.write(0);
        out.write(opcodes.length);
        for (byte[] opcode : opcodes) {
            out.write(opcode, 0, opcode.length);
        }
        return out.toByteArray();
    }

    private static Object[] entry(int tag, byte[] list) {
        return new Object[] {tag, UNDEFINED, list.length, list};
    }

    private static Object[] shortEntry(int tag, int value) {
        return new Object[] {tag, SHORT, 1, new byte[] {(byte) value, (byte) (value >> 8)}};
    }

    /** A GainMap of 2x3 points over the whole 512x512 active area, from a site at a pitch of 2. */
    private static byte[] gainMap(int top, int left, int flags, float base) {
        ByteBuffer p = ByteBuffer.allocate(76 + 4 * 6).order(ByteOrder.BIG_ENDIAN);
        p.putInt(top).putInt(left).putInt(512).putInt(512);
        p.putInt(0).putInt(1).putInt(2).putInt(2);
        p.putInt(2).putInt(3);
        p.putDouble(1.0).putDouble(0.5).putDouble(0).putDouble(0);
        p.putInt(1);
        for (int i = 0; i < 6; i++) {
            p.putFloat(base + i / 10f);
        }
        return opcode(9, flags, p.array());
    }

    private static byte[] polynomial(double... coefficients) {
        ByteBuffer p = ByteBuffer.allocate(36 + 8 * coefficients.length)
                .order(ByteOrder.BIG_ENDIAN);
        p.putInt(0).putInt(0).putInt(512).putInt(512).putInt(0).putInt(1).putInt(1).putInt(1)
                .putInt(coefficients.length - 1);
        for (double c : coefficients) {
            p.putDouble(c);
        }
        return opcode(8, 0, p.array());
    }

    private static byte[] warp(int planes) {
        ByteBuffer p = ByteBuffer.allocate(4 + 48 * planes + 16).order(ByteOrder.BIG_ENDIAN);
        p.putInt(planes);
        for (int plane = 0; plane < planes; plane++) {
            p.putDouble(1 + plane / 1000.0).putDouble(-0.05).putDouble(0.01).putDouble(0)
                    .putDouble(0.0002).putDouble(-0.0001);
        }
        p.putDouble(0.52).putDouble(0.48);
        return opcode(1, 0, p.array());
    }

    private static CfaRaws.Recipe recipe(byte[] bytes, boolean correct) throws IOException {
        File file = File.createTempFile("corrections", ".dng");
        file.deleteOnExit();
        Files.write(file.toPath(), bytes);
        try (FileInputStream in = new FileInputStream(file)) {
            for (RawPreview.Found raw : RawPreview.candidates(in.getChannel(), true, true,
                    true)) {
                if (raw.cfaRaw) {
                    return CfaRaws.recipe(in.getChannel(), raw, correct);
                }
            }
        }
        throw new AssertionError("No JPEG XL CFA raw");
    }

    /** The records of a corrections array: each kind followed by its numbers. */
    private static List<float[]> records(float[] corrections) {
        List<float[]> records = new ArrayList<>();
        for (int at = 0; at < corrections.length; ) {
            int count = (int) corrections[at + 1];
            float[] record = new float[count + 1];
            record[0] = corrections[at];
            System.arraycopy(corrections, at + 2, record, 1, count);
            records.add(record);
            at += 2 + count;
        }
        return records;
    }

    @Test
    public void aRawWithNothingToCorrectHasNoCorrections() throws IOException {
        CfaRaws.Recipe recipe = recipe(JxlDngFiles.cfa(), true);
        assertNull(recipe.corrections);
        // A lone polynomial over the plane is the recipe's, as before.
        recipe = recipe(JxlDngFiles.cfaWith(entry(LIST_2, list(polynomial(0.1, 0.9)))), true);
        assertNull(recipe.corrections);
        assertEquals(0.1f, recipe.numbers[CfaRaws.RECIPE_POLYNOMIAL], 1e-7);
        assertEquals(0.9f, recipe.numbers[CfaRaws.RECIPE_POLYNOMIAL + 1], 1e-7);
    }

    @Test
    public void androidsFourBayerGainMapsAreKeptInOrder() throws IOException {
        byte[] bytes = JxlDngFiles.cfaWith(entry(LIST_2, list(gainMap(0, 0, 1, 1),
                gainMap(0, 1, 1, 2), gainMap(1, 0, 1, 3), gainMap(1, 1, 1, 4))));
        CfaRaws.Recipe recipe = recipe(bytes, true);
        assertNotNull(recipe.corrections);
        List<float[]> records = records(recipe.corrections);
        assertEquals(4, records.size());
        for (int i = 0; i < 4; i++) {
            float[] r = records.get(i);
            assertEquals(CfaRaws.CORRECT_GAIN_MAP, (int) r[0]);
            // Top, left, bottom, right, plane, planes, pitches, points, spacing, origin, planes.
            assertArrayEquals(new float[] {i / 2, i % 2, 512, 512, 0, 1, 2, 2, 2, 3, 1, 0.5f, 0,
                    0, 1}, java.util.Arrays.copyOfRange(r, 1, 16), 0);
            assertEquals(i + 1, r[16], 1e-6);
            assertEquals(i + 1.5f, r[21], 1e-6);
        }
        // The recipe's polynomial is the identity; the corrections carry any.
        assertEquals(0, recipe.numbers[CfaRaws.RECIPE_POLYNOMIAL], 0);
        assertEquals(1, recipe.numbers[CfaRaws.RECIPE_POLYNOMIAL + 1], 0);
    }

    @Test
    public void aPolynomialKeepsItsPlaceAmongGainMaps() throws IOException {
        byte[] bytes = JxlDngFiles.cfaWith(entry(LIST_2, list(gainMap(0, 0, 0, 1),
                polynomial(0, 1.1), gainMap(1, 1, 0, 2))));
        List<float[]> records = records(recipe(bytes, true).corrections);
        assertEquals(3, records.size());
        assertEquals(CfaRaws.CORRECT_GAIN_MAP, (int) records.get(0)[0]);
        assertEquals(CfaRaws.CORRECT_POLYNOMIAL, (int) records.get(1)[0]);
        assertEquals(10, records.get(1).length);
        assertEquals(1.1f, records.get(1)[2], 1e-6);
        assertEquals(CfaRaws.CORRECT_GAIN_MAP, (int) records.get(2)[0]);
    }

    @Test
    public void interleavingIsCorrectedOrRefused() throws IOException {
        byte[] bytes = JxlDngFiles.cfaWith(shortEntry(50975, 2), shortEntry(52547, 2));
        List<float[]> records = records(recipe(bytes, true).corrections);
        assertEquals(1, records.size());
        assertArrayEquals(new float[] {CfaRaws.CORRECT_INTERLEAVE, 2, 2}, records.get(0), 0);
        // An add-on that doesn't correct can't follow it.
        assertThrows(IOException.class, () -> recipe(bytes, false));
    }

    @Test
    public void badPixelsAreKeptWithTheirList() throws IOException {
        ByteBuffer constant = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putInt(0)
                .putInt(1);
        ByteBuffer listed = ByteBuffer.allocate(12 + 16 + 16).order(ByteOrder.BIG_ENDIAN)
                .putInt(1).putInt(2).putInt(1).putInt(60).putInt(300).putInt(61).putInt(61)
                .putInt(150).putInt(380).putInt(152).putInt(381);
        byte[] bytes = JxlDngFiles.cfaWith(entry(LIST_1, list(opcode(4, 0, constant.array()),
                opcode(5, 0, listed.array()))));
        List<float[]> records = records(recipe(bytes, true).corrections);
        assertEquals(2, records.size());
        assertArrayEquals(new float[] {CfaRaws.CORRECT_BAD_CONSTANT, 1, 0, 1}, records.get(0),
                0);
        assertArrayEquals(new float[] {CfaRaws.CORRECT_BAD_LIST, 1, 1, 2, 1, 60, 300, 61, 61,
                150, 380, 152, 381}, records.get(1), 0);
    }

    @Test
    public void aWarpOfOnePlaneWarpsAllThree() throws IOException {
        float[] one = records(recipe(JxlDngFiles.cfaWith(entry(LIST_3, list(warp(1)))), true)
                .corrections).get(0);
        assertEquals(CfaRaws.CORRECT_WARP, (int) one[0]);
        assertEquals(21, one.length);
        for (int plane = 0; plane < 3; plane++) {
            assertEquals(1f, one[1 + plane * 6], 0);
            assertEquals(-0.05f, one[2 + plane * 6], 1e-8);
        }
        assertEquals(0.52f, one[19], 1e-7);
        assertEquals(0.48f, one[20], 1e-7);
        float[] three = records(recipe(JxlDngFiles.cfaWith(entry(LIST_3, list(warp(3)))), true)
                .corrections).get(0);
        assertEquals(1.001f, three[7], 1e-6);
        assertEquals(1.002f, three[13], 1e-6);
    }

    @Test
    public void anOpcodeNotAppliedIsSkippedIfItMayBeOrRefused() throws IOException {
        // FixVignetteRadial, which the development doesn't apply.
        byte[] vignette = new byte[7 * 8];
        byte[] optional = JxlDngFiles.cfaWith(entry(LIST_3, list(opcode(3, 1, vignette))));
        assertNull(recipe(optional, true).corrections);
        byte[] required = JxlDngFiles.cfaWith(entry(LIST_3, list(opcode(3, 0, vignette))));
        assertThrows(IOException.class, () -> recipe(required, true));
        // A damaged GainMap isn't applied either.
        byte[] damaged = JxlDngFiles.cfaWith(entry(LIST_2, list(opcode(9, 0, new byte[40]))));
        assertThrows(IOException.class, () -> recipe(damaged, true));
    }

    @Test
    public void anAddOnThatDoesNotCorrectSkipsOptionalOpcodesAsBefore() throws IOException {
        byte[] bytes = JxlDngFiles.cfaWith(entry(LIST_2, list(gainMap(0, 0, 1, 1))),
                entry(LIST_3, list(warp(1))));
        assertThrows(IOException.class, () -> recipe(bytes, false));
        byte[] optional = JxlDngFiles.cfaWith(entry(LIST_2, list(gainMap(0, 0, 1, 1))));
        CfaRaws.Recipe recipe = recipe(optional, false);
        assertNull(recipe.corrections);
        // Through the add-on: the fake corrects, so it is asked to.
        assertTrue(com.xlythe.view.camera.JpegXl.canCorrectCfaRaws());
        MediaTestFiles.useLinearOnlyFakeJpegXl();
        assertTrue(!com.xlythe.view.camera.JpegXl.canCorrectCfaRaws());
    }

    @Test
    public void aCorrectedRawIsHandedItsCorrections() throws IOException {
        byte[] bytes = JxlDngFiles.cfaWith(entry(LIST_2, list(gainMap(0, 0, 1, 1))));
        File file = File.createTempFile("corrected", ".dng");
        file.deleteOnExit();
        Files.write(file.toPath(), bytes);
        try (FileInputStream in = new FileInputStream(file)) {
            for (RawPreview.Found raw : RawPreview.candidates(in.getChannel(), true, true,
                    true)) {
                if (raw.cfaRaw) {
                    CfaRaws.Recipe recipe = CfaRaws.recipe(in.getChannel(), raw);
                    assertNotNull(recipe.corrections);
                    assertNotNull(JxlTiles.developCfa(in.getChannel(), raw, recipe, 2));
                    assertEquals(1, FakeJxlCodec.correctedDevelopments);
                    assertArrayEquals(recipe.corrections, FakeJxlCodec.lastCorrections, 0);
                    assertNotNull(JxlTiles.developCfaRegion(in.getChannel(), raw, recipe,
                            new android.graphics.Rect(0, 0, 100, 100), 1));
                    assertEquals(2, FakeJxlCodec.correctedDevelopments);
                }
            }
        }
    }
}
