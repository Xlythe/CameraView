package com.xlythe.view.camera.gl;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;

/**
 * Between a camera's BT.2020 HLG and SDR: how a frame drawn in HLG is shown on an output that is
 * SDR, and how SDR arithmetic is done on an HLG frame so that it comes out as it would have on an
 * SDR one.
 *
 * <p>The conversion is in scene light, the way a camera derives its SDR stream and its HLG one
 * from the same exposure: the HLG signal is taken back to scene light with BT.2100's inverse
 * OETF, scaled so that {@link #SDR_WHITE} is SDR's white, moved from BT.2020's primaries to
 * BT.709's, and encoded as sRGB. That is extended sRGB, {@link #EXTENDED_SRGB}, which is plain
 * sRGB from 0 to 1 and carries on past 1 for what is brighter than SDR's white, and below 0 for
 * colours outside BT.709. An SDR output shows it clipped to 0 to 1, {@link #TO_SDR}.</p>
 *
 * <p>There is no OOTF and no reference white from BT.2408 here, because those describe how a
 * programme graded for a 1000 cd/m² display is shown, and a camera's HLG stream is not graded
 * that way: measured on a Galaxy S25 Ultra, BT.2408's display-light mapping makes the camera's
 * HLG stream 60/255 brighter than the same camera's SDR stream, and this one brings it to about
 * 3/255.</p>
 *
 * <p>The GLSL here is ES 1.00, so it works in both kinds of program. Each function has a Java
 * twin that does the same arithmetic, for tests.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class HdrToneMap {
    /** HLG's a, from BT.2100. */
    static final float HLG_A = 0.17883277f;
    /** HLG's b. */
    static final float HLG_B = 0.28466892f;
    /** HLG's c. */
    static final float HLG_C = 0.55991073f;

    /**
     * The scene light, as BT.2100's inverse OETF gives it from 0 to 1, that a camera's SDR stream
     * shows as white: a camera exposes its HLG stream so that SDR's range fills three quarters of
     * HLG's. Measured on a Galaxy S25 Ultra, whose SDR stream matches its HLG one scaled by
     * 1 / 0.75 to about 3/255 across a scene; HLG has no fixed point for it of its own.
     */
    static final float SDR_WHITE = 0.75f;

    /**
     * Where an SDR output's toe ends, in SDR's linear light: about 10/255 in sRGB. Where a
     * pixel's brightest channel is below it, the HLG stream's noise, which a camera's own SDR
     * stream smooths away just above black, is squeezed towards black, and the colour of what is
     * left there is taken out. By the brightest channel rather than luminance, so that a dark but
     * saturated colour, a deep blue, is left alone. Measured on a
     * Galaxy S25 Ultra's back camera in the dark: with it, the tone-mapped frame's noise is 1.3
     * times the camera's SDR frame's and its JPEG 1.1 times the size, where without it they are
     * 1.7 times, and a recording thirty times the size. Nothing at 25/255 or above moves.
     */
    static final float TOE = 0.003f;

    /** BT.709 luma weights, for the grey the toe takes colour out towards. */
    private static final float[] BT709_LUMA = {0.2126f, 0.7152f, 0.0722f};

    /** BT.2020 to BT.709 primaries, in linear light, row by row. */
    static final float[] BT2020_TO_BT709 = {
            1.6605f, -0.5876f, -0.0728f,
            -0.1246f, 1.1329f, -0.0083f,
            -0.0182f, -0.1006f, 1.1187f,
    };

    /** BT.709 to BT.2020 primaries, in linear light, row by row. */
    static final float[] BT709_TO_BT2020 = {
            0.6274f, 0.3293f, 0.0433f,
            0.0691f, 0.9195f, 0.0114f,
            0.0164f, 0.0880f, 0.8956f,
    };

    /**
     * GLSL between HLG and extended sRGB: {@code vec3 hlgToExtendedSrgb(vec3 hlg)} and
     * {@code vec3 extendedSrgbToHlg(vec3 srgb)}, which undo each other up to HLG's peak, about
     * 1.13 in extended sRGB, where {@code extendedSrgbToHlg} clips. A fragment shader declares
     * its precision and then includes this.
     */
    public static final String EXTENDED_SRGB =
            "float hlgToScene(float e) {\n"
            + "  return e <= 0.5 ? e * e / 3.0\n"
            + "      : (exp((e - " + HLG_C + ") / " + HLG_A + ") + " + HLG_B + ") / 12.0;\n"
            + "}\n"
            + "float sceneToHlg(float l) {\n"
            + "  return l <= 1.0 / 12.0 ? sqrt(3.0 * l)\n"
            + "      : " + HLG_A + " * log(12.0 * l - " + HLG_B + ") + " + HLG_C + ";\n"
            + "}\n"
            + "float encodeSrgb(float c) {\n"
            + "  float a = abs(c);\n"
            + "  return sign(c)\n"
            + "      * (a <= 0.0031308 ? a * 12.92 : 1.055 * pow(a, 1.0 / 2.4) - 0.055);\n"
            + "}\n"
            + "float decodeSrgb(float c) {\n"
            + "  float a = abs(c);\n"
            + "  return sign(c) * (a <= 0.04045 ? a / 12.92 : pow((a + 0.055) / 1.055, 2.4));\n"
            + "}\n"
            + "vec3 hlgToExtendedSrgb(vec3 hlg) {\n"
            + "  vec3 scene = vec3(hlgToScene(hlg.r), hlgToScene(hlg.g), hlgToScene(hlg.b));\n"
            + "  vec3 linear = " + glslMatrix(BT2020_TO_BT709) + " * scene / " + SDR_WHITE
            + ";\n"
            + "  return vec3(encodeSrgb(linear.r), encodeSrgb(linear.g), encodeSrgb(linear.b));\n"
            + "}\n"
            + "vec3 extendedSrgbToHlg(vec3 srgb) {\n"
            + "  vec3 linear = vec3(decodeSrgb(srgb.r), decodeSrgb(srgb.g), decodeSrgb(srgb.b));\n"
            + "  vec3 scene = clamp(" + glslMatrix(BT709_TO_BT2020) + " * linear * " + SDR_WHITE
            + ", 0.0, 1.0);\n"
            + "  return vec3(sceneToHlg(scene.r), sceneToHlg(scene.g), sceneToHlg(scene.b));\n"
            + "}\n";

    /**
     * GLSL that shows an HLG colour on an SDR output: {@code vec3 hlgToSdr(vec3 hlg)}, which is
     * extended sRGB clipped to SDR's range, with a toe ({@link #TOE}) just above black. Includes
     * {@link #EXTENDED_SRGB}, so a shader includes one or the other.
     */
    public static final String TO_SDR = EXTENDED_SRGB
            + "vec3 hlgToSdr(vec3 hlg) {\n"
            + "  vec3 scene = vec3(hlgToScene(hlg.r), hlgToScene(hlg.g), hlgToScene(hlg.b));\n"
            + "  vec3 linear = clamp(" + glslMatrix(BT2020_TO_BT709) + " * scene / "
            + SDR_WHITE + ", 0.0, 1.0);\n"
            + "  float peak = max(max(linear.r, linear.g), linear.b);\n"
            + "  float squeezed = peak / " + TOE + ";\n"
            + "  vec3 coloured = linear * (1.0 - exp(-squeezed * squeezed));\n"
            + "  vec3 grey = vec3(dot(coloured, vec3(" + BT709_LUMA[0] + ", " + BT709_LUMA[1]
            + ", " + BT709_LUMA[2] + ")));\n"
            + "  vec3 sdr = mix(grey, coloured, smoothstep(0.0, 2.0, squeezed));\n"
            + "  return vec3(encodeSrgb(sdr.r), encodeSrgb(sdr.g), encodeSrgb(sdr.b));\n"
            + "}\n";

    private HdrToneMap() {}

    /** {@code hlgToSdr} from {@link #TO_SDR} in Java: an HLG colour, 0 to 1 a channel, as sRGB. */
    @AnyThread
    @NonNull
    public static float[] toSdr(@NonNull float[] hlg) {
        float[] linear = multiply(BT2020_TO_BT709,
                new float[] {hlgToScene(hlg[0]), hlgToScene(hlg[1]), hlgToScene(hlg[2])});
        for (int i = 0; i < 3; i++) {
            linear[i] = Math.max(0, Math.min(1, linear[i] / SDR_WHITE));
        }
        float peak = Math.max(linear[0], Math.max(linear[1], linear[2]));
        float squeezed = peak / TOE;
        float scale = 1 - (float) Math.exp(-squeezed * squeezed);
        float grey = 0;
        for (int i = 0; i < 3; i++) {
            linear[i] *= scale;
            grey += BT709_LUMA[i] * linear[i];
        }
        float t = Math.max(0, Math.min(1, squeezed / 2));
        float keep = t * t * (3 - 2 * t);
        float[] out = new float[3];
        for (int i = 0; i < 3; i++) {
            out[i] = encodeSrgb(grey + (linear[i] - grey) * keep);
        }
        return out;
    }

    /** {@code hlgToExtendedSrgb} from {@link #EXTENDED_SRGB} in Java. */
    @AnyThread
    @NonNull
    public static float[] toExtendedSrgb(@NonNull float[] hlg) {
        float[] linear = multiply(BT2020_TO_BT709,
                new float[] {hlgToScene(hlg[0]), hlgToScene(hlg[1]), hlgToScene(hlg[2])});
        float[] out = new float[3];
        for (int i = 0; i < 3; i++) {
            out[i] = encodeSrgb(linear[i] / SDR_WHITE);
        }
        return out;
    }

    /** {@code extendedSrgbToHlg} from {@link #EXTENDED_SRGB} in Java. */
    @AnyThread
    @NonNull
    public static float[] fromExtendedSrgb(@NonNull float[] srgb) {
        float[] scene = multiply(BT709_TO_BT2020, new float[] {
                decodeSrgb(srgb[0]), decodeSrgb(srgb[1]), decodeSrgb(srgb[2])});
        float[] out = new float[3];
        for (int i = 0; i < 3; i++) {
            out[i] = sceneToHlg(Math.max(0, Math.min(1, scene[i] * SDR_WHITE)));
        }
        return out;
    }

    /** BT.2100's HLG inverse OETF: a signal to scene light, 0 to 1. */
    static float hlgToScene(float e) {
        return e <= 0.5f ? e * e / 3
                : ((float) Math.exp((e - HLG_C) / HLG_A) + HLG_B) / 12;
    }

    /** BT.2100's HLG OETF: scene light to a signal. */
    static float sceneToHlg(float l) {
        return l <= 1f / 12 ? (float) Math.sqrt(3 * l)
                : HLG_A * (float) Math.log(12 * l - HLG_B) + HLG_C;
    }

    /** sRGB's encoding, mirrored below 0. */
    static float encodeSrgb(float c) {
        float a = Math.abs(c);
        return Math.signum(c)
                * (a <= 0.0031308f ? a * 12.92f : 1.055f * (float) Math.pow(a, 1 / 2.4f) - 0.055f);
    }

    /** sRGB's decoding, mirrored below 0. */
    static float decodeSrgb(float c) {
        float a = Math.abs(c);
        return Math.signum(c)
                * (a <= 0.04045f ? a / 12.92f : (float) Math.pow((a + 0.055f) / 1.055f, 2.4f));
    }

    /** A row-major 3x3 matrix times a column vector. */
    @NonNull
    private static float[] multiply(@NonNull float[] m, @NonNull float[] v) {
        return new float[] {
                m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
                m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
                m[6] * v[0] + m[7] * v[1] + m[8] * v[2],
        };
    }

    /**
     * A row-major 3x3 matrix as a GLSL mat3, which takes its arguments column by column, so that
     * {@code matrix * vector} in GLSL is the same product as {@link #multiply}.
     */
    @NonNull
    private static String glslMatrix(@NonNull float[] m) {
        return "mat3(" + m[0] + ", " + m[3] + ", " + m[6] + ", "
                + m[1] + ", " + m[4] + ", " + m[7] + ", "
                + m[2] + ", " + m[5] + ", " + m[8] + ")";
    }
}
