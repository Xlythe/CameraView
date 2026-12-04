package com.xlythe.view.camera.gl;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.Locale;

/**
 * The log curve a log recording is encoded with, and the LUT that shows it: Apple Log's
 * published curve, in BT.2020's primaries, which grading tools read as Apple Log.
 *
 * <p>A camera's HLG stream is taken back to scene light with BT.2100's inverse OETF and scaled
 * so that SDR's white is 1, as {@link HdrToneMap} scales it, which puts an 18% grey card at
 * 0.18. That is the reflectance the curve encodes: 18% grey at about 0.488, SDR's white at
 * about 0.694, and HLG's peak at about 0.73, with a quadratic toe below 1% so the shadows keep
 * their noise rather than crushing it. The primaries stay BT.2020's, the camera's own, so no
 * colour is moved.</p>
 *
 * <p>The LUT ({@link #cube}) goes the other way, from the curve to sRGB in BT.709's primaries,
 * clipped, as {@link HdrToneMap#TO_SDR} shows HLG on an SDR display: a log recording graded
 * with it looks as the same scene recorded in SDR would. The preview of a log recording is
 * drawn through this LUT, so it shows what the LUT will make of the file.</p>
 *
 * <p>The GLSL is ES 1.00, so it works in both kinds of program. Each function has a Java twin
 * that does the same arithmetic, for tests and for the LUT.</p>
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class LogCurve {
    /** Where the curve's toe starts: reflectance below it encodes as 0. */
    static final double R0 = -0.05641088;

    /** Where the toe meets the logarithm. */
    static final double RT = 0.01;

    /** The toe's scale. */
    static final double C = 47.28711236;

    /** The logarithm's offset. */
    static final double BETA = 0.00964052;

    /** The logarithm's scale. */
    static final double GAMMA = 0.08550479;

    /** The logarithm's lift. */
    static final double DELTA = 0.69336945;

    /** Where the toe meets the logarithm, in code values. */
    static final double PT = C * (RT - R0) * (RT - R0);

    /** How many samples the LUT has a side: 33, as grading tools ship. */
    public static final int LUT_SIZE = 33;

    /** Where the LUT is bundled in the library's assets. */
    public static final String LUT_ASSET = "cameraview/log-to-srgb.cube";

    /** The LUT's title, as a grading tool lists it. */
    private static final String LUT_TITLE = "CameraView Log to sRGB";

    /**
     * GLSL from HLG to the curve: {@code vec3 hlgToLog(vec3 hlg)}, a camera's HLG colour as the
     * log code values it records. Includes {@link HdrToneMap#EXTENDED_SRGB} for
     * {@code hlgToScene}, so a shader includes this rather than that.
     */
    public static final String TO_LOG = HdrToneMap.EXTENDED_SRGB
            + "float reflectanceToLog(float r) {\n"
            + "  if (r < " + R0 + ") {\n"
            + "    return 0.0;\n"
            + "  }\n"
            + "  if (r <= " + RT + ") {\n"
            + "    return " + C + " * (r - " + R0 + ") * (r - " + R0 + ");\n"
            + "  }\n"
            + "  return " + GAMMA + " * log2(r + " + BETA + ") + " + DELTA + ";\n"
            + "}\n"
            + "vec3 hlgToLog(vec3 hlg) {\n"
            + "  vec3 r = vec3(hlgToScene(hlg.r), hlgToScene(hlg.g), hlgToScene(hlg.b)) / "
            + HdrToneMap.SDR_WHITE + ";\n"
            + "  return vec3(reflectanceToLog(r.r), reflectanceToLog(r.g),"
            + " reflectanceToLog(r.b));\n"
            + "}\n";

    /** The look {@link #look} builds once; it never changes. */
    @VisibleForTesting
    static Look sLook;

    private LogCurve() {}

    /** Reflectance, where SDR's white is 1, as a log code value. */
    @AnyThread
    public static double encode(double reflectance) {
        if (reflectance < R0) {
            return 0;
        }
        if (reflectance <= RT) {
            return C * (reflectance - R0) * (reflectance - R0);
        }
        return GAMMA * Math.log(reflectance + BETA) / Math.log(2) + DELTA;
    }

    /** A log code value as reflectance, undoing {@link #encode}. */
    @AnyThread
    public static double decode(double code) {
        if (code <= 0) {
            return R0;
        }
        if (code <= PT) {
            return Math.sqrt(code / C) + R0;
        }
        return Math.pow(2, (code - DELTA) / GAMMA) - BETA;
    }

    /** {@code hlgToLog} from {@link #TO_LOG} in Java: an HLG colour as log code values. */
    @AnyThread
    @NonNull
    public static float[] fromHlg(@NonNull float[] hlg) {
        float[] log = new float[3];
        for (int i = 0; i < 3; i++) {
            log[i] = (float) encode(HdrToneMap.hlgToScene(hlg[i]) / HdrToneMap.SDR_WHITE);
        }
        return log;
    }

    /**
     * The LUT's answer for log code values: back to reflectance, into BT.709's primaries,
     * clipped to SDR's range and encoded as sRGB.
     */
    @AnyThread
    @NonNull
    public static float[] toSrgb(@NonNull float[] log) {
        double[] linear = new double[3];
        for (int i = 0; i < 3; i++) {
            linear[i] = decode(log[i]);
        }
        float[] m = HdrToneMap.BT2020_TO_BT709;
        float[] srgb = new float[3];
        for (int row = 0; row < 3; row++) {
            double value = m[row * 3] * linear[0] + m[row * 3 + 1] * linear[1]
                    + m[row * 3 + 2] * linear[2];
            srgb[row] = HdrToneMap.encodeSrgb((float) Math.max(0, Math.min(1, value)));
        }
        return srgb;
    }

    /**
     * The LUT as a {@code .cube} file: {@value #LUT_SIZE} samples a side, red fastest, as the
     * specification lays it out, each channel to six decimal places.
     */
    @AnyThread
    @NonNull
    public static String cube() {
        StringBuilder cube = new StringBuilder(LUT_SIZE * LUT_SIZE * LUT_SIZE * 28 + 256);
        cube.append("# Apple Log's published curve, in BT.2020's primaries, to sRGB in BT.709's,\n")
                .append("# clipped. Written by CameraView for its log recordings.\n")
                .append("TITLE \"").append(LUT_TITLE).append("\"\n")
                .append("LUT_3D_SIZE ").append(LUT_SIZE).append('\n')
                .append("DOMAIN_MIN 0.0 0.0 0.0\n")
                .append("DOMAIN_MAX 1.0 1.0 1.0\n");
        float[] log = new float[3];
        for (int b = 0; b < LUT_SIZE; b++) {
            for (int g = 0; g < LUT_SIZE; g++) {
                for (int r = 0; r < LUT_SIZE; r++) {
                    log[0] = r / (LUT_SIZE - 1f);
                    log[1] = g / (LUT_SIZE - 1f);
                    log[2] = b / (LUT_SIZE - 1f);
                    float[] srgb = toSrgb(log);
                    cube.append(String.format(Locale.US, "%.6f %.6f %.6f\n",
                            srgb[0], srgb[1], srgb[2]));
                }
            }
        }
        return cube.toString();
    }

    /** The look the preview of a log recording is drawn through: the LUT, and nothing else. */
    @WorkerThread
    @NonNull
    static synchronized Look look() {
        if (sLook == null) {
            try {
                ColorLut lut = ColorLut.fromCube(new ByteArrayInputStream(
                        cube().getBytes(Charset.forName("UTF-8"))));
                sLook = new Look.Builder().setLut(lut).build();
            } catch (IOException e) {
                throw new IllegalStateException("The log LUT would not read", e);
            }
        }
        return sLook;
    }
}
