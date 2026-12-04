package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * Between HLG and SDR, checked against BT.2100's transfer and against what a camera's two streams
 * hold rather than against itself: SDR's white is where the camera put it, black stays black,
 * and arithmetic done in extended sRGB comes back out as it went in.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class HdrToneMapTest {
    private static final float TOLERANCE = 1e-3f;

    /** BT.2100's HLG transfer and its inverse agree, on both sides of their join at 1/12. */
    @Test
    public void theHlgTransferRoundTrips() {
        for (float signal = 0; signal <= 1; signal += 0.05f) {
            assertEquals(signal, HdrToneMap.sceneToHlg(HdrToneMap.hlgToScene(signal)), 1e-4f);
        }
        assertEquals(0.5f, HdrToneMap.sceneToHlg(1f / 12), 1e-5f);
        assertEquals("BT.2100's peak", 1f, HdrToneMap.hlgToScene(1f), 1e-4f);
    }

    @Test
    public void blackStaysBlack() {
        assertArrayEquals(new float[] {0, 0, 0}, HdrToneMap.toSdr(new float[] {0, 0, 0}),
                TOLERANCE);
        assertArrayEquals(new float[] {0, 0, 0},
                HdrToneMap.fromExtendedSrgb(new float[] {0, 0, 0}), TOLERANCE);
    }

    /** SDR's white is the HLG signal of {@link HdrToneMap#SDR_WHITE}'s scene light, 0.947. */
    @Test
    public void sdrWhiteIsThreeQuartersOfHlgsSceneLight() {
        assertArrayEquals(new float[] {0.947f, 0.947f, 0.947f},
                HdrToneMap.fromExtendedSrgb(new float[] {1, 1, 1}), 0.001f);
        assertArrayEquals(new float[] {1, 1, 1},
                HdrToneMap.toSdr(new float[] {0.947f, 0.947f, 0.947f}), 0.002f);
    }

    /**
     * What a Galaxy S25 Ultra's front camera streams for one grey wall: HLG 0.768 beside an SDR
     * stream of 166/255.
     */
    @Test
    public void aCamerasHlgGreyIsItsSdrGrey() {
        float[] sdr = HdrToneMap.toSdr(new float[] {0.768f, 0.768f, 0.768f});
        assertEquals(166f / 255, sdr[0], 2f / 255);
        assertEquals(sdr[0], sdr[1], TOLERANCE);
        assertEquals(sdr[1], sdr[2], TOLERANCE);
    }

    /** Above SDR's white, up to HLG's peak, is clipped on an SDR output and kept in extended. */
    @Test
    public void highlightsAreClippedOnlyOnSdr() {
        float[] peak = HdrToneMap.toExtendedSrgb(new float[] {1, 1, 1});
        assertEquals(1.134f, peak[0], 0.002f);
        assertArrayEquals(new float[] {1, 1, 1}, HdrToneMap.toSdr(new float[] {1, 1, 1}),
                TOLERANCE);
    }

    /** A grey ramp in HLG stays a rising grey ramp in SDR. */
    @Test
    public void greysRiseAndStayGrey() {
        float previous = -1;
        for (float signal = 0; signal <= 1; signal += 0.02f) {
            float[] sdr = HdrToneMap.toSdr(new float[] {signal, signal, signal});
            assertEquals(sdr[0], sdr[1], TOLERANCE);
            assertEquals(sdr[1], sdr[2], TOLERANCE);
            assertTrue("rising at " + signal, sdr[0] >= previous);
            previous = sdr[0];
        }
    }

    /**
     * What an SDR source draws into an HLG frame, such as a background colour, comes back out of
     * the tone map as it went in, above the toe.
     */
    @Test
    public void anSdrColourComesBackOutAsItWentIn() {
        float[][] colours = {
                {0.5f, 0.5f, 0.5f},
                {0.8f, 0.2f, 0.1f},
                {0.1f, 0.7f, 0.3f},
                {0.2f, 0.3f, 0.9f},
                {1f, 1f, 1f},
                {0.12f, 0.1f, 0.1f},
        };
        for (float[] colour : colours) {
            assertArrayEquals(colour, HdrToneMap.toSdr(HdrToneMap.fromExtendedSrgb(colour)),
                    0.002f);
        }
    }

    /**
     * Just above black an SDR output's toe squeezes what the HLG stream holds there, which is
     * mostly noise a camera's SDR stream smooths away, towards black and takes its colour out.
     */
    @Test
    public void theToeSqueezesWhatIsJustAboveBlack() {
        float[] faint = HdrToneMap.toSdr(sdr(1.6f / 255));
        float[] dim = HdrToneMap.toSdr(sdr(3.3f / 255));
        assertTrue("the noise floor goes to black: " + faint[0], faint[0] < 0.5f / 255);
        assertTrue("what is a little above it barely shows: " + dim[0], dim[0] < 1f / 255);
        float[] tinted = HdrToneMap.toSdr(HdrToneMap.fromExtendedSrgb(
                new float[] {4f / 255, 1f / 255, 1f / 255}));
        assertEquals("and has no colour", tinted[0], tinted[1], 0.5f / 255);
        assertEquals(tinted[1], tinted[2], 0.5f / 255);
    }

    /** From 25/255 up the toe changes nothing. */
    @Test
    public void theToeLeavesTheRestAlone() {
        for (float value = 25f / 255; value <= 1; value += 0.05f) {
            float[] hlg = sdr(value);
            assertEquals(HdrToneMap.toExtendedSrgb(hlg)[0], HdrToneMap.toSdr(hlg)[0], 0.5f / 255);
        }
        assertEquals("a dark grey of 16/255 moves under one", 16f / 255,
                HdrToneMap.toSdr(sdr(16f / 255))[0], 1f / 255);
    }

    /** The HLG colour an SDR grey of this sRGB value is drawn as. */
    private static float[] sdr(float srgb) {
        return HdrToneMap.fromExtendedSrgb(new float[] {srgb, srgb, srgb});
    }

    /**
     * Extended sRGB round-trips through HLG: SDR colours, highlights up to HLG's peak, and
     * colours outside BT.709, which are negative in it.
     */
    @Test
    public void extendedSrgbRoundTripsThroughHlg() {
        float[][] colours = {
                {0.5f, 0.5f, 0.5f},
                {1.1f, 1.05f, 0.9f},
                {1.13f, 1.13f, 1.13f},
        };
        for (float[] colour : colours) {
            assertArrayEquals(colour,
                    HdrToneMap.toExtendedSrgb(HdrToneMap.fromExtendedSrgb(colour)), 0.002f);
        }
        float[] wide = HdrToneMap.toExtendedSrgb(new float[] {0.3f, 0.7f, 0.3f});
        assertTrue("BT.2020 green is outside BT.709", wide[0] < 0);
        assertArrayEquals(new float[] {0.3f, 0.7f, 0.3f}, HdrToneMap.fromExtendedSrgb(wide),
                0.002f);
    }

    /** Past HLG's peak there is nowhere to go, so a brighter colour is clipped at it. */
    @Test
    public void extendedSrgbPastThePeakIsClipped() {
        assertArrayEquals(new float[] {1, 1, 1},
                HdrToneMap.fromExtendedSrgb(new float[] {4, 4, 4}), 1e-4f);
        assertArrayEquals(new float[] {0, 0, 0},
                HdrToneMap.fromExtendedSrgb(new float[] {-0.5f, -0.5f, -0.5f}), 1e-4f);
    }

    /** The two primaries matrices undo each other. */
    @Test
    public void thePrimariesMatricesAreInverses() {
        float[] a = HdrToneMap.BT2020_TO_BT709;
        float[] b = HdrToneMap.BT709_TO_BT2020;
        for (int row = 0; row < 3; row++) {
            for (int column = 0; column < 3; column++) {
                float sum = 0;
                for (int k = 0; k < 3; k++) {
                    sum += a[row * 3 + k] * b[k * 3 + column];
                }
                assertEquals(row == column ? 1f : 0f, sum, 2e-3f);
            }
        }
    }
}
