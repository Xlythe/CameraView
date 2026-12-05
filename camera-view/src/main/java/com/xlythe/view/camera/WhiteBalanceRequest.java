package com.xlythe.view.camera;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.params.ColorSpaceTransform;
import android.hardware.camera2.params.RggbChannelVector;
import android.os.Build;
import android.util.Range;
import android.util.Rational;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;

import java.util.EnumSet;
import java.util.Set;

/**
 * What a Camera2 camera is asked for to balance white as the app chose, for the Camera2 and
 * CameraX backends alike.
 *
 * <p>A preset is one of auto white balance's own modes. A colour temperature goes through the
 * camera's CCT mode where it has one. Otherwise it is worked out from the sensor's calibration,
 * as a DNG reader would: the gains that make that temperature's white neutral, and a transform
 * from the balanced sensor colours to linear sRGB. A camera that can do neither is asked for
 * nothing, and balances white itself.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
@RequiresApi(21)
@AnyThread
public final class WhiteBalanceRequest {
    /** The warmest colour temperature worked out from a sensor's calibration, in kelvin. */
    @VisibleForTesting
    static final int MIN_CALIBRATED_KELVIN = 2000;

    /** The coolest colour temperature worked out from a sensor's calibration, in kelvin. */
    @VisibleForTesting
    static final int MAX_CALIBRATED_KELVIN = 10000;

    /** The furthest a tint goes either way, as Camera2 defines it. */
    public static final int MAX_TINT = 50;

    /** How far off the Planckian locus, in D_uv, a tint of 1 moves white: ±50 is ±0.01. */
    private static final double DUV_PER_TINT = 0.01 / MAX_TINT;

    /** CIE XYZ with a D50 white to linear sRGB, adapted to sRGB's D65 white by Bradford. */
    private static final double[] XYZ_D50_TO_LINEAR_SRGB = {
            3.1338561, -1.6168667, -0.4906146,
            -0.9787684, 1.9161415, 0.0334540,
            0.0719453, -0.2289914, 1.4052427,
    };

    /** The denominator of each element of a transform handed to the camera. */
    private static final int TRANSFORM_DENOMINATOR = 10_000;

    /** The {@code CONTROL_AWB_MODE} to ask for. */
    public final int awbMode;

    /** The {@code COLOR_CORRECTION_MODE} to ask for, or null for the camera's own. */
    @Nullable public final Integer colorCorrectionMode;

    /** The {@code COLOR_CORRECTION_COLOR_TEMPERATURE} to ask for, or null. */
    @Nullable public final Integer colorTemperature;

    /** The {@code COLOR_CORRECTION_COLOR_TINT} to ask for, or null. */
    @Nullable public final Integer colorTint;

    /** The {@code COLOR_CORRECTION_GAINS} to ask for, or null. */
    @Nullable public final RggbChannelVector gains;

    /** The {@code COLOR_CORRECTION_TRANSFORM} to ask for, or null. */
    @Nullable public final ColorSpaceTransform transform;

    private WhiteBalanceRequest(int awbMode, @Nullable Integer colorCorrectionMode,
            @Nullable Integer colorTemperature, @Nullable Integer colorTint,
            @Nullable RggbChannelVector gains, @Nullable ColorSpaceTransform transform) {
        this.awbMode = awbMode;
        this.colorCorrectionMode = colorCorrectionMode;
        this.colorTemperature = colorTemperature;
        this.colorTint = colorTint;
        this.gains = gains;
        this.transform = transform;
    }

    /**
     * What to ask a camera for, or null to leave white balance to the camera: auto with no
     * colour temperature, or nothing the camera can do.
     *
     * @param kelvin the colour temperature, or {@link CameraView#COLOR_TEMPERATURE_AUTO} for the
     *     preset. Outside the camera's range it is taken at the nearer end.
     * @param tint how far to tint a colour temperature, from -50 (green) to 50 (magenta)
     */
    @Nullable
    public static WhiteBalanceRequest of(@NonNull CameraCharacteristics characteristics,
            @NonNull CameraView.WhiteBalance preset, int kelvin, int tint) {
        if (kelvin != CameraView.COLOR_TEMPERATURE_AUTO) {
            int clampedTint = Math.max(-MAX_TINT, Math.min(MAX_TINT, tint));
            if (Build.VERSION.SDK_INT >= 36 && hasCctMode(characteristics)) {
                return cct(characteristics, kelvin, clampedTint);
            }
            if (hasCalibration(characteristics)) {
                WhiteBalanceRequest calibrated = calibrated(characteristics,
                        clamp(kelvin, MIN_CALIBRATED_KELVIN, MAX_CALIBRATED_KELVIN), clampedTint);
                if (calibrated != null) {
                    return calibrated;
                }
            }
        }
        if (preset == CameraView.WhiteBalance.AUTO
                || !supportedPresets(characteristics).contains(preset)) {
            return null;
        }
        return new WhiteBalanceRequest(awbMode(preset), null, null, null, null, null);
    }

    /** The presets a camera offers, which always include auto. */
    @NonNull
    public static Set<CameraView.WhiteBalance> supportedPresets(
            @NonNull CameraCharacteristics characteristics) {
        Set<CameraView.WhiteBalance> presets = EnumSet.of(CameraView.WhiteBalance.AUTO);
        int[] modes = characteristics.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES);
        if (modes == null) {
            return presets;
        }
        for (CameraView.WhiteBalance preset : CameraView.WhiteBalance.values()) {
            if (contains(modes, awbMode(preset))) {
                presets.add(preset);
            }
        }
        return presets;
    }

    /**
     * The colour temperatures a camera balances white for, in kelvin, or null where it can't be
     * told one.
     */
    @Nullable
    public static Range<Integer> colorTemperatureRange(
            @NonNull CameraCharacteristics characteristics) {
        if (Build.VERSION.SDK_INT >= 36 && hasCctMode(characteristics)) {
            return characteristics.get(
                    CameraCharacteristics.COLOR_CORRECTION_COLOR_TEMPERATURE_RANGE);
        }
        if (hasCalibration(characteristics)) {
            return new Range<>(MIN_CALIBRATED_KELVIN, MAX_CALIBRATED_KELVIN);
        }
        return null;
    }

    /** Auto white balance's own mode for a preset. */
    private static int awbMode(@NonNull CameraView.WhiteBalance preset) {
        switch (preset) {
            case DAYLIGHT:
                return CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT;
            case CLOUDY:
                return CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT;
            case SHADE:
                return CameraMetadata.CONTROL_AWB_MODE_SHADE;
            case TWILIGHT:
                return CameraMetadata.CONTROL_AWB_MODE_TWILIGHT;
            case TUNGSTEN:
                return CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT;
            case FLUORESCENT:
                return CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT;
            case WARM_FLUORESCENT:
                return CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT;
            case AUTO:
            default:
                return CameraMetadata.CONTROL_AWB_MODE_AUTO;
        }
    }

    /** Whether the camera balances white for a colour temperature itself. */
    @RequiresApi(36)
    private static boolean hasCctMode(@NonNull CameraCharacteristics characteristics) {
        int[] modes = characteristics.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_MODES);
        return modes != null && contains(modes, CameraMetadata.COLOR_CORRECTION_MODE_CCT)
                && canTurnAutoWhiteBalanceOff(characteristics)
                && characteristics.get(
                        CameraCharacteristics.COLOR_CORRECTION_COLOR_TEMPERATURE_RANGE) != null;
    }

    /** The camera's CCT mode, at a temperature held to its range. */
    @RequiresApi(36)
    @NonNull
    private static WhiteBalanceRequest cct(@NonNull CameraCharacteristics characteristics,
            int kelvin, int tint) {
        Range<Integer> range = characteristics.get(
                CameraCharacteristics.COLOR_CORRECTION_COLOR_TEMPERATURE_RANGE);
        int clamped = range == null ? kelvin : range.clamp(kelvin);
        return new WhiteBalanceRequest(CameraMetadata.CONTROL_AWB_MODE_OFF,
                CameraMetadata.COLOR_CORRECTION_MODE_CCT, clamped, tint, null, null);
    }

    /**
     * Whether the camera takes gains and a transform of the app's, and publishes the calibration
     * to work them out from.
     */
    private static boolean hasCalibration(@NonNull CameraCharacteristics characteristics) {
        int[] capabilities =
                characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        return capabilities != null && contains(capabilities,
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING)
                && canTurnAutoWhiteBalanceOff(characteristics)
                && characteristics.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1) != null
                && characteristics.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1) != null
                && illuminantKelvin(characteristics.get(
                        CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)) > 0;
    }

    private static boolean canTurnAutoWhiteBalanceOff(
            @NonNull CameraCharacteristics characteristics) {
        int[] modes = characteristics.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES);
        return modes != null && contains(modes, CameraMetadata.CONTROL_AWB_MODE_OFF);
    }

    /**
     * Gains and a transform for a colour temperature, from the sensor's calibration as the DNG
     * specification defines it, or null if the calibration gives nonsense.
     */
    @Nullable
    private static WhiteBalanceRequest calibrated(@NonNull CameraCharacteristics characteristics,
            int kelvin, int tint) {
        double[] colorMatrix1 = matrix(
                characteristics.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1));
        double[] forwardMatrix1 = matrix(
                characteristics.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1));
        double[] calibration1 = matrix(
                characteristics.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1));
        double kelvin1 = illuminantKelvin(
                characteristics.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1));
        double[] colorMatrix2 = matrix(
                characteristics.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2));
        double[] forwardMatrix2 = matrix(
                characteristics.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2));
        double[] calibration2 = matrix(
                characteristics.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2));
        Byte illuminant2 = characteristics.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2);
        double kelvin2 = illuminant2 == null ? 0 : illuminantKelvin((int) illuminant2);

        // The weight of the first illuminant's matrices, by inverse temperature as DNG mixes them.
        double weight = 1;
        if (colorMatrix2 != null && forwardMatrix2 != null && kelvin2 > 0 && kelvin2 != kelvin1) {
            weight = (1.0 / kelvin - 1.0 / kelvin2) / (1.0 / kelvin1 - 1.0 / kelvin2);
            weight = Math.max(0, Math.min(1, weight));
        } else {
            colorMatrix2 = colorMatrix1;
            forwardMatrix2 = forwardMatrix1;
            calibration2 = calibration1;
        }
        double[] identity = {1, 0, 0, 0, 1, 0, 0, 0, 1};
        double[] colorMatrix = mix(colorMatrix1, colorMatrix2, weight);
        double[] forwardMatrix = mix(forwardMatrix1, forwardMatrix2, weight);
        double[] calibration = mix(calibration1 == null ? identity : calibration1,
                calibration2 == null ? identity : calibration2, weight);
        float[][] balance = balance(colorMatrix, forwardMatrix, calibration,
                whiteXyz(kelvin, tint * DUV_PER_TINT));
        if (balance == null) {
            return null;
        }
        float[] gains = balance[0];
        int[] elements = new int[18];
        for (int i = 0; i < 9; i++) {
            elements[2 * i] = Math.round(balance[1][i] * TRANSFORM_DENOMINATOR);
            elements[2 * i + 1] = TRANSFORM_DENOMINATOR;
        }
        return new WhiteBalanceRequest(CameraMetadata.CONTROL_AWB_MODE_OFF,
                CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX, null, null,
                new RggbChannelVector(gains[0], gains[1], gains[1], gains[2]),
                new ColorSpaceTransform(elements));
    }

    /**
     * The gains, red, green and blue, that make a white neutral on the sensor, and the transform,
     * row by row, from the balanced sensor colours to linear sRGB, or null if the matrices can't
     * be inverted or put white outside the sensor's colours.
     *
     * @param colorMatrix CIE XYZ to the reference sensor's colours, DNG's ColorMatrix
     * @param forwardMatrix balanced reference sensor colours to XYZ with a D50 white, DNG's
     *     ForwardMatrix
     * @param calibration the reference sensor's colours to this sensor's, DNG's CameraCalibration
     * @param white the white to balance for, in XYZ
     */
    @VisibleForTesting
    @Nullable
    static float[][] balance(@NonNull double[] colorMatrix, @NonNull double[] forwardMatrix,
            @NonNull double[] calibration, @NonNull double[] white) {
        double[] neutral = multiply(calibration, multiply(colorMatrix, white));
        if (neutral[0] <= 0 || neutral[1] <= 0 || neutral[2] <= 0) {
            return null;
        }
        // Green's gain stays 1, as cameras keep it.
        neutral = new double[] {neutral[0] / neutral[1], 1, neutral[2] / neutral[1]};
        double[] uncalibrate = invert(calibration);
        if (uncalibrate == null) {
            return null;
        }
        double[] referenceNeutral = multiply(uncalibrate, neutral);
        // Back from the balanced sensor colours to raw ones, to the reference sensor's, balanced
        // there as the forward matrix expects, then to XYZ and to sRGB.
        double[] transform = multiplyMatrices(XYZ_D50_TO_LINEAR_SRGB, multiplyMatrices(
                forwardMatrix, multiplyMatrices(diagonal(1 / referenceNeutral[0],
                        1 / referenceNeutral[1], 1 / referenceNeutral[2]), multiplyMatrices(
                                uncalibrate, diagonal(neutral[0], neutral[1], neutral[2])))));
        float[] gains = {(float) (1 / neutral[0]), 1f, (float) (1 / neutral[2])};
        float[] elements = new float[9];
        for (int i = 0; i < 9; i++) {
            elements[i] = (float) transform[i];
        }
        return new float[][] {gains, elements};
    }

    /**
     * White at a colour temperature, moved off the Planckian locus by a D_uv: positive above it,
     * towards green, and negative below, towards magenta. In XYZ, with a Y of 1.
     */
    @VisibleForTesting
    @NonNull
    static double[] whiteXyz(double kelvin, double duv) {
        double[] uv = planckianUv(kelvin);
        double[] warmer = planckianUv(kelvin - 1);
        double du = uv[0] - warmer[0];
        double dv = uv[1] - warmer[1];
        double length = Math.hypot(du, dv);
        // The locus runs down and left as it gets cooler, so a quarter turn of it points up.
        double u = uv[0] + duv * dv / length;
        double v = uv[1] - duv * du / length;
        double denominator = 2 * u - 8 * v + 4;
        double x = 3 * u / denominator;
        double y = 2 * v / denominator;
        return new double[] {x / y, 1, (1 - x - y) / y};
    }

    /** CIE 1960 uv of a black body, by Krystek's approximation, good from 1000 K to 15000 K. */
    private static double[] planckianUv(double kelvin) {
        double t = kelvin;
        double t2 = t * t;
        double u = (0.860117757 + 1.54118254e-4 * t + 1.28641212e-7 * t2)
                / (1 + 8.42420235e-4 * t + 7.08145163e-7 * t2);
        double v = (0.317398726 + 4.22806245e-5 * t + 4.20481691e-8 * t2)
                / (1 - 2.89741816e-5 * t + 1.61456053e-7 * t2);
        return new double[] {u, v};
    }

    /**
     * The colour temperature of a calibration's reference illuminant, as the DNG SDK takes it, or
     * 0 for one it doesn't know.
     */
    @VisibleForTesting
    static double illuminantKelvin(@Nullable Integer illuminant) {
        if (illuminant == null) {
            return 0;
        }
        switch (illuminant) {
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_A:
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_TUNGSTEN:
                return 2850;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_ISO_STUDIO_TUNGSTEN:
                return 3200;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_WHITE_FLUORESCENT:
                return 3450;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FLUORESCENT:
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_COOL_WHITE_FLUORESCENT:
                return 4150;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D50:
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAY_WHITE_FLUORESCENT:
                return 5000;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D55:
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAYLIGHT:
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FINE_WEATHER:
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FLASH:
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_B:
                return 5500;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAYLIGHT_FLUORESCENT:
                return 6400;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D65:
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_C:
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_CLOUDY_WEATHER:
                return 6500;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D75:
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_SHADE:
                return 7500;
            default:
                return 0;
        }
    }

    /** A camera's matrix, row by row, or null where it has none. */
    @Nullable
    private static double[] matrix(@Nullable ColorSpaceTransform transform) {
        if (transform == null) {
            return null;
        }
        Rational[] elements = new Rational[9];
        transform.copyElements(elements, 0);
        double[] values = new double[9];
        for (int i = 0; i < 9; i++) {
            values[i] = elements[i].doubleValue();
        }
        return values;
    }

    private static double[] mix(@NonNull double[] first, @NonNull double[] second,
            double weight) {
        double[] mixed = new double[9];
        for (int i = 0; i < 9; i++) {
            mixed[i] = weight * first[i] + (1 - weight) * second[i];
        }
        return mixed;
    }

    private static double[] diagonal(double a, double b, double c) {
        return new double[] {a, 0, 0, 0, b, 0, 0, 0, c};
    }

    private static double[] multiply(@NonNull double[] matrix, @NonNull double[] vector) {
        double[] product = new double[3];
        for (int row = 0; row < 3; row++) {
            for (int column = 0; column < 3; column++) {
                product[row] += matrix[3 * row + column] * vector[column];
            }
        }
        return product;
    }

    private static double[] multiplyMatrices(@NonNull double[] left, @NonNull double[] right) {
        double[] product = new double[9];
        for (int row = 0; row < 3; row++) {
            for (int column = 0; column < 3; column++) {
                for (int i = 0; i < 3; i++) {
                    product[3 * row + column] += left[3 * row + i] * right[3 * i + column];
                }
            }
        }
        return product;
    }

    /** The inverse of a matrix, or null if it has none. */
    @Nullable
    private static double[] invert(@NonNull double[] m) {
        double a = m[4] * m[8] - m[5] * m[7];
        double b = m[5] * m[6] - m[3] * m[8];
        double c = m[3] * m[7] - m[4] * m[6];
        double determinant = m[0] * a + m[1] * b + m[2] * c;
        if (Math.abs(determinant) < 1e-12) {
            return null;
        }
        return new double[] {
                a / determinant,
                (m[2] * m[7] - m[1] * m[8]) / determinant,
                (m[1] * m[5] - m[2] * m[4]) / determinant,
                b / determinant,
                (m[0] * m[8] - m[2] * m[6]) / determinant,
                (m[2] * m[3] - m[0] * m[5]) / determinant,
                c / determinant,
                (m[1] * m[6] - m[0] * m[7]) / determinant,
                (m[0] * m[4] - m[1] * m[3]) / determinant,
        };
    }

    private static boolean contains(@NonNull int[] values, int value) {
        for (int candidate : values) {
            if (candidate == value) {
                return true;
            }
        }
        return false;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
