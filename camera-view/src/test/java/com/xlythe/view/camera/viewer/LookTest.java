package com.xlythe.view.camera.viewer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Rect;

import com.xlythe.view.camera.FakeJxlCodec;
import com.xlythe.view.camera.JpegXl;
import com.xlythe.view.camera.LookFakeJxlCodec;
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
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.util.Arrays;

/**
 * A camera profile's look, as the add-on renders it: read from the real fixture's Adobe Standard
 * profile (a ProfileHueSatMap for standard light A and one for D65, of 90x30x1, and a
 * ProfileLookTable of 36x8x16) and from that profile with IFD0's entries changed; and how a raw
 * with a look is handed to the add-on, and developed as before by an add-on without looks.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class LookTest {
    /** TIFF's types. */
    private static final int LONG = 4;
    private static final int SRATIONAL = 10;
    private static final int FLOAT = 11;

    /** The DNG tags the tests change. */
    private static final int BASELINE_EXPOSURE = 50730;
    private static final int COLORIMETRIC_REFERENCE = 50879;
    private static final int HUE_SAT_MAP_DIMS = 50937;
    private static final int HUE_SAT_MAP_DATA_1 = 50938;
    private static final int HUE_SAT_MAP_DATA_2 = 50939;
    private static final int PROFILE_TONE_CURVE = 50940;
    private static final int LOOK_TABLE_DIMS = 50981;
    private static final int LOOK_TABLE_DATA = 50982;
    private static final int HUE_SAT_MAP_ENCODING = 51107;
    private static final int LOOK_TABLE_ENCODING = 51108;
    private static final int BASELINE_EXPOSURE_OFFSET = 51109;
    private static final int DEFAULT_BLACK_RENDER = 51110;

    /** The fixture's camera to linear sRGB matrix, from LinearRawsTest's numpy reference. */
    private static final double[] MATRIX = {
            2.2609885, -0.3435059, 0.5024918,
            0.1675216, 1.0868286, -0.1122510,
            0.4041952, -0.1376097, 1.8337520};

    /** The fixture's AsShotNeutral. */
    private static final double[] NEUTRAL = {0.51665, 1, 0.566372};

    /**
     * The standard light A map's weight for the fixture's white, about 4960 K, from the numpy
     * reference (proof/dng-jxl/scripts/develop_look_ref.py).
     */
    private static final double WEIGHT = 0.2425545262943368;

    /** A ProfileToneCurve of six points, as proof/dng-jxl/scripts/make_e2_fixtures.py's. */
    private static final float[] CURVE = {0, 0, 0.1f, 0.06f, 0.25f, 0.22f, 0.5f, 0.58f, 0.75f,
            0.86f, 1, 1};

    @Before
    public void setUp() {
        MediaTestFiles.useLookFakeJpegXl();
        LookFakeJxlCodec.lastLook = null;
        LookFakeJxlCodec.lastLookCorrections = null;
        LookFakeJxlCodec.lookCfaDevelopments = 0;
        LookFakeJxlCodec.lookLinearDevelopments = 0;
        FakeJxlCodec.linearDevelopments = 0;
        FakeJxlCodec.cfaDevelopments = 0;
        FakeJxlCodec.correctedLinearDevelopments = 0;
    }

    @After
    public void tearDown() {
        MediaTestFiles.useFakeJpegXl(false);
    }

    private static Object[] remove(int tag) {
        return new Object[] {tag, null, 0, null};
    }

    private static Object[] longs(int tag, int... values) {
        ByteBuffer b = ByteBuffer.allocate(4 * values.length).order(ByteOrder.LITTLE_ENDIAN);
        for (int v : values) {
            b.putInt(v);
        }
        return new Object[] {tag, LONG, values.length, b.array()};
    }

    private static Object[] floats(int tag, float... values) {
        ByteBuffer b = ByteBuffer.allocate(4 * values.length).order(ByteOrder.LITTLE_ENDIAN);
        for (float v : values) {
            b.putFloat(v);
        }
        return new Object[] {tag, FLOAT, values.length, b.array()};
    }

    private static Object[] srational(int tag, double value) {
        ByteBuffer b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .putInt((int) Math.round(value * 1000000)).putInt(1000000);
        return new Object[] {tag, SRATIONAL, 1, b.array()};
    }

    private static File file(byte[] bytes) throws IOException {
        File file = File.createTempFile("look", ".dng");
        file.deleteOnExit();
        Files.write(file.toPath(), bytes);
        return file;
    }

    /** The look of a file's profile, for a linear raw's values or a CFA raw's balanced ones. */
    private static float[] look(byte[] bytes, boolean whiteBalanced) throws IOException {
        try (FileInputStream in = new FileInputStream(file(bytes))) {
            return LinearRaws.look(LinearRaws.ifd0(in.getChannel()), whiteBalanced);
        }
    }

    private static RawPreview.Found linearRaw(FileChannel channel) throws IOException {
        RawPreview.Found raw = RawPreview.find(channel, true, true, false);
        assertNotNull(raw);
        assertTrue(raw.linearRaw);
        return raw;
    }

    private static RawPreview.Found cfaRaw(FileChannel channel) throws IOException {
        for (RawPreview.Found raw : RawPreview.candidates(channel, true, true, true)) {
            if (raw.cfaRaw) {
                return raw;
            }
        }
        throw new AssertionError("No JPEG XL CFA raw");
    }

    private static double tone(double x) {
        return filmic(x) / filmic(1);
    }

    private static double filmic(double x) {
        return x * (2.51 * x + 0.03) / (x * (2.43 * x + 0.59) + 0.14);
    }

    @Test
    public void theFixturesProfileGivesALook() throws IOException {
        float[] look = look(JxlDngFiles.real(), false);
        assertNotNull(look);
        // The camera's values are held at its white, the neutral with its largest 1.
        for (int i = 0; i < 3; i++) {
            assertEquals(NEUTRAL[i], look[LinearRaws.LOOK_WHITE + i], 1e-6);
        }
        // The two matrices split the recipe's, which the exposure brightens by 0.15 stops.
        for (int row = 0; row < 3; row++) {
            for (int column = 0; column < 3; column++) {
                double product = 0;
                for (int k = 0; k < 3; k++) {
                    product += look[LinearRaws.LOOK_TO_SRGB + row * 3 + k]
                            * look[LinearRaws.LOOK_TO_PROPHOTO + k * 3 + column];
                }
                assertEquals("matrix " + row + ", " + column, MATRIX[row * 3 + column],
                        product * Math.pow(2, 0.15), 2e-5);
            }
        }
        // The neutral is ProPhoto's white: grey, at a luminance of 1.
        for (int row = 0; row < 3; row++) {
            double grey = 0;
            for (int k = 0; k < 3; k++) {
                grey += look[LinearRaws.LOOK_TO_PROPHOTO + row * 3 + k] * NEUTRAL[k];
            }
            assertEquals("ProPhoto row " + row, 1, grey, 2e-3);
        }
        // The exposure ramp: white 2^-0.15, the default black 0.005, rounded over 0.0025.
        double slope = 1 / (Math.pow(2, -0.15) - 0.005);
        assertEquals(0.005, look[LinearRaws.LOOK_RAMP], 1e-9);
        assertEquals(slope, look[LinearRaws.LOOK_RAMP + 1], 1e-6);
        assertEquals(0.0025, look[LinearRaws.LOOK_RAMP + 2], 1e-9);
        assertEquals(slope / 0.01, look[LinearRaws.LOOK_RAMP + 3], 1e-4);
        // The maps: the hue and saturation maps weighed for the white; the look table as it is.
        assertArrayEquals(new float[] {90, 30, 1, 0}, Arrays.copyOfRange(look,
                LinearRaws.LOOK_HUE_SAT_MAP, LinearRaws.LOOK_HUE_SAT_MAP + 4), 0);
        assertArrayEquals(new float[] {36, 8, 16, 0}, Arrays.copyOfRange(look,
                LinearRaws.LOOK_TABLE, LinearRaws.LOOK_TABLE + 4), 0);
        float w = (float) WEIGHT;
        assertEquals(w * 2.2741549f + (1 - w) * 2.0851331f, look[LinearRaws.LOOK_MAPS + 4],
                1e-6);
        assertEquals(look.length, LinearRaws.LOOK_MAPS + 8100 + 13824);
        int table = LinearRaws.LOOK_MAPS + 8100;
        assertArrayEquals(new float[] {0, 1, 1, 0, 0.8786157f, 1},
                Arrays.copyOfRange(look, table, table + 6), 1e-7f);
        // The tables: without a ProfileToneCurve, the filmic curve; sRGB's encoding and decoding.
        for (int i : new int[] {0, 410, 1024, 2048, 4096}) {
            double x = i / 4096.0;
            assertEquals(tone(x), look[LinearRaws.LOOK_TONE + i], 1e-6);
            double srgb = x <= 0.0031308 ? 12.92 * x : 1.055 * Math.pow(x, 1 / 2.4) - 0.055;
            assertEquals(srgb, look[LinearRaws.LOOK_GAMMA + i], 1e-6);
            assertEquals(x, look[LinearRaws.LOOK_DECODE + Math.round((float) srgb * 4096)],
                    3e-3);
        }
    }

    @Test
    public void aToneCurveIsTheSdksSpline() throws IOException {
        float[] look = look(JxlDngFiles.withIfd0(JxlDngFiles.real(), remove(HUE_SAT_MAP_DIMS),
                remove(HUE_SAT_MAP_DATA_1), remove(HUE_SAT_MAP_DATA_2), remove(LOOK_TABLE_DIMS),
                remove(LOOK_TABLE_DATA), floats(PROFILE_TONE_CURVE, CURVE)), false);
        assertNotNull(look);
        assertEquals(0, look[LinearRaws.LOOK_HUE_SAT_MAP], 0);
        assertEquals(0, look[LinearRaws.LOOK_TABLE], 0);
        assertEquals(LinearRaws.LOOK_MAPS, look.length);
        // The DNG SDK's spline at these steps, from the numpy reference's own solve.
        int[] steps = {0, 205, 410, 1024, 1500, 2048, 3000, 3500, 4096};
        double[] expected = {0, 0.0269881164, 0.0600744513, 0.22, 0.384443487, 0.58, 0.845450373,
                0.930175798, 1};
        for (int i = 0; i < steps.length; i++) {
            assertEquals("step " + steps[i], expected[i], look[LinearRaws.LOOK_TONE + steps[i]],
                    1e-6);
        }
        // A curve whose inputs don't rise isn't followed, and with nothing else is no look.
        assertNull(look(JxlDngFiles.withIfd0(JxlDngFiles.real(), remove(HUE_SAT_MAP_DIMS),
                remove(LOOK_TABLE_DIMS), floats(PROFILE_TONE_CURVE, 0, 0, 0.6f, 0.5f, 0.4f, 0.6f,
                        1, 1)), false));
    }

    @Test
    public void aNegativeExposureDarkensTheCurveAndDefaultBlackRenderTurnsOffTheBlack()
            throws IOException {
        byte[] dark = JxlDngFiles.withIfd0(JxlDngFiles.real(), srational(BASELINE_EXPOSURE,
                -0.85), srational(BASELINE_EXPOSURE_OFFSET, 0.2), longs(DEFAULT_BLACK_RENDER, 1));
        float[] look = look(dark, false);
        // No black and no brightening: the ramp is the identity.
        assertArrayEquals(new float[] {0, 1, 0, 0}, Arrays.copyOfRange(look,
                LinearRaws.LOOK_RAMP, LinearRaws.LOOK_RAMP + 4), 1e-7f);
        // The darkening for -0.65 stops, then the filmic curve, from the numpy reference.
        int[] steps = {205, 410, 1024, 2048, 3500};
        double[] expected = {0.0270761374, 0.0804568611, 0.288179966, 0.625279912, 0.928071703};
        for (int i = 0; i < steps.length; i++) {
            assertEquals("step " + steps[i], expected[i], look[LinearRaws.LOOK_TONE + steps[i]],
                    1e-6);
        }
        // Without a look, the recipe's matrix takes the exposure from BaselineExposureOffset.
        float[] plain = recipe(JxlDngFiles.real());
        float[] darker = recipe(dark);
        double ratio = Math.pow(2, -0.65 - 0.15);
        for (int i = 0; i < 9; i++) {
            assertEquals(plain[LinearRaws.RECIPE_MATRIX + i] * ratio,
                    darker[LinearRaws.RECIPE_MATRIX + i], 1e-5);
        }
    }

    @Test
    public void defaultBlackRenderIsNotTheExposureOffset() throws IOException {
        // Stages A to D read DefaultBlackRender's tag as BaselineExposureOffset's, a stop more.
        float[] plain = recipe(JxlDngFiles.real());
        float[] none = recipe(JxlDngFiles.withIfd0(JxlDngFiles.real(),
                longs(DEFAULT_BLACK_RENDER, 1)));
        assertArrayEquals(plain, none, 0);
    }

    private static float[] recipe(byte[] bytes) throws IOException {
        try (FileInputStream in = new FileInputStream(file(bytes))) {
            return LinearRaws.recipe(in.getChannel(), linearRaw(in.getChannel()));
        }
    }

    @Test
    public void anOutputReferredRawHasNoBlackAndNoDefaultCurve() throws IOException {
        float[] look = look(JxlDngFiles.withIfd0(JxlDngFiles.real(),
                longs(COLORIMETRIC_REFERENCE, 1)), false);
        assertEquals(0, look[LinearRaws.LOOK_RAMP], 0);
        for (int i : new int[] {0, 777, 2048, 4096}) {
            assertEquals(i / 4096.0, look[LinearRaws.LOOK_TONE + i], 1e-7);
        }
    }

    @Test
    public void oneMapAndSrgbEncodingsAreKept() throws IOException {
        float[] entries = new float[12 * 5 * 6 * 3];
        for (int i = 0; i < entries.length; i++) {
            entries[i] = i % 3 == 0 ? i / 300f : 1 + (i % 7) / 100f;
        }
        float[] look = look(JxlDngFiles.withIfd0(JxlDngFiles.real(),
                longs(HUE_SAT_MAP_DIMS, 12, 5, 6), floats(HUE_SAT_MAP_DATA_1, entries),
                remove(HUE_SAT_MAP_DATA_2), longs(HUE_SAT_MAP_ENCODING, 1),
                longs(LOOK_TABLE_ENCODING, 1)), false);
        assertArrayEquals(new float[] {12, 5, 6, 1}, Arrays.copyOfRange(look,
                LinearRaws.LOOK_HUE_SAT_MAP, LinearRaws.LOOK_HUE_SAT_MAP + 4), 0);
        assertEquals(1, look[LinearRaws.LOOK_TABLE + 3], 0);
        // One map is used as it is, whatever the white.
        assertArrayEquals(entries, Arrays.copyOfRange(look, LinearRaws.LOOK_MAPS,
                LinearRaws.LOOK_MAPS + entries.length), 0);
        // A map with a saturation step alone, or too few entries, isn't followed.
        float[] broken = look(JxlDngFiles.withIfd0(JxlDngFiles.real(),
                longs(HUE_SAT_MAP_DIMS, 12, 5, 7), floats(HUE_SAT_MAP_DATA_1, entries)), false);
        assertEquals(0, broken[LinearRaws.LOOK_HUE_SAT_MAP], 0);
    }

    @Test
    public void aProfileWithoutALookRendersAsBefore() throws IOException {
        byte[] bytes = JxlDngFiles.withIfd0(JxlDngFiles.real(), remove(HUE_SAT_MAP_DIMS),
                remove(LOOK_TABLE_DIMS));
        assertNull(look(bytes, false));
        try (FileInputStream in = new FileInputStream(file(bytes))) {
            RawPreview.Found raw = linearRaw(in.getChannel());
            LinearRaws.Recipe recipe = LinearRaws.of(in.getChannel(), raw);
            assertNull(recipe.look);
            assertNotNull(JxlTiles.develop(in.getChannel(), raw, recipe, 4));
            assertEquals(0, LookFakeJxlCodec.lookLinearDevelopments);
            assertTrue(FakeJxlCodec.linearDevelopments > 0);
        }
    }

    @Test
    public void aCfaRawsLookIsWhiteBalanced() throws IOException {
        float[] linear = look(JxlDngFiles.cfa(), false);
        float[] balanced = look(JxlDngFiles.cfa(), true);
        for (int i = 0; i < 3; i++) {
            assertEquals(1, balanced[LinearRaws.LOOK_WHITE + i], 0);
            for (int row = 0; row < 3; row++) {
                assertEquals(linear[LinearRaws.LOOK_TO_PROPHOTO + row * 3 + i] * NEUTRAL[i],
                        balanced[LinearRaws.LOOK_TO_PROPHOTO + row * 3 + i], 1e-6);
            }
        }
        assertArrayEquals(Arrays.copyOfRange(linear, LinearRaws.LOOK_TO_SRGB, linear.length),
                Arrays.copyOfRange(balanced, LinearRaws.LOOK_TO_SRGB, balanced.length), 0);
        try (FileInputStream in = new FileInputStream(file(JxlDngFiles.cfa()))) {
            CfaRaws.Recipe recipe = CfaRaws.recipe(in.getChannel(), cfaRaw(in.getChannel()));
            assertArrayEquals(balanced, recipe.look, 0);
        }
    }

    @Test
    public void theAddOnIsHandedTheLook() throws IOException {
        try (FileInputStream in = new FileInputStream(file(JxlDngFiles.real()))) {
            RawPreview.Found raw = linearRaw(in.getChannel());
            LinearRaws.Recipe recipe = LinearRaws.of(in.getChannel(), raw);
            assertNotNull(recipe.look);
            assertNull(recipe.corrections);
            // A linear raw with a look is developed a part at a time, with no corrections.
            Bitmap whole = JxlTiles.develop(in.getChannel(), raw, recipe, 2);
            assertEquals(1024, whole.getWidth());
            assertEquals(4, LookFakeJxlCodec.lookLinearDevelopments);
            assertArrayEquals(recipe.look, LookFakeJxlCodec.lastLook, 0);
            assertEquals(0, LookFakeJxlCodec.lastLookCorrections.length);
            assertEquals(0, FakeJxlCodec.linearDevelopments);
            assertNotNull(JxlTiles.developRegion(in.getChannel(), raw, recipe,
                    new Rect(0, 0, 400, 300), 1));
            assertEquals(5, LookFakeJxlCodec.lookLinearDevelopments);
        }
        try (FileInputStream in = new FileInputStream(file(JxlDngFiles.cfa()))) {
            RawPreview.Found raw = cfaRaw(in.getChannel());
            CfaRaws.Recipe recipe = CfaRaws.recipe(in.getChannel(), raw);
            assertNotNull(JxlTiles.developCfa(in.getChannel(), raw, recipe, 1));
            assertEquals(1, LookFakeJxlCodec.lookCfaDevelopments);
            assertArrayEquals(recipe.look, LookFakeJxlCodec.lastLook, 0);
            assertEquals(0, LookFakeJxlCodec.lastLookCorrections.length);
        }
    }

    @Test
    public void anAddOnWithoutLooksRendersAsBefore() throws IOException {
        // The fake from before looks: it corrects, but has no look methods.
        MediaTestFiles.useFakeJpegXl(true);
        assertFalse(JpegXl.canRenderLooks());
        try (FileInputStream in = new FileInputStream(file(JxlDngFiles.real()))) {
            RawPreview.Found raw = linearRaw(in.getChannel());
            LinearRaws.Recipe recipe = LinearRaws.of(in.getChannel(), raw);
            assertNull(recipe.look);
            assertNotNull(JxlTiles.develop(in.getChannel(), raw, recipe, 4));
            assertTrue(FakeJxlCodec.linearDevelopments > 0);
            assertEquals(0, FakeJxlCodec.correctedLinearDevelopments);
        }
        try (FileInputStream in = new FileInputStream(file(JxlDngFiles.cfa()))) {
            RawPreview.Found raw = cfaRaw(in.getChannel());
            CfaRaws.Recipe recipe = CfaRaws.recipe(in.getChannel(), raw);
            assertNull(recipe.look);
            assertNotNull(JxlTiles.developCfa(in.getChannel(), raw, recipe, 1));
            assertEquals(1, FakeJxlCodec.cfaDevelopments);
        }
        assertEquals(0, LookFakeJxlCodec.lookCfaDevelopments
                + LookFakeJxlCodec.lookLinearDevelopments);
    }
}
