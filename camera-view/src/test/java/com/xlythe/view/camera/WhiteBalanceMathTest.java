package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.hardware.camera2.CameraMetadata;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * Working out white balance from a sensor's calibration, as a DNG reader does: white at a colour
 * temperature and tint, and the gains and transform that make it neutral. The sensor here is
 * linear sRGB itself, so the answers are known exactly.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class WhiteBalanceMathTest {
    /** CIE XYZ with a D65 white to linear sRGB: this sensor's ColorMatrix. */
    static final double[] XYZ_TO_SRGB = {
            3.2404542, -1.5371385, -0.4985314,
            -0.9692660, 1.8760108, 0.0415560,
            0.0556434, -0.2040259, 1.0572252,
    };

    /** Linear sRGB to CIE XYZ with a D50 white: this sensor's ForwardMatrix. */
    static final double[] SRGB_TO_XYZ_D50 = {
            0.4360747, 0.3850649, 0.1430804,
            0.2225045, 0.7168786, 0.0606169,
            0.0139322, 0.0971045, 0.7141733,
    };

    private static final double[] IDENTITY = {1, 0, 0, 0, 1, 0, 0, 0, 1};

    /** D65 white in XYZ. */
    private static final double[] D65 = {0.95047, 1, 1.08883};

    /** Illuminant A is a black body at 2856 K, at x 0.44757, y 0.40745. */
    @Test
    public void whiteOnTheLocusIsABlackBodys() {
        double[] xyz = whiteXyz(2856, 0);
        double sum = xyz[0] + xyz[1] + xyz[2];
        assertEquals(0.44757, xyz[0] / sum, 5e-4);
        assertEquals(0.40745, xyz[1] / sum, 5e-4);
    }

    /** A positive D_uv lies above the locus, towards green, by as much as asked. */
    @Test
    public void aPositiveDuvIsGreener() {
        double[] onLocus = uv(whiteXyz(5000, 0));
        double[] greener = uv(whiteXyz(5000, 0.01));
        double[] pinker = uv(whiteXyz(5000, -0.01));
        assertEquals(0.01, Math.hypot(greener[0] - onLocus[0], greener[1] - onLocus[1]), 1e-4);
        assertTrue("above the locus", greener[1] > onLocus[1]);
        assertTrue("below the locus", pinker[1] < onLocus[1]);
    }

    /** A sensor balanced for its own white needs no gains and no change of colour. */
    @Test
    public void theSensorsOwnWhiteNeedsNothing() {
        float[][] balance = WhiteBalanceRequest.balance(XYZ_TO_SRGB, SRGB_TO_XYZ_D50, IDENTITY,
                D65);
        assertNotNull(balance);
        assertEquals(1f, balance[0][0], 1e-3f);
        assertEquals(1f, balance[0][1], 0f);
        assertEquals(1f, balance[0][2], 1e-3f);
        for (int i = 0; i < 9; i++) {
            assertEquals("element " + i, IDENTITY[i], balance[1][i], 2e-3);
        }
    }

    /** Tungsten light is red and short of blue, so its gains cut red and lift blue. */
    @Test
    public void warmLightLiftsBlueAndCutsRed() {
        float[][] balance = WhiteBalanceRequest.balance(XYZ_TO_SRGB, SRGB_TO_XYZ_D50, IDENTITY,
                whiteXyz(2856, 0));
        assertNotNull(balance);
        assertEquals(0.448f, balance[0][0], 0.01f);
        assertEquals(3.54f, balance[0][2], 0.05f);
    }

    /**
     * Whatever the sensor's calibration, white balanced by the gains comes out white: the
     * transform takes equal balanced colours to equal sRGB.
     */
    @Test
    public void whiteStaysWhiteThroughTheTransform() {
        double[] calibration = {1.1, 0, 0, 0, 1, 0, 0, 0, 0.9};
        for (double kelvin : new double[] {2500, 4000, 6500, 9000}) {
            float[][] balance = WhiteBalanceRequest.balance(XYZ_TO_SRGB, SRGB_TO_XYZ_D50,
                    calibration, whiteXyz(kelvin, 0.004));
            assertNotNull(balance);
            for (int row = 0; row < 3; row++) {
                double sum = balance[1][3 * row] + balance[1][3 * row + 1]
                        + balance[1][3 * row + 2];
                assertEquals(kelvin + " K, row " + row, 1, sum, 2e-3);
            }
        }
    }

    /** A magenta tint balances for greener light, so red and blue gain on green. */
    @Test
    public void aMagentaTintLiftsRedAndBlue() {
        float[][] none = WhiteBalanceRequest.balance(XYZ_TO_SRGB, SRGB_TO_XYZ_D50, IDENTITY,
                whiteXyz(5000, 0));
        float[][] magenta = WhiteBalanceRequest.balance(XYZ_TO_SRGB, SRGB_TO_XYZ_D50, IDENTITY,
                whiteXyz(5000, 50 * 0.01 / 50));
        assertNotNull(none);
        assertNotNull(magenta);
        assertTrue(magenta[0][0] > none[0][0]);
        assertTrue(magenta[0][2] > none[0][2]);
    }

    /** A white the sensor can't see is no white at all. */
    @Test
    public void aWhiteOutsideTheSensorGivesNothing() {
        double[] blind = {0, 0, 0, 0, 1, 0, 0, 0, 1};
        assertNull(WhiteBalanceRequest.balance(blind, SRGB_TO_XYZ_D50, IDENTITY, D65));
    }

    /** The reference illuminants take the DNG SDK's temperatures, and unknown ones none. */
    @Test
    public void illuminantsHaveTheirTemperatures() {
        assertEquals(2850, WhiteBalanceRequest.illuminantKelvin(
                CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_A), 0);
        assertEquals(6500, WhiteBalanceRequest.illuminantKelvin(
                CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D65), 0);
        assertEquals(5000, WhiteBalanceRequest.illuminantKelvin(
                CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D50), 0);
        assertEquals(0, WhiteBalanceRequest.illuminantKelvin(null), 0);
        assertEquals(0, WhiteBalanceRequest.illuminantKelvin(99), 0);
    }

    private static double[] whiteXyz(double kelvin, double duv) {
        return WhiteBalanceRequest.whiteXyz(kelvin, duv);
    }

    /** CIE 1960 uv of an XYZ. */
    private static double[] uv(double[] xyz) {
        double denominator = xyz[0] + 15 * xyz[1] + 3 * xyz[2];
        return new double[] {4 * xyz[0] / denominator, 6 * xyz[1] / denominator};
    }
}
