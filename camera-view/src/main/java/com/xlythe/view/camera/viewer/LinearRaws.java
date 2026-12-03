package com.xlythe.view.camera.viewer;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.HashMap;
import java.util.Map;

/**
 * How to develop a DNG's JPEG XL linear raw for display: the recipe the add-on's
 * developLinearRaw reads, worked out from the raw's IFD and IFD0's camera profile by the DNG
 * specification's maths.
 *
 * <p>Each plane is mapped from its black level to its white level, and then through OpcodeList2's
 * MapPolynomial, without which Lightroom's lossy JPEG XL raws come out wrong. One matrix takes the
 * camera's colours to linear sRGB: AsShotNeutral's white balance (or AsShotWhiteXY's), the camera
 * to XYZ D50 by ForwardMatrix or the inverse of ColorMatrix, Bradford's adaptation to D65, and
 * BaselineExposure. A filmic tone curve and sRGB's encoding follow, as one table.</p>
 *
 * <p>Of a profile's two calibrations, the D65 one is used where there is one, rather than one
 * interpolated by the white balance's colour temperature. The profile's hue and saturation map,
 * look table and tone curve aren't applied, so colour and contrast differ a little from the
 * camera's own rendering.</p>
 *
 * <p>{@link CfaRaws} builds a CFA raw's recipe from the same colour matrix and tone table.</p>
 */
final class LinearRaws {
    /** Where a recipe's per-plane scales start, as the add-on reads it. */
    @VisibleForTesting
    static final int RECIPE_SCALE = 0;

    /** Where a recipe's per-plane offsets start. */
    @VisibleForTesting
    static final int RECIPE_OFFSET = 3;

    /** Where a recipe's three polynomials start, the constant term of each first. */
    @VisibleForTesting
    static final int RECIPE_POLYNOMIALS = 6;

    /** How many coefficients each polynomial has: MapPolynomial's highest degree is 8. */
    @VisibleForTesting
    static final int POLYNOMIAL_TERMS = 9;

    /** Where a recipe's matrix from the camera's colours to linear sRGB starts, by rows. */
    @VisibleForTesting
    static final int RECIPE_MATRIX = RECIPE_POLYNOMIALS + 3 * POLYNOMIAL_TERMS;

    /** Where a recipe's tone table starts; it fills the rest. */
    @VisibleForTesting
    static final int RECIPE_TONE = RECIPE_MATRIX + 9;

    /**
     * How many entries the tone table has, from linear 0 to 1. Fine enough that interpolating
     * between them is within a thousandth of a level of sRGB's encoding.
     */
    @VisibleForTesting
    static final int TONE_SIZE = 4096;

    /** The TIFF tag of each sample's bits. */
    private static final int TAG_BITS_PER_SAMPLE = 0x0102;

    /** The TIFF tag of whether samples are integers or floats. */
    private static final int TAG_SAMPLE_FORMAT = 0x0153;

    /** TIFF's sample format for floats. */
    private static final int SAMPLE_FORMAT_FLOAT = 3;

    /** The DNG tag of a table that maps stored samples to linear ones. */
    private static final int TAG_LINEARIZATION_TABLE = 50712;

    /** The DNG tag of the rows and columns of BlackLevel's repeating pattern. */
    private static final int TAG_BLACK_LEVEL_REPEAT_DIM = 50713;

    /** The DNG tag of the black level, one per plane or one for all. */
    private static final int TAG_BLACK_LEVEL = 50714;

    /** The DNG tag of per-column changes to the black level. */
    private static final int TAG_BLACK_LEVEL_DELTA_H = 50715;

    /** The DNG tag of per-row changes to the black level. */
    private static final int TAG_BLACK_LEVEL_DELTA_V = 50716;

    /** The DNG tag of the white level, one per plane or one for all. */
    private static final int TAG_WHITE_LEVEL = 50717;

    /** The DNG tag of the first calibration's XYZ to camera matrix. */
    private static final int TAG_COLOR_MATRIX_1 = 50721;

    /** The DNG tag of the second calibration's XYZ to camera matrix. */
    private static final int TAG_COLOR_MATRIX_2 = 50722;

    /** The DNG tag of the first calibration's correction for this one camera. */
    private static final int TAG_CAMERA_CALIBRATION_1 = 50723;

    /** The DNG tag of the second calibration's correction for this one camera. */
    private static final int TAG_CAMERA_CALIBRATION_2 = 50724;

    /** The DNG tag of the gain applied to each plane before it was stored. */
    private static final int TAG_ANALOG_BALANCE = 50727;

    /** The DNG tag of the camera's value for a neutral colour as shot: the white balance. */
    private static final int TAG_AS_SHOT_NEUTRAL = 50728;

    /** The DNG tag of the white balance as shot, as a chromaticity. */
    private static final int TAG_AS_SHOT_WHITE_XY = 50729;

    /** The DNG tag of how far, in stops, to brighten the raw for its exposure to look right. */
    private static final int TAG_BASELINE_EXPOSURE = 50730;

    /** The DNG tag of the first calibration's illuminant, as an Exif light source. */
    private static final int TAG_CALIBRATION_ILLUMINANT_1 = 50778;

    /** The DNG tag of the first calibration's white-balanced camera to XYZ D50 matrix. */
    private static final int TAG_FORWARD_MATRIX_1 = 50964;

    /** The DNG tag of the second calibration's white-balanced camera to XYZ D50 matrix. */
    private static final int TAG_FORWARD_MATRIX_2 = 50965;

    /** The DNG tag of the opcodes applied to the raw as it is stored. */
    private static final int TAG_OPCODE_LIST_1 = 51008;

    /** The DNG tag of the opcodes applied once the raw is mapped to linear values. */
    private static final int TAG_OPCODE_LIST_2 = 51009;

    /** The DNG tag of the opcodes applied after demosaicing. */
    private static final int TAG_OPCODE_LIST_3 = 51022;

    /** The DNG tag of the profile's own change to BaselineExposure. */
    private static final int TAG_BASELINE_EXPOSURE_OFFSET = 51110;

    /** The DNG tag of the sensor's unmasked pixels: top, left, bottom and right. */
    private static final int TAG_ACTIVE_AREA = 50829;

    /** The Exif light source of CIE illuminant D65. */
    private static final int ILLUMINANT_D65 = 21;

    /** The DNG opcode that maps a plane through a polynomial. */
    private static final int OPCODE_MAP_POLYNOMIAL = 8;

    /** An opcode's flag: a reader that doesn't know it may skip it. */
    private static final int OPCODE_OPTIONAL = 1;

    /** An opcode's flag: it may be skipped for a preview, as this development is. */
    private static final int OPCODE_PREVIEW_SKIPPABLE = 2;

    /** The most bytes a tag's values are read from, against a file that lies. */
    private static final int MAX_TAG_BYTES = 4 * 1024 * 1024;

    /** CIE D50's chromaticity, the DNG profile connection space's white, as the DNG SDK has it. */
    private static final double[] D50 = {0.3457, 0.3585};

    /** CIE D65's chromaticity, sRGB's white. */
    private static final double[] D65 = {0.3127, 0.3290};

    /** Bradford's cone response matrix, by rows, for adapting one white to another. */
    private static final double[] BRADFORD = {
            0.8951, 0.2664, -0.1614,
            -0.7502, 1.7135, 0.0367,
            0.0389, -0.0685, 1.0296};

    /** XYZ (D65) to linear sRGB, by rows, from IEC 61966-2-1. */
    private static final double[] XYZ_TO_SRGB = {
            3.2404542, -1.5371385, -0.4985314,
            -0.9692660, 1.8760108, 0.0415560,
            0.0556434, -0.2040259, 1.0572252};

    private LinearRaws() {}

    /**
     * The recipe that develops a JPEG XL linear raw.
     *
     * @throws IOException if its tags cannot be read, or it needs something this doesn't do: a
     *     linearization table, a varying black level, a missing colour matrix, or an opcode that
     *     may not be skipped
     */
    @WorkerThread
    @NonNull
    static float[] recipe(@NonNull FileChannel channel, @NonNull RawPreview.Found raw)
            throws IOException {
        Ifd[] ifds = ifds(channel, raw.ifd);
        Ifd image = ifds[1];
        float[] recipe = new float[RECIPE_TONE + TONE_SIZE];
        levels(image, recipe);
        long[] active = activeSize(image, raw);
        polynomials(image, 3, active[0], active[1], recipe, RECIPE_POLYNOMIALS);
        double[] matrix = colourMatrix(ifds[0], null);
        for (int i = 0; i < 9; i++) {
            recipe[RECIPE_MATRIX + i] = (float) matrix[i];
        }
        toneTable(recipe, RECIPE_TONE);
        return recipe;
    }

    /** A TIFF's IFD0. */
    @WorkerThread
    @NonNull
    static Ifd ifd0(@NonNull FileChannel channel) throws IOException {
        byte[] head = read(channel, 0, 8);
        boolean little = head[0] == 'I';
        return new Ifd(channel, little, u32(head, 4, little));
    }

    /** A DNG's IFD0, which holds the camera's profile, and the IFD at an offset. */
    @WorkerThread
    @NonNull
    static Ifd[] ifds(@NonNull FileChannel channel, long offset) throws IOException {
        byte[] head = read(channel, 0, 8);
        boolean little = head[0] == 'I';
        return new Ifd[] {new Ifd(channel, little, u32(head, 4, little)),
                new Ifd(channel, little, offset)};
    }

    /**
     * The width and height of a raw's ActiveArea, the stage its OpcodeList2 is applied at, or
     * of the whole image without one.
     */
    @WorkerThread
    @NonNull
    static long[] activeSize(@NonNull Ifd image, @NonNull RawPreview.Found raw)
            throws IOException {
        double[] active = image.numbers(TAG_ACTIVE_AREA);
        if (active == null || active.length != 4) {
            return new long[] {raw.imageWidth, raw.imageHeight};
        }
        return new long[] {(long) (active[3] - active[1]), (long) (active[2] - active[0])};
    }

    /**
     * Fills in a tone table of {@link #TONE_SIZE} entries: the filmic curve and sRGB's encoding,
     * for evenly spaced linear values from 0 to 1.
     */
    static void toneTable(@NonNull float[] recipe, int at) {
        for (int i = 0; i < TONE_SIZE; i++) {
            recipe[at + i] = (float) srgb(tone(i / (TONE_SIZE - 1.0)));
        }
    }

    /** Fills in the scales and offsets that map each plane from black to white. */
    private static void levels(@NonNull Ifd image, @NonNull float[] recipe) throws IOException {
        if (image.has(TAG_LINEARIZATION_TABLE) || image.has(TAG_BLACK_LEVEL_DELTA_H)
                || image.has(TAG_BLACK_LEVEL_DELTA_V)) {
            throw new IOException("A linearization table or varying black level isn't developed");
        }
        double[] repeat = image.numbers(TAG_BLACK_LEVEL_REPEAT_DIM);
        if (repeat != null && (repeat.length != 2 || repeat[0] != 1 || repeat[1] != 1)) {
            throw new IOException("A repeating black level isn't developed");
        }
        double[] bits = image.numbers(TAG_BITS_PER_SAMPLE);
        double[] format = image.numbers(TAG_SAMPLE_FORMAT);
        boolean floating = format != null && format.length > 0
                && format[0] == SAMPLE_FORMAT_FLOAT;
        if (!floating && (bits == null || bits.length == 0 || bits[0] < 1 || bits[0] > 32)) {
            throw new IOException("A linear raw without its bits per sample");
        }
        // The add-on decodes an integer codestream's largest value as 1, and a float one's
        // samples as they are.
        double maximum = floating ? 1 : Math.pow(2, bits[0]) - 1;
        double[] black = perPlane(image.numbers(TAG_BLACK_LEVEL), 0);
        double[] white = perPlane(image.numbers(TAG_WHITE_LEVEL), maximum);
        for (int plane = 0; plane < 3; plane++) {
            double range = white[plane] - black[plane];
            if (!(range > 0)) {
                throw new IOException("A white level at or below the black level");
            }
            recipe[RECIPE_SCALE + plane] = (float) (maximum / range);
            recipe[RECIPE_OFFSET + plane] = (float) (-black[plane] / range);
        }
    }

    /** A value for each of three planes, from one for all, three, or none. */
    @NonNull
    private static double[] perPlane(@Nullable double[] values, double otherwise)
            throws IOException {
        if (values == null) {
            return new double[] {otherwise, otherwise, otherwise};
        }
        if (values.length == 1) {
            return new double[] {values[0], values[0], values[0]};
        }
        if (values.length == 3) {
            return values;
        }
        throw new IOException("A level of " + values.length + " values isn't developed");
    }

    /**
     * Fills in each plane's polynomial from OpcodeList2's MapPolynomial opcodes, which must each
     * cover whole planes of the active area. Every other opcode, in any list, must be one that
     * may be skipped.
     *
     * @param planes how many planes the image has
     * @param at where in the recipe the first plane's polynomial goes, the others following
     */
    @WorkerThread
    static void polynomials(@NonNull Ifd image, int planes, long width, long height,
            @NonNull float[] recipe, int at) throws IOException {
        for (int plane = 0; plane < planes; plane++) {
            recipe[at + plane * POLYNOMIAL_TERMS + 1] = 1;
        }
        boolean[] mapped = new boolean[planes];
        int[] lists = {TAG_OPCODE_LIST_1, TAG_OPCODE_LIST_2, TAG_OPCODE_LIST_3};
        try {
            for (int list : lists) {
                byte[] bytes = image.bytes(list);
                if (bytes == null) {
                    continue;
                }
                // Opcode lists are big-endian whatever the file's byte order.
                ByteBuffer opcodes = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
                int count = opcodes.getInt();
                for (int i = 0; i < count; i++) {
                    int id = opcodes.getInt();
                    opcodes.getInt();
                    int flags = opcodes.getInt();
                    int size = opcodes.getInt();
                    if (size < 0 || size > opcodes.remaining()) {
                        throw new IOException("An opcode runs past its list");
                    }
                    int end = opcodes.position() + size;
                    boolean applied = list == TAG_OPCODE_LIST_2 && id == OPCODE_MAP_POLYNOMIAL
                            && mapPolynomial(opcodes, size, width, height, mapped, recipe,
                            at);
                    if (!applied && (flags & (OPCODE_OPTIONAL | OPCODE_PREVIEW_SKIPPABLE)) == 0) {
                        throw new IOException("Opcode " + id + " isn't developed");
                    }
                    opcodes.position(end);
                }
            }
        } catch (RuntimeException e) {
            // A list shorter than it says: BufferUnderflowException, or a position past the end.
            throw new IOException("An opcode list ends early", e);
        }
    }

    /**
     * Reads a MapPolynomial into the planes it covers, if it covers them whole, a pixel at a time,
     * and no other has mapped them.
     */
    private static boolean mapPolynomial(@NonNull ByteBuffer opcode, int size, long width,
            long height, @NonNull boolean[] mapped, @NonNull float[] recipe, int at) {
        if (size < 36) {
            return false;
        }
        long top = opcode.getInt() & 0xFFFFFFFFL;
        long left = opcode.getInt() & 0xFFFFFFFFL;
        long bottom = opcode.getInt() & 0xFFFFFFFFL;
        long right = opcode.getInt() & 0xFFFFFFFFL;
        long plane = opcode.getInt() & 0xFFFFFFFFL;
        long planes = opcode.getInt() & 0xFFFFFFFFL;
        long rowPitch = opcode.getInt() & 0xFFFFFFFFL;
        long columnPitch = opcode.getInt() & 0xFFFFFFFFL;
        long degree = opcode.getInt() & 0xFFFFFFFFL;
        if (top != 0 || left != 0 || bottom < height || right < width || rowPitch != 1
                || columnPitch != 1 || plane >= mapped.length || planes < 1
                || degree >= POLYNOMIAL_TERMS
                || size < 36 + 8 * (degree + 1)) {
            return false;
        }
        long last = Math.min(plane + planes, mapped.length);
        for (long p = plane; p < last; p++) {
            if (mapped[(int) p]) {
                return false;
            }
        }
        double[] coefficients = new double[(int) degree + 1];
        for (int k = 0; k < coefficients.length; k++) {
            coefficients[k] = opcode.getDouble();
        }
        for (long p = plane; p < last; p++) {
            mapped[(int) p] = true;
            int first = at + (int) p * POLYNOMIAL_TERMS;
            for (int k = 0; k < POLYNOMIAL_TERMS; k++) {
                recipe[first + k] = k < coefficients.length ? (float) coefficients[k] : 0;
            }
        }
        return true;
    }

    /**
     * The matrix from the camera's values to linear sRGB, white balance and the baseline exposure
     * folded in: the camera's neutral, scaled so its largest value is 1, becomes sRGB's white,
     * brightened by the baseline exposure.
     *
     * @param neutralOut if not null, given that scaled neutral
     */
    @WorkerThread
    @NonNull
    static double[] colourMatrix(@NonNull Ifd ifd0, @Nullable double[] neutralOut)
            throws IOException {
        double[] illuminant1 = ifd0.numbers(TAG_CALIBRATION_ILLUMINANT_1);
        boolean second = ifd0.has(TAG_COLOR_MATRIX_2)
                && (illuminant1 == null || illuminant1.length == 0
                || illuminant1[0] != ILLUMINANT_D65);
        double[] colorMatrix = matrix(ifd0, second ? TAG_COLOR_MATRIX_2 : TAG_COLOR_MATRIX_1);
        double[] forwardMatrix = matrix(ifd0,
                second ? TAG_FORWARD_MATRIX_2 : TAG_FORWARD_MATRIX_1);
        double[] calibration = matrix(ifd0,
                second ? TAG_CAMERA_CALIBRATION_2 : TAG_CAMERA_CALIBRATION_1);
        if (colorMatrix == null) {
            throw new IOException("A DNG without a colour matrix for three colours");
        }
        if (calibration == null) {
            calibration = diagonal(1, 1, 1);
        }
        double[] balance = ifd0.numbers(TAG_ANALOG_BALANCE);
        double[] analog = balance != null && balance.length == 3
                ? diagonal(balance[0], balance[1], balance[2]) : diagonal(1, 1, 1);
        double[] toReference = invert(multiply(analog, calibration));
        double[] neutral = ifd0.numbers(TAG_AS_SHOT_NEUTRAL);
        if (neutral == null) {
            double[] white = ifd0.numbers(TAG_AS_SHOT_WHITE_XY);
            if (white == null || white.length != 2 || !(white[1] > 0)) {
                throw new IOException("A DNG without its white balance");
            }
            neutral = apply(multiply(multiply(analog, calibration), colorMatrix),
                    xyz(white[0], white[1]));
        }
        if (neutral.length != 3) {
            throw new IOException("A white balance for other than three colours");
        }
        double largest = Math.max(neutral[0], Math.max(neutral[1], neutral[2]));
        if (!(neutral[0] > 0 && neutral[1] > 0 && neutral[2] > 0)) {
            throw new IOException("A white balance of zero");
        }
        neutral = new double[] {neutral[0] / largest, neutral[1] / largest,
                neutral[2] / largest};
        if (neutralOut != null) {
            System.arraycopy(neutral, 0, neutralOut, 0, 3);
        }
        double[] cameraToXyz;
        if (forwardMatrix != null) {
            double[] reference = apply(toReference, neutral);
            cameraToXyz = multiply(multiply(forwardMatrix,
                    diagonal(1 / reference[0], 1 / reference[1], 1 / reference[2])),
                    toReference);
        } else {
            cameraToXyz = invert(multiply(multiply(analog, calibration), colorMatrix));
            double[] white = apply(cameraToXyz, neutral);
            double sum = white[0] + white[1] + white[2];
            cameraToXyz = multiply(bradford(xyz(white[0] / sum, white[1] / sum),
                    xyz(D50[0], D50[1])), cameraToXyz);
            cameraToXyz = scale(cameraToXyz, 1 / apply(cameraToXyz, neutral)[1]);
        }
        double exposure = first(ifd0, TAG_BASELINE_EXPOSURE)
                + first(ifd0, TAG_BASELINE_EXPOSURE_OFFSET);
        double[] xyzToSrgb = multiply(XYZ_TO_SRGB, bradford(xyz(D50[0], D50[1]),
                xyz(D65[0], D65[1])));
        return scale(multiply(xyzToSrgb, cameraToXyz), Math.pow(2, exposure));
    }

    /**
     * The baseline tone curve, linear in and out: Narkowicz's fit to ACES's filmic curve, scaled
     * so 1 stays 1. It has a toe in the shadows, lifts the mid-tones and rolls off the
     * highlights, as a camera's own rendering does.
     */
    private static double tone(double x) {
        return filmic(x) / filmic(1);
    }

    private static double filmic(double x) {
        return x * (2.51 * x + 0.03) / (x * (2.43 * x + 0.59) + 0.14);
    }

    /** Linear light in sRGB's encoding. */
    private static double srgb(double x) {
        return x <= 0.0031308 ? 12.92 * x : 1.055 * Math.pow(x, 1 / 2.4) - 0.055;
    }

    private static double first(@NonNull Ifd ifd, int tag) throws IOException {
        double[] values = ifd.numbers(tag);
        return values == null || values.length == 0 ? 0 : values[0];
    }

    /** A 3x3 matrix tag, or null if it is missing or another size. */
    @Nullable
    private static double[] matrix(@NonNull Ifd ifd, int tag) throws IOException {
        double[] values = ifd.numbers(tag);
        return values != null && values.length == 9 ? values : null;
    }

    /** A chromaticity's XYZ, at a luminance of 1. */
    @NonNull
    private static double[] xyz(double x, double y) {
        return new double[] {x / y, 1, (1 - x - y) / y};
    }

    /** Bradford's adaptation from one white, in XYZ, to another. */
    @NonNull
    private static double[] bradford(@NonNull double[] from, @NonNull double[] to)
            throws IOException {
        double[] source = apply(BRADFORD, from);
        double[] target = apply(BRADFORD, to);
        return multiply(multiply(invert(BRADFORD), diagonal(target[0] / source[0],
                target[1] / source[1], target[2] / source[2])), BRADFORD);
    }

    @NonNull
    private static double[] diagonal(double a, double b, double c) {
        return new double[] {a, 0, 0, 0, b, 0, 0, 0, c};
    }

    @NonNull
    private static double[] multiply(@NonNull double[] a, @NonNull double[] b) {
        double[] product = new double[9];
        for (int row = 0; row < 3; row++) {
            for (int column = 0; column < 3; column++) {
                product[row * 3 + column] = a[row * 3] * b[column]
                        + a[row * 3 + 1] * b[3 + column] + a[row * 3 + 2] * b[6 + column];
            }
        }
        return product;
    }

    @NonNull
    private static double[] apply(@NonNull double[] m, @NonNull double[] v) {
        return new double[] {
                m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
                m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
                m[6] * v[0] + m[7] * v[1] + m[8] * v[2]};
    }

    @NonNull
    private static double[] scale(@NonNull double[] m, double factor) {
        double[] scaled = new double[9];
        for (int i = 0; i < 9; i++) {
            scaled[i] = m[i] * factor;
        }
        return scaled;
    }

    /** A 3x3 matrix's inverse, by its adjugate. */
    @NonNull
    private static double[] invert(@NonNull double[] m) throws IOException {
        double[] adjugate = {
                m[4] * m[8] - m[5] * m[7], m[2] * m[7] - m[1] * m[8], m[1] * m[5] - m[2] * m[4],
                m[5] * m[6] - m[3] * m[8], m[0] * m[8] - m[2] * m[6], m[2] * m[3] - m[0] * m[5],
                m[3] * m[7] - m[4] * m[6], m[1] * m[6] - m[0] * m[7], m[0] * m[4] - m[1] * m[3]};
        double determinant = m[0] * adjugate[0] + m[1] * adjugate[3] + m[2] * adjugate[6];
        if (Math.abs(determinant) < 1e-12) {
            throw new IOException("A colour matrix that cannot be inverted");
        }
        return scale(adjugate, 1 / determinant);
    }

    /** An IFD's entries, read on demand. */
    static final class Ifd {
        /** The TIFF type of an unsigned byte. */
        private static final int TYPE_BYTE = 1;

        /** The TIFF type of a 16-bit unsigned number. */
        private static final int TYPE_SHORT = 3;

        /** The TIFF type of a 32-bit unsigned number. */
        private static final int TYPE_LONG = 4;

        /** The TIFF type of an unsigned fraction. */
        private static final int TYPE_RATIONAL = 5;

        /** The TIFF type of bytes with no type. */
        private static final int TYPE_UNDEFINED = 7;

        /** The TIFF type of a 16-bit signed number. */
        private static final int TYPE_SSHORT = 8;

        /** The TIFF type of a 32-bit signed number. */
        private static final int TYPE_SLONG = 9;

        /** The TIFF type of a signed fraction. */
        private static final int TYPE_SRATIONAL = 10;

        /** The TIFF type of a 32-bit float. */
        private static final int TYPE_FLOAT = 11;

        /** The TIFF type of a 64-bit float. */
        private static final int TYPE_DOUBLE = 12;

        /** The file. */
        @NonNull
        private final FileChannel mChannel;

        /** Whether the file is little-endian. */
        private final boolean mLittle;

        /** Each tag's type, count, and where its value or its value's offset is. */
        @NonNull
        private final Map<Integer, long[]> mEntries = new HashMap<>();

        Ifd(@NonNull FileChannel channel, boolean little, long offset) throws IOException {
            mChannel = channel;
            mLittle = little;
            byte[] countBytes = read(channel, offset, 2);
            int count = u16(countBytes, 0, little);
            byte[] entries = read(channel, offset + 2, count * 12);
            for (int i = 0; i < count; i++) {
                int at = i * 12;
                mEntries.put(u16(entries, at, little), new long[] {u16(entries, at + 2, little),
                        u32(entries, at + 4, little), offset + 2 + at + 8});
            }
        }

        boolean has(int tag) {
            return mEntries.containsKey(tag);
        }

        /** A tag's raw bytes, or null if it is missing or not bytes. */
        @Nullable
        byte[] bytes(int tag) throws IOException {
            long[] entry = mEntries.get(tag);
            if (entry == null || (entry[0] != TYPE_UNDEFINED && entry[0] != TYPE_BYTE)) {
                return null;
            }
            return value(entry, 1);
        }

        /** A numeric tag's values, or null if it is missing or not a number. */
        @Nullable
        double[] numbers(int tag) throws IOException {
            long[] entry = mEntries.get(tag);
            if (entry == null) {
                return null;
            }
            int type = (int) entry[0];
            int size;
            switch (type) {
                case TYPE_BYTE:
                    size = 1;
                    break;
                case TYPE_SHORT:
                case TYPE_SSHORT:
                    size = 2;
                    break;
                case TYPE_LONG:
                case TYPE_SLONG:
                case TYPE_FLOAT:
                    size = 4;
                    break;
                case TYPE_RATIONAL:
                case TYPE_SRATIONAL:
                case TYPE_DOUBLE:
                    size = 8;
                    break;
                default:
                    return null;
            }
            byte[] bytes = value(entry, size);
            ByteBuffer buffer = ByteBuffer.wrap(bytes)
                    .order(mLittle ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
            double[] values = new double[(int) entry[1]];
            for (int i = 0; i < values.length; i++) {
                switch (type) {
                    case TYPE_BYTE:
                        values[i] = buffer.get() & 0xFF;
                        break;
                    case TYPE_SHORT:
                        values[i] = buffer.getShort() & 0xFFFF;
                        break;
                    case TYPE_SSHORT:
                        values[i] = buffer.getShort();
                        break;
                    case TYPE_LONG:
                        values[i] = buffer.getInt() & 0xFFFFFFFFL;
                        break;
                    case TYPE_SLONG:
                        values[i] = buffer.getInt();
                        break;
                    case TYPE_FLOAT:
                        values[i] = buffer.getFloat();
                        break;
                    case TYPE_DOUBLE:
                        values[i] = buffer.getDouble();
                        break;
                    case TYPE_RATIONAL: {
                        long numerator = buffer.getInt() & 0xFFFFFFFFL;
                        long denominator = buffer.getInt() & 0xFFFFFFFFL;
                        values[i] = denominator == 0 ? 0 : (double) numerator / denominator;
                        break;
                    }
                    default: {
                        int numerator = buffer.getInt();
                        int denominator = buffer.getInt();
                        values[i] = denominator == 0 ? 0 : (double) numerator / denominator;
                        break;
                    }
                }
            }
            return values;
        }

        /** An entry's value bytes: inline if they fit in four, and otherwise where it points. */
        @NonNull
        private byte[] value(@NonNull long[] entry, int size) throws IOException {
            long length = entry[1] * size;
            if (length > MAX_TAG_BYTES) {
                throw new IOException("A tag too large to read");
            }
            if (length <= 4) {
                byte[] field = read(mChannel, entry[2], 4);
                byte[] bytes = new byte[(int) length];
                System.arraycopy(field, 0, bytes, 0, bytes.length);
                return bytes;
            }
            return read(mChannel, u32(read(mChannel, entry[2], 4), 0, mLittle), (int) length);
        }
    }

    /** Exactly a number of bytes at a place. */
    @NonNull
    private static byte[] read(@NonNull FileChannel channel, long position, int count)
            throws IOException {
        if (position < 0 || count < 0 || position + count > channel.size()) {
            throw new IOException("A DNG's tags run past its end");
        }
        ByteBuffer buffer = ByteBuffer.allocate(count);
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, position + buffer.position()) < 0) {
                throw new IOException("A DNG ends early");
            }
        }
        return buffer.array();
    }

    private static int u16(@NonNull byte[] data, int at, boolean little) {
        int a = data[at] & 0xFF;
        int b = data[at + 1] & 0xFF;
        return little ? a | (b << 8) : (a << 8) | b;
    }

    private static long u32(@NonNull byte[] data, int at, boolean little) {
        long value = 0;
        for (int i = 0; i < 4; i++) {
            value = (value << 8) | (data[at + (little ? 3 - i : i)] & 0xFF);
        }
        return value;
    }
}
