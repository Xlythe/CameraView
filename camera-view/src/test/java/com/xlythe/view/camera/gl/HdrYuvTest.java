package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.hardware.DataSpace;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * Turning a frame's sampled Y'CbCr into R'G'B', as its dataspace says, and telling HLG and PQ
 * frames from the rest.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class HdrYuvTest {
    /** How far a converted value may be from what was encoded, given 10-bit rounding. */
    private static final float TOLERANCE = 0.003f;

    /** BT.2020 HLG in limited range, as a decoder's HLG frames are. */
    private static final int ITU_HLG = DataSpace.pack(DataSpace.STANDARD_BT2020,
            DataSpace.TRANSFER_HLG, DataSpace.RANGE_LIMITED);

    @Test
    public void theDataspaceFieldsAreThePlatforms() {
        assertEquals(DataSpace.STANDARD_BT2020, HdrYuv.STANDARD_BT2020);
        assertEquals(DataSpace.TRANSFER_ST2084, HdrYuv.TRANSFER_ST2084);
        assertEquals(DataSpace.TRANSFER_HLG, HdrYuv.TRANSFER_HLG);
        assertEquals(DataSpace.RANGE_FULL, HdrYuv.RANGE_FULL);
        for (int dataspace : new int[] {DataSpace.DATASPACE_BT2020_HLG, ITU_HLG,
                DataSpace.DATASPACE_BT2020_PQ, DataSpace.DATASPACE_BT709,
                DataSpace.DATASPACE_DISPLAY_P3, DataSpace.DATASPACE_SRGB}) {
            assertEquals(DataSpace.getStandard(dataspace), dataspace & HdrYuv.STANDARD_MASK);
            assertEquals(DataSpace.getTransfer(dataspace), dataspace & HdrYuv.TRANSFER_MASK);
            assertEquals(DataSpace.getRange(dataspace), dataspace & HdrYuv.RANGE_MASK);
        }
    }

    @Test
    public void bt2020HlgAndPqFramesAreHdr() {
        assertEquals(HdrEglSurface.HLG, HdrYuv.colorSpaceOf(DataSpace.DATASPACE_BT2020_HLG));
        assertEquals(HdrEglSurface.HLG, HdrYuv.colorSpaceOf(ITU_HLG));
        assertEquals(HdrEglSurface.PQ, HdrYuv.colorSpaceOf(DataSpace.DATASPACE_BT2020_PQ));
        assertEquals(HdrEglSurface.PQ, HdrYuv.colorSpaceOf(DataSpace.pack(
                DataSpace.STANDARD_BT2020, DataSpace.TRANSFER_ST2084, DataSpace.RANGE_LIMITED)));
    }

    @Test
    public void framesInAnyOtherDataspaceAreNot() {
        assertEquals(HdrEglSurface.NONE, HdrYuv.colorSpaceOf(0));
        assertEquals(HdrEglSurface.NONE, HdrYuv.colorSpaceOf(DataSpace.DATASPACE_BT709));
        assertEquals(HdrEglSurface.NONE, HdrYuv.colorSpaceOf(DataSpace.DATASPACE_BT2020));
        // HLG, but in BT.709's primaries, which the BT.2020 surface would misplace.
        assertEquals(HdrEglSurface.NONE, HdrYuv.colorSpaceOf(DataSpace.pack(
                DataSpace.STANDARD_BT709, DataSpace.TRANSFER_HLG, DataSpace.RANGE_LIMITED)));
        // BT.2020's constant-luminance form, which is no matrix at all.
        assertEquals(HdrEglSurface.NONE, HdrYuv.colorSpaceOf(DataSpace.pack(
                DataSpace.STANDARD_BT2020_CONSTANT_LUMINANCE, DataSpace.TRANSFER_HLG,
                DataSpace.RANGE_LIMITED)));
    }

    /**
     * The patches of the device tests' clips, encoded in limited range, convert back to the
     * R'G'B' they were made from.
     */
    @Test
    public void limitedRangeCodeValuesConvertToWhatTheyWereMadeFrom() {
        expect(ITU_HLG, 852, 512, 512, 0.9f, 0.9f, 0.9f);
        expect(ITU_HLG, 366, 443, 758, 0.75f, 0.2f, 0.2f);
        expect(ITU_HLG, 566, 334, 285, 0.2f, 0.75f, 0.2f);
        expect(ITU_HLG, 268, 758, 492, 0.2f, 0.2f, 0.75f);
        expect(ITU_HLG, 692, 266, 532, 0.75f, 0.75f, 0.2f);
        expect(ITU_HLG, 152, 512, 512, 0.1f, 0.1f, 0.1f);
        // Black and white at the ends of limited range.
        expect(ITU_HLG, 64, 512, 512, 0f, 0f, 0f);
        expect(ITU_HLG, 940, 512, 512, 1f, 1f, 1f);
    }

    /** A dataspace that says nothing about range is taken as limited, as H.273 has it. */
    @Test
    public void anUnsaidRangeIsLimited() {
        int unsaid = DataSpace.pack(DataSpace.STANDARD_BT2020, DataSpace.TRANSFER_HLG,
                DataSpace.RANGE_UNSPECIFIED);
        expect(unsaid, 366, 443, 758, 0.75f, 0.2f, 0.2f);
    }

    @Test
    public void fullRangeCodeValuesAreUsedAsTheyAre() {
        int full = DataSpace.DATASPACE_BT2020_HLG;
        expect(full, 0, 512, 512, 0f, 0f, 0f);
        expect(full, 1023, 512, 512, 1f, 1f, 1f);
        // R' = 0.75, G' = B' = 0.2 in full range, from BT.2020's equations.
        float y = 0.2627f * 0.75f + 0.6780f * 0.2f + 0.0593f * 0.2f;
        float cb = (0.2f - y) / 1.8814f;
        float cr = (0.75f - y) / 1.4746f;
        float[] rgb = HdrYuv.convert(full, y, cb + 512f / 1023f, cr + 512f / 1023f);
        assertEquals(0.75f, rgb[0], 1e-4f);
        assertEquals(0.2f, rgb[1], 1e-4f);
        assertEquals(0.2f, rgb[2], 1e-4f);
    }

    @Test
    public void onlyAGpuWithYuvTargetSamplesRawYuv() {
        assertTrue(HdrYuv.canSample("GL_OES_EGL_image_external GL_EXT_YUV_target GL_KHR_debug"));
        assertFalse(HdrYuv.canSample("GL_OES_EGL_image_external GL_EXT_YUV_target2"));
        assertFalse(HdrYuv.canSample(null));
    }

    @Test
    public void theSampleFunctionDeclaresWhatItIsGiven() {
        assertTrue(HdrYuv.SAMPLE_FUNCTION.contains("__samplerExternal2DY2YEXT uTexture;"));
        assertTrue(HdrYuv.SAMPLE_FUNCTION.contains("mat3 uYuvToRgb;"));
        assertTrue(HdrYuv.SAMPLE_FUNCTION.contains("vec3 uYuvOffset;"));
        assertTrue(HdrYuv.SAMPLE_FUNCTION.contains("vec3 sampleHdr(vec2 uv)"));
    }

    private static void expect(int dataspace, int y, int cb, int cr, float r, float g, float b) {
        float[] rgb = HdrYuv.convert(dataspace, y / 1023f, cb / 1023f, cr / 1023f);
        String code = y + ", " + cb + ", " + cr;
        assertEquals(code + " red", r, rgb[0], TOLERANCE);
        assertEquals(code + " green", g, rgb[1], TOLERANCE);
        assertEquals(code + " blue", b, rgb[2], TOLERANCE);
    }
}
