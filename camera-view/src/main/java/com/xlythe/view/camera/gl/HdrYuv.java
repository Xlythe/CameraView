package com.xlythe.view.camera.gl;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;

/**
 * Frames whose Y'CbCr is BT.2020 HLG or PQ, as a decoder or a camera hands them to an external
 * texture, turned into R'G'B' by the shader that samples them.
 *
 * <p>How a GPU converts an external texture's Y'CbCr into RGB when it is sampled the usual way is
 * the GPU's own choice: which matrix, which range, and whether it applies the transfer. So frames
 * are sampled as they are stored, through GL_EXT_YUV_target, and converted with the matrix and
 * range the frame's dataspace names. The transfer is left as it is, for a surface in that same
 * colour space, such as an {@link HdrEglSurface}.</p>
 *
 * <p>A SurfaceTexture names each frame's dataspace from Android 13, {@link #MIN_SDK}.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class HdrYuv {
    /** The first release whose SurfaceTexture says which dataspace each frame is in. */
    public static final int MIN_SDK = 33;

    /** The GL extension that samples an external texture's Y'CbCr without converting it. */
    public static final String EXTENSION_YUV_TARGET = "GL_EXT_YUV_target";

    /**
     * GLSL ES 3.0 that samples a frame as raw Y'CbCr and converts it to R'G'B' with
     * {@code uYuvToRgb} and {@code uYuvOffset}, set from {@link #yuvToRgb}. A fragment shader
     * includes it after its {@code #version} and {@code #extension} lines, and calls
     * {@code sampleHdr(uv)}.
     */
    public static final String SAMPLE_FUNCTION =
            "uniform __samplerExternal2DY2YEXT uTexture;\n"
            + "uniform mat3 uYuvToRgb;\n"
            + "uniform vec3 uYuvOffset;\n"
            + "vec3 sampleHdr(vec2 uv) {\n"
            + "  return clamp(uYuvToRgb * (texture(uTexture, uv).xyz - uYuvOffset), 0.0, 1.0);\n"
            + "}\n";

    // A dataspace's fields, as android.hardware.DataSpace names them from Android 13. Named here
    // so that the code reading them loads on every release.

    /** DataSpace.STANDARD_MASK. */
    static final int STANDARD_MASK = 63 << 16;
    /** DataSpace.STANDARD_BT2020: BT.2020 primaries, non-constant luminance. */
    static final int STANDARD_BT2020 = 6 << 16;
    /** DataSpace.TRANSFER_MASK. */
    static final int TRANSFER_MASK = 31 << 22;
    /** DataSpace.TRANSFER_ST2084, which is PQ. */
    static final int TRANSFER_ST2084 = 7 << 22;
    /** DataSpace.TRANSFER_HLG. */
    static final int TRANSFER_HLG = 8 << 22;
    /** DataSpace.RANGE_MASK. */
    static final int RANGE_MASK = 7 << 27;
    /** DataSpace.RANGE_FULL. */
    static final int RANGE_FULL = 1 << 27;

    /** BT.2020's red luma weight. */
    private static final float BT2020_KR = 0.2627f;
    /** BT.2020's blue luma weight. */
    private static final float BT2020_KB = 0.0593f;

    private HdrYuv() {}

    /** Whether a GPU with these GL extensions samples raw Y'CbCr. */
    @AnyThread
    public static boolean canSample(@Nullable String glExtensions) {
        return HdrEglSurface.hasExtension(glExtensions, EXTENSION_YUV_TARGET);
    }

    /**
     * The colour space frames in a dataspace are drawn in: HLG or PQ for BT.2020 with that
     * transfer, and none for anything else, a dataspace that says nothing included.
     */
    @HdrEglSurface.ColorSpace
    @AnyThread
    public static int colorSpaceOf(int dataspace) {
        if ((dataspace & STANDARD_MASK) != STANDARD_BT2020) {
            return HdrEglSurface.NONE;
        }
        switch (dataspace & TRANSFER_MASK) {
            case TRANSFER_HLG:
                return HdrEglSurface.HLG;
            case TRANSFER_ST2084:
                return HdrEglSurface.PQ;
            default:
                return HdrEglSurface.NONE;
        }
    }

    /**
     * How a frame's sampled Y'CbCr becomes R'G'B', for {@link #SAMPLE_FUNCTION}'s
     * {@code rgb = uYuvToRgb * (yuv - uYuvOffset)}: twelve floats, the 3x3 matrix in column order
     * and then the offset.
     *
     * <p>BT.2020's matrix, in its non-constant-luminance form, which HLG and PQ video uses. A frame
     * whose dataspace says full range has its code values used as they are; one that says limited,
     * or nothing about range, is expanded from limited range, which is what H.273 means by a
     * video that does not set its full-range flag. The values are 10-bit, as HLG and PQ video is:
     * sampled values are code values over 1023, and limited range puts black at 64, white at 940,
     * and chroma between 64 and 960 around 512.</p>
     */
    @NonNull
    @AnyThread
    public static float[] yuvToRgb(int dataspace) {
        boolean full = (dataspace & RANGE_MASK) == RANGE_FULL;
        float lumaScale = full ? 1f : 1023f / 876f;
        float chromaScale = full ? 1f : 1023f / 896f;
        float lumaOffset = full ? 0f : 64f / 1023f;
        float chromaOffset = 512f / 1023f;
        float kr = BT2020_KR;
        float kb = BT2020_KB;
        float kg = 1f - kr - kb;
        float crToR = 2f * (1f - kr);
        float cbToB = 2f * (1f - kb);
        float cbToG = -cbToB * kb / kg;
        float crToG = -crToR * kr / kg;
        return new float[] {
                // Y' goes into each of R', G' and B' alike.
                lumaScale, lumaScale, lumaScale,
                // Cb.
                0f, cbToG * chromaScale, cbToB * chromaScale,
                // Cr.
                crToR * chromaScale, crToG * chromaScale, 0f,
                // The offset.
                lumaOffset, chromaOffset, chromaOffset,
        };
    }

    /** Applies {@link #yuvToRgb} to one sample, as the shader does but without the clamp. */
    @VisibleForTesting
    @NonNull
    static float[] convert(int dataspace, float y, float cb, float cr) {
        float[] m = yuvToRgb(dataspace);
        float dy = y - m[9];
        float dcb = cb - m[10];
        float dcr = cr - m[11];
        return new float[] {
                m[0] * dy + m[3] * dcb + m[6] * dcr,
                m[1] * dy + m[4] * dcb + m[7] * dcr,
                m[2] * dy + m[5] * dcb + m[8] * dcr,
        };
    }
}
