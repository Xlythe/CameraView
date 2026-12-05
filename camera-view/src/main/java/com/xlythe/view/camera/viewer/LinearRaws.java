package com.xlythe.view.camera.viewer;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.JpegXl;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * How to develop a DNG's JPEG XL linear raw for display: the recipe the add-on's
 * developLinearRaw reads, worked out from the raw's IFD and IFD0's camera profile by the DNG
 * specification's maths.
 *
 * <p>Each plane goes through the LinearizationTable, where the raw has one and the add-on follows
 * it (see {@link #linearization}), is mapped from its black level to its white level, and then
 * through OpcodeList2's MapPolynomial, without which Lightroom's lossy JPEG XL raws come out
 * wrong. One matrix takes the
 * camera's colours to linear sRGB: AsShotNeutral's white balance (or AsShotWhiteXY's), the camera
 * to XYZ D50 by ForwardMatrix or the inverse of ColorMatrix, Bradford's adaptation to D65, and
 * BaselineExposure. A filmic tone curve and sRGB's encoding follow, as one table.</p>
 *
 * <p>A profile's two calibrations are interpolated by the white balance's colour temperature, as
 * the DNG SDK does: the white found from AsShotNeutral by iterating, its temperature by
 * Robertson's method, and each matrix weighted by inverse temperature between the two
 * illuminants'. With one calibration, or an illuminant of no known temperature, the D65 one is
 * used where there is one.</p>
 *
 * <p>Where the profile has a look (a ProfileHueSatMap, ProfileLookTable or ProfileToneCurve) and
 * the add-on renders looks, the raw is rendered as the DNG SDK's dng_render renders it instead:
 * see {@link #look}. A profile without one, or an add-on without looks, renders as above.</p>
 *
 * <p>Where the add-on corrects linear raws, the development also follows the raw's stored rows and
 * columns interleaved, and its opcodes: OpcodeList2's MapPolynomial and GainMap on each of their
 * planes, in its order, and OpcodeList3's WarpRectilinear or WarpRectilinear2 and
 * FixVignetteRadial, in its order. These are handed over as corrections, as {@link CfaRaws} hands
 * a CFA raw's; a raw with none develops without. FixBadPixelsConstant and FixBadPixelsList are
 * defined for a Bayer CFA alone, and the DNG SDK refuses them on an image of three planes, so a
 * linear raw's are opcodes not applied: skipped where they may be, and otherwise the raw gives
 * way. Where the add-on doesn't correct, an interleaved linear raw gives way.</p>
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

    /** The DNG tag of how many fields the rows are stored interleaved in. */
    private static final int TAG_ROW_INTERLEAVE_FACTOR = 50975;

    /** DNG 1.7's tag of how many fields the columns are stored interleaved in. */
    private static final int TAG_COLUMN_INTERLEAVE_FACTOR = 52547;

    /** How long a corrected linear raw's layout is: a CFA layout up to the part shown. */
    @VisibleForTesting
    static final int LAYOUT_SIZE = CfaRaws.LAYOUT_PLANES;

    /** The DNG tag of the profile's own change to BaselineExposure. */
    private static final int TAG_BASELINE_EXPOSURE_OFFSET = 51109;

    /** The DNG tag of whether a render darkens the shadows by default: 1 for not. */
    private static final int TAG_DEFAULT_BLACK_RENDER = 51110;

    /** The DNG tag of how much a render's default shadows are scaled by. */
    private static final int TAG_SHADOW_SCALE = 50739;

    /** The DNG tag of whether the raw is scene-referred, 0, or output-referred, 1. */
    private static final int TAG_COLORIMETRIC_REFERENCE = 50879;

    /** The DNG tag of the profile's hue and saturation map's hue, saturation and value steps. */
    private static final int TAG_HUE_SAT_MAP_DIMS = 50937;

    /** The DNG tag of the hue and saturation map for the first calibration's illuminant. */
    private static final int TAG_HUE_SAT_MAP_DATA_1 = 50938;

    /** The DNG tag of the hue and saturation map for the second calibration's illuminant. */
    private static final int TAG_HUE_SAT_MAP_DATA_2 = 50939;

    /** The DNG tag of the profile's tone curve: input and output pairs, 0 to 1. */
    private static final int TAG_PROFILE_TONE_CURVE = 50940;

    /** The DNG tag of the profile's look table's hue, saturation and value steps. */
    private static final int TAG_LOOK_TABLE_DIMS = 50981;

    /** The DNG tag of the profile's look table. */
    private static final int TAG_LOOK_TABLE_DATA = 50982;

    /** The DNG tag of how the hue and saturation map's values are spaced: 1 for sRGB's encoding. */
    private static final int TAG_HUE_SAT_MAP_ENCODING = 51107;

    /** The DNG tag of how the look table's values are spaced: 1 for sRGB's encoding. */
    private static final int TAG_LOOK_TABLE_ENCODING = 51108;

    /** The shadows a render darkens by default, as the DNG SDK's dng_render: 5, in thousandths. */
    private static final double DEFAULT_SHADOWS = 5;

    /** How many entries each of a look's tables has: 4096 steps from 0 to 1, as the SDK's. */
    @VisibleForTesting
    static final int LOOK_TABLE_ENTRIES = 4097;

    /** Where a look's camera white starts: each camera value is held at it first. */
    @VisibleForTesting
    static final int LOOK_WHITE = 0;

    /** Where a look's matrix from the camera's values to linear ProPhoto RGB starts, by rows. */
    @VisibleForTesting
    static final int LOOK_TO_PROPHOTO = 3;

    /** Where a look's matrix from linear ProPhoto RGB to linear sRGB starts, by rows. */
    @VisibleForTesting
    static final int LOOK_TO_SRGB = 12;

    /**
     * Where a look's exposure ramp starts: its black, its slope above it, the radius it is
     * rounded over, and that rounding's quadratic's scale.
     */
    @VisibleForTesting
    static final int LOOK_RAMP = 21;

    /**
     * Where a look's hue and saturation map's hue, saturation and value steps start, then 1 if
     * its values are sRGB-encoded; no hue steps for none.
     */
    @VisibleForTesting
    static final int LOOK_HUE_SAT_MAP = 25;

    /** Where a look's look table's steps and encoding start, as the map's. */
    @VisibleForTesting
    static final int LOOK_TABLE = 29;

    /** Where a look's tone table starts: the tone curve, linear in and out. */
    @VisibleForTesting
    static final int LOOK_TONE = 33;

    /** Where a look's table of sRGB's encoding starts, which encodes a map's values too. */
    @VisibleForTesting
    static final int LOOK_GAMMA = LOOK_TONE + LOOK_TABLE_ENTRIES;

    /** Where a look's table of sRGB's decoding starts. */
    @VisibleForTesting
    static final int LOOK_DECODE = LOOK_GAMMA + LOOK_TABLE_ENTRIES;

    /**
     * Where a look's maps start: the hue and saturation map's entries, then the look table's,
     * each value step by hue step by saturation step, each a hue shift in degrees, a saturation
     * scale and a value scale.
     */
    @VisibleForTesting
    static final int LOOK_MAPS = LOOK_DECODE + LOOK_TABLE_ENTRIES;

    /** The most hue, saturation or value steps a map is followed for, against a file that lies. */
    private static final int MAX_MAP_STEPS = 4096;

    /** ProPhoto RGB's primaries to XYZ D50, by rows, as the DNG SDK's dng_space_ProPhoto. */
    private static final double[] PROPHOTO = {
            0.7977, 0.1352, 0.0313,
            0.2880, 0.7119, 0.0001,
            0.0000, 0.0000, 0.8249};

    /** The DNG tag of the sensor's unmasked pixels: top, left, bottom and right. */
    private static final int TAG_ACTIVE_AREA = 50829;

    /** The Exif light source of CIE illuminant D65. */
    private static final int ILLUMINANT_D65 = 21;

    /** The DNG tag of the second calibration's illuminant. */
    private static final int TAG_CALIBRATION_ILLUMINANT_2 = 50779;

    /** How many times the white is refined from the neutral, as the DNG SDK's NeutralToXY. */
    private static final int WHITE_PASSES = 30;

    /**
     * Robertson's isotemperature lines (Wyszecki and Stiles), as the DNG SDK finds a white's
     * colour temperature: each line's reciprocal megakelvin, its point on the Planckian locus in
     * CIE 1960 u and v, and its slope.
     */
    private static final double[][] ISOTHERMS = {
            {0, 0.18006, 0.26352, -0.24341}, {10, 0.18066, 0.26589, -0.25479},
            {20, 0.18133, 0.26846, -0.26876}, {30, 0.18208, 0.27119, -0.28539},
            {40, 0.18293, 0.27407, -0.30470}, {50, 0.18388, 0.27709, -0.32675},
            {60, 0.18494, 0.28021, -0.35156}, {70, 0.18611, 0.28342, -0.37915},
            {80, 0.18740, 0.28668, -0.40955}, {90, 0.18880, 0.28997, -0.44278},
            {100, 0.19032, 0.29326, -0.47888}, {125, 0.19462, 0.30141, -0.58204},
            {150, 0.19962, 0.30921, -0.70471}, {175, 0.20525, 0.31647, -0.84901},
            {200, 0.21142, 0.32312, -1.0182}, {225, 0.21807, 0.32909, -1.2168},
            {250, 0.22511, 0.33439, -1.4512}, {275, 0.23247, 0.33904, -1.7298},
            {300, 0.24010, 0.34308, -2.0637}, {325, 0.24792, 0.34655, -2.4681},
            {350, 0.25591, 0.34951, -2.9641}, {375, 0.26400, 0.35200, -3.5814},
            {400, 0.27218, 0.35407, -4.3633}, {425, 0.28039, 0.35577, -5.3762},
            {450, 0.28863, 0.35714, -6.7262}, {475, 0.29685, 0.35823, -8.5955},
            {500, 0.30505, 0.35907, -11.324}, {525, 0.31320, 0.35968, -15.628},
            {550, 0.32129, 0.36011, -23.325}, {575, 0.32931, 0.36038, -40.770},
            {600, 0.33724, 0.36051, -116.45}};

    /** The DNG opcode that maps a plane through a polynomial. */
    private static final int OPCODE_MAP_POLYNOMIAL = 8;

    /** An opcode's flag: a reader that doesn't know it may skip it. */
    private static final int OPCODE_OPTIONAL = 1;

    /** An opcode's flag: it may be skipped for a preview, as this development is. */
    private static final int OPCODE_PREVIEW_SKIPPABLE = 2;

    /** The most entries a LinearizationTable can usefully have: one per 16-bit value. */
    private static final int MAX_LINEARIZATION_ENTRIES = 65536;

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

    /** A linear raw's recipe, table, corrections and layout, as the add-on reads them. */
    static final class Recipe {
        /** The levels, polynomials, matrix and tone table. */
        @NonNull
        final float[] numbers;

        /** The LinearizationTable as the add-on follows it, or null for none. */
        @Nullable
        final float[] linearization;

        /**
         * The interleaving and opcodes the add-on corrects, as it reads them; or null for a raw
         * with none, which develops a tile at a time without.
         */
        @Nullable
        final float[] corrections;

        /** The profile's look, from {@link #look}, as the add-on renders it; or null for none. */
        @Nullable
        final float[] look;

        /**
         * Where the raw lies and how it is tiled, as {@link CfaRaws#LAYOUT_CROP} and the rest
         * lay a CFA raw's, of {@link #LAYOUT_SIZE} values; the part shown is the raw's crop.
         */
        @NonNull
        final int[] layout;

        Recipe(@NonNull float[] numbers, @Nullable float[] linearization,
                @Nullable float[] corrections, @Nullable float[] look, @NonNull int[] layout) {
            this.numbers = numbers;
            this.linearization = linearization;
            this.corrections = corrections;
            this.look = look;
            this.layout = layout;
        }
    }

    private LinearRaws() {}

    /**
     * How to develop a JPEG XL linear raw, with what the add-on follows: its LinearizationTable,
     * corrections and the profile's look.
     *
     * @throws IOException if its tags cannot be read, or it needs something this doesn't do: a
     *     linearization table the add-on doesn't follow, a varying black level, a missing colour
     *     matrix, an opcode that may not be skipped, or interleaving the add-on doesn't follow
     */
    @WorkerThread
    @NonNull
    static Recipe of(@NonNull FileChannel channel, @NonNull RawPreview.Found raw)
            throws IOException {
        return of(channel, raw, JpegXl.canLinearizeLinearRaws(), JpegXl.canCorrectLinearRaws(),
                JpegXl.canRenderLooks());
    }

    /**
     * How to develop a JPEG XL linear raw, where the add-on does or doesn't follow a
     * LinearizationTable, and does or doesn't correct linear raws, without a look.
     */
    @VisibleForTesting
    @WorkerThread
    @NonNull
    static Recipe of(@NonNull FileChannel channel, @NonNull RawPreview.Found raw,
            boolean tables, boolean correct) throws IOException {
        return of(channel, raw, tables, correct, false);
    }

    /**
     * How to develop a JPEG XL linear raw, where the add-on does or doesn't follow a
     * LinearizationTable, does or doesn't correct linear raws, and does or doesn't render
     * looks: with corrections, the recipe's polynomials are the identity and the corrections
     * carry OpcodeList2's.
     */
    @VisibleForTesting
    @WorkerThread
    @NonNull
    static Recipe of(@NonNull FileChannel channel, @NonNull RawPreview.Found raw,
            boolean tables, boolean correct, boolean looks) throws IOException {
        Ifd[] ifds = ifds(channel, raw.ifd);
        Ifd image = ifds[1];
        float[] recipe = new float[RECIPE_TONE + TONE_SIZE];
        levels(image, recipe, tables);
        int[] active = activeArea(image, raw);
        float[] corrections = correct ? corrections(image, active) : null;
        if (!correct && (interleave(image, TAG_ROW_INTERLEAVE_FACTOR) != 1
                || interleave(image, TAG_COLUMN_INTERLEAVE_FACTOR) != 1)) {
            throw new IOException("Interleaved rows or columns aren't developed");
        }
        if (corrections == null) {
            polynomials(image, 3, active[3] - active[1], active[2] - active[0], recipe,
                    RECIPE_POLYNOMIALS);
        } else {
            for (int plane = 0; plane < 3; plane++) {
                recipe[RECIPE_POLYNOMIALS + plane * POLYNOMIAL_TERMS + 1] = 1;
            }
        }
        double[] matrix = colourMatrix(ifds[0], null);
        for (int i = 0; i < 9; i++) {
            recipe[RECIPE_MATRIX + i] = (float) matrix[i];
        }
        toneTable(recipe, RECIPE_TONE);
        int[] layout = new int[LAYOUT_SIZE];
        layout[CfaRaws.LAYOUT_WIDTH] = raw.imageWidth;
        layout[CfaRaws.LAYOUT_WIDTH + 1] = raw.imageHeight;
        layout[CfaRaws.LAYOUT_TILE_WIDTH] = raw.pieceWidth;
        layout[CfaRaws.LAYOUT_TILE_WIDTH + 1] = raw.pieceHeight;
        System.arraycopy(active, 0, layout, CfaRaws.LAYOUT_ACTIVE, 4);
        layout[CfaRaws.LAYOUT_CROP] = raw.top;
        layout[CfaRaws.LAYOUT_CROP + 1] = raw.left;
        layout[CfaRaws.LAYOUT_CROP + 2] = raw.top + raw.height;
        layout[CfaRaws.LAYOUT_CROP + 3] = raw.left + raw.width;
        return new Recipe(recipe, tables ? linearization(channel, raw) : null, corrections,
                looks ? look(ifds[0], false) : null, layout);
    }

    /**
     * The recipe that develops a JPEG XL linear raw a tile at a time, without corrections.
     *
     * @throws IOException as {@link #of} does where the add-on doesn't correct
     */
    @WorkerThread
    @NonNull
    static float[] recipe(@NonNull FileChannel channel, @NonNull RawPreview.Found raw)
            throws IOException {
        return recipe(channel, raw, JpegXl.canLinearizeLinearRaws());
    }

    /**
     * The recipe that develops a JPEG XL linear raw a tile at a time, where the add-on does or
     * doesn't follow a LinearizationTable: with one, the levels map the table's values.
     */
    @VisibleForTesting
    @WorkerThread
    @NonNull
    static float[] recipe(@NonNull FileChannel channel, @NonNull RawPreview.Found raw,
            boolean tables) throws IOException {
        return of(channel, raw, tables, false).numbers;
    }

    /**
     * The corrections a linear raw needs, as the add-on reads them: its interleaving and the
     * opcodes it applies, each list's in its order; or null if it needs none beyond one
     * polynomial a plane over the whole active area, which the recipe holds.
     *
     * @param active the ActiveArea's top, left, bottom and right
     * @throws IOException if an opcode that isn't applied may not be skipped, or one is damaged
     */
    @Nullable
    private static float[] corrections(@NonNull Ifd image, @NonNull int[] active)
            throws IOException {
        List<Float> out = new ArrayList<>();
        boolean needed = false;
        double rowFactor = interleave(image, TAG_ROW_INTERLEAVE_FACTOR);
        double columnFactor = interleave(image, TAG_COLUMN_INTERLEAVE_FACTOR);
        if (rowFactor != 1 || columnFactor != 1) {
            CfaRaws.add(out, CfaRaws.CORRECT_INTERLEAVE, (float) rowFactor, (float) columnFactor);
            needed = true;
        }
        long width = active[3] - active[1];
        long height = active[2] - active[0];
        boolean warped = false;
        int[] lists = {TAG_OPCODE_LIST_1, TAG_OPCODE_LIST_2, TAG_OPCODE_LIST_3};
        try {
            for (int l = 0; l < lists.length; l++) {
                byte[] bytes = image.bytes(lists[l]);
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
                    ByteBuffer parameters = opcodes.slice().order(ByteOrder.BIG_ENDIAN);
                    parameters.limit(size);
                    int list = l + 1;
                    boolean applied = false;
                    if (list == 2 && id == CfaRaws.OPCODE_MAP_POLYNOMIAL) {
                        applied = polynomial(parameters, width, height, out);
                    } else if (list == 2 && id == CfaRaws.OPCODE_GAIN_MAP) {
                        applied = CfaRaws.gainMap(parameters, 3, out);
                    } else if (list == 3 && id == CfaRaws.OPCODE_WARP_RECTILINEAR && !warped) {
                        applied = warped = CfaRaws.warp(parameters, out);
                    } else if (list == 3 && id == CfaRaws.OPCODE_WARP_RECTILINEAR_2
                            && !warped) {
                        applied = warped = CfaRaws.warp2(parameters, out);
                    } else if (list == 3 && id == CfaRaws.OPCODE_FIX_VIGNETTE_RADIAL) {
                        applied = CfaRaws.vignette(parameters, out);
                    }
                    needed |= applied && id != CfaRaws.OPCODE_MAP_POLYNOMIAL;
                    if (!applied && (flags & (OPCODE_OPTIONAL | OPCODE_PREVIEW_SKIPPABLE)) == 0) {
                        throw new IOException("Opcode " + id + " in list " + list
                                + " isn't developed");
                    }
                    opcodes.position(end);
                }
            }
        } catch (RuntimeException e) {
            // A list shorter than it says: BufferUnderflowException, or a position past the end.
            throw new IOException("An opcode list ends early", e);
        }
        if (!needed) {
            return null;
        }
        float[] corrections = new float[out.size()];
        for (int i = 0; i < corrections.length; i++) {
            corrections[i] = out.get(i);
        }
        return corrections;
    }

    /**
     * A MapPolynomial over the whole active area a pixel at a time: its first plane, number of
     * planes and nine coefficients, the constant first.
     */
    private static boolean polynomial(@NonNull ByteBuffer p, long width, long height,
            @NonNull List<Float> out) {
        if (p.remaining() < 36) {
            return false;
        }
        long top = p.getInt() & 0xFFFFFFFFL;
        long left = p.getInt() & 0xFFFFFFFFL;
        long bottom = p.getInt() & 0xFFFFFFFFL;
        long right = p.getInt() & 0xFFFFFFFFL;
        long plane = p.getInt() & 0xFFFFFFFFL;
        long planes = p.getInt() & 0xFFFFFFFFL;
        long rowPitch = p.getInt() & 0xFFFFFFFFL;
        long columnPitch = p.getInt() & 0xFFFFFFFFL;
        long degree = p.getInt() & 0xFFFFFFFFL;
        if (top != 0 || left != 0 || bottom < height || right < width || plane >= 3
                || planes < 1 || rowPitch != 1 || columnPitch != 1
                || degree >= POLYNOMIAL_TERMS || p.remaining() < 8 * (degree + 1)) {
            return false;
        }
        float[] numbers = new float[2 + POLYNOMIAL_TERMS];
        numbers[0] = plane;
        numbers[1] = Math.min(planes, 3 - plane);
        for (int k = 0; k <= degree; k++) {
            numbers[2 + k] = (float) p.getDouble();
        }
        CfaRaws.add(out, CfaRaws.CORRECT_POLYNOMIAL, numbers);
        return true;
    }

    /** An interleave factor, 1 without one. */
    private static double interleave(@NonNull Ifd image, int tag) throws IOException {
        double[] values = image.numbers(tag);
        if (values == null) {
            return 1;
        }
        if (values.length != 1 || !(values[0] >= 1) || values[0] > 0xFFFF) {
            throw new IOException("An interleave factor that can't be followed");
        }
        return values[0];
    }

    /** The ActiveArea's top, left, bottom and right, or the whole image without one. */
    @NonNull
    private static int[] activeArea(@NonNull Ifd image, @NonNull RawPreview.Found raw)
            throws IOException {
        double[] area = image.numbers(TAG_ACTIVE_AREA);
        if (area == null) {
            area = new double[] {0, 0, raw.imageHeight, raw.imageWidth};
        }
        if (area.length != 4 || !(area[0] >= 0) || !(area[1] >= 0)
                || area[2] > raw.imageHeight || area[3] > raw.imageWidth
                || !(area[2] > area[0]) || !(area[3] > area[1])) {
            throw new IOException("An active area outside the image");
        }
        int[] active = {(int) area[0], (int) area[1], (int) area[2], (int) area[3]};
        if (raw.top < active[0] || raw.left < active[1] || raw.top + raw.height > active[2]
                || raw.left + raw.width > active[3]) {
            throw new IOException("A crop outside the active area");
        }
        return active;
    }

    /**
     * A JPEG XL linear raw's LinearizationTable, as the add-on follows it: the largest integer
     * its codestream stores, which the add-on decodes its samples as a fraction of, and then each
     * stored integer's linear value. Null without one.
     *
     * @throws IOException if its tags cannot be read, or the table can't be followed
     */
    @WorkerThread
    @Nullable
    static float[] linearization(@NonNull FileChannel channel, @NonNull RawPreview.Found raw)
            throws IOException {
        Ifd image = ifds(channel, raw.ifd)[1];
        double[] table = image.numbers(TAG_LINEARIZATION_TABLE);
        if (table == null) {
            return null;
        }
        double[] bits = image.numbers(TAG_BITS_PER_SAMPLE);
        double[] format = image.numbers(TAG_SAMPLE_FORMAT);
        if ((format != null && format.length > 0 && format[0] == SAMPLE_FORMAT_FLOAT)
                || bits == null || bits.length == 0 || bits[0] < 1 || bits[0] > 16) {
            throw new IOException("A linearization table on other than integers of 16 bits");
        }
        if (table.length == 0 || table.length > MAX_LINEARIZATION_ENTRIES) {
            throw new IOException("A linearization table of " + table.length + " entries");
        }
        float[] linearization = new float[1 + table.length];
        linearization[0] = (float) (Math.pow(2, bits[0]) - 1);
        for (int i = 0; i < table.length; i++) {
            linearization[1 + i] = (float) table[i];
        }
        return linearization;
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
     * Fills in a tone table of {@link #TONE_SIZE} entries: the filmic curve and sRGB's encoding,
     * for evenly spaced linear values from 0 to 1.
     */
    static void toneTable(@NonNull float[] recipe, int at) {
        for (int i = 0; i < TONE_SIZE; i++) {
            recipe[at + i] = (float) srgb(tone(i / (TONE_SIZE - 1.0)));
        }
    }

    /**
     * Fills in the scales and offsets that map each plane from black to white: from the decoded
     * samples, or with a LinearizationTable the add-on follows, from the table's values.
     */
    private static void levels(@NonNull Ifd image, @NonNull float[] recipe, boolean tables)
            throws IOException {
        boolean table = image.has(TAG_LINEARIZATION_TABLE);
        if ((table && !tables) || image.has(TAG_BLACK_LEVEL_DELTA_H)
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
        // samples as they are; through a table, it hands over the table's values.
        double maximum = floating ? 1 : Math.pow(2, bits[0]) - 1;
        double unit = table ? 1 : maximum;
        double[] black = perPlane(image.numbers(TAG_BLACK_LEVEL), 0);
        double[] white = perPlane(image.numbers(TAG_WHITE_LEVEL), maximum);
        for (int plane = 0; plane < 3; plane++) {
            double range = white[plane] - black[plane];
            if (!(range > 0)) {
                throw new IOException("A white level at or below the black level");
            }
            recipe[RECIPE_SCALE + plane] = (float) (unit / range);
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
        Colour colour = colour(ifd0);
        if (neutralOut != null) {
            System.arraycopy(colour.neutral, 0, neutralOut, 0, 3);
        }
        return scale(multiply(pcsToSrgb(), colour.cameraToPcs), Math.pow(2, colour.exposure));
    }

    /** A raw's colour, as the camera profile and the white balance give it. */
    private static final class Colour {
        /**
         * The camera's values to XYZ D50, the DNG profile connection space: the neutral to D50's
         * white at a luminance of 1.
         */
        @NonNull
        final double[] cameraToPcs;

        /** AsShotNeutral, or the neutral AsShotWhiteXY gives, scaled so its largest is 1. */
        @NonNull
        final double[] neutral;

        /** The white the neutral stands for, as a chromaticity. */
        @NonNull
        final double[] whiteXy;

        /** BaselineExposure and BaselineExposureOffset, in stops. */
        final double exposure;

        Colour(@NonNull double[] cameraToPcs, @NonNull double[] neutral,
                @NonNull double[] whiteXy, double exposure) {
            this.cameraToPcs = cameraToPcs;
            this.neutral = neutral;
            this.whiteXy = whiteXy;
            this.exposure = exposure;
        }
    }

    /** XYZ D50 to linear sRGB, by Bradford's adaptation to D65. */
    @NonNull
    private static double[] pcsToSrgb() throws IOException {
        return multiply(XYZ_TO_SRGB, bradford(xyz(D50[0], D50[1]), xyz(D65[0], D65[1])));
    }

    /** A raw's colour, from IFD0's profile and white balance. */
    @WorkerThread
    @NonNull
    private static Colour colour(@NonNull Ifd ifd0) throws IOException {
        double[] balance = ifd0.numbers(TAG_ANALOG_BALANCE);
        double[] analog = balance != null && balance.length == 3
                ? diagonal(balance[0], balance[1], balance[2]) : diagonal(1, 1, 1);
        Calibrations calibrations = new Calibrations(ifd0, analog);
        double[] neutral = ifd0.numbers(TAG_AS_SHOT_NEUTRAL);
        double[] whiteXy;
        if (neutral == null) {
            whiteXy = ifd0.numbers(TAG_AS_SHOT_WHITE_XY);
            if (whiteXy == null || whiteXy.length != 2 || !(whiteXy[1] > 0)) {
                throw new IOException("A DNG without its white balance");
            }
        } else {
            if (neutral.length != 3 || !(neutral[0] > 0 && neutral[1] > 0 && neutral[2] > 0)) {
                throw new IOException("A white balance for other than three colours, or zero");
            }
            whiteXy = calibrations.whiteOf(neutral);
        }
        double g = calibrations.weight(whiteXy);
        // As the DNG SDK, the colour matrices are weighed with AnalogBalance and the
        // calibrations in them.
        double[] xyzToCamera = calibrations.xyzToCamera(whiteXy);
        double[] forwardMatrix = calibrations.blend(calibrations.forwardMatrix1,
                calibrations.forwardMatrix2, g);
        double[] calibration = calibrations.blend(calibrations.calibration1,
                calibrations.calibration2, g);
        double[] toReference = invert(multiply(analog, calibration));
        if (neutral == null) {
            neutral = apply(xyzToCamera, xyz(whiteXy[0], whiteXy[1]));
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
        double[] cameraToXyz;
        if (forwardMatrix != null) {
            double[] reference = apply(toReference, neutral);
            cameraToXyz = multiply(multiply(forwardMatrix,
                    diagonal(1 / reference[0], 1 / reference[1], 1 / reference[2])),
                    toReference);
        } else {
            cameraToXyz = invert(xyzToCamera);
            double[] white = apply(cameraToXyz, neutral);
            double sum = white[0] + white[1] + white[2];
            cameraToXyz = multiply(bradford(xyz(white[0] / sum, white[1] / sum),
                    xyz(D50[0], D50[1])), cameraToXyz);
            cameraToXyz = scale(cameraToXyz, 1 / apply(cameraToXyz, neutral)[1]);
        }
        double exposure = first(ifd0, TAG_BASELINE_EXPOSURE)
                + first(ifd0, TAG_BASELINE_EXPOSURE_OFFSET);
        return new Colour(cameraToXyz, neutral, whiteXy, exposure);
    }

    /**
     * The camera profile's look, as the add-on renders it, or null for a profile without one:
     * no ProfileHueSatMap, ProfileLookTable or ProfileToneCurve that can be followed.
     *
     * <p>As the DNG SDK's dng_render: each camera value is held at the camera's white, and the
     * camera's values go to linear ProPhoto RGB, held to 0..1 (the profile's matrices with the
     * white balance in, without the exposure). The ProfileHueSatMap follows, the two weighed by
     * the white's colour temperature as the matrices are; then the exposure ramp, BaselineExposure
     * and BaselineExposureOffset over a default black of 0.5% of white (none where
     * DefaultBlackRender says so, or for an output-referred raw), rounded into black; then the
     * ProfileLookTable; then the tone curve, on the largest and smallest of each pixel's values
     * and the middle one between them: the ProfileToneCurve by the SDK's spline, or this class's
     * filmic curve in place of Adobe's default curve (none for an output-referred raw), after the
     * SDK's darkening for a negative exposure. Last, linear sRGB and its encoding.</p>
     *
     * @param whiteBalanced whether the add-on renders white-balanced values held at 1, as a CFA
     *     raw's are
     * @throws IOException if the profile's colour can't be worked out
     */
    @WorkerThread
    @Nullable
    static float[] look(@NonNull Ifd ifd0, boolean whiteBalanced) throws IOException {
        int[] hueSatSteps = steps(ifd0, TAG_HUE_SAT_MAP_DIMS);
        double[] hueSat1 = entries(ifd0, TAG_HUE_SAT_MAP_DATA_1, hueSatSteps);
        double[] hueSat2 = entries(ifd0, TAG_HUE_SAT_MAP_DATA_2, hueSatSteps);
        int[] tableSteps = steps(ifd0, TAG_LOOK_TABLE_DIMS);
        double[] table = entries(ifd0, TAG_LOOK_TABLE_DATA, tableSteps);
        Spline curve = Spline.of(ifd0.numbers(TAG_PROFILE_TONE_CURVE));
        if (hueSat1 == null && table == null && curve == null) {
            return null;
        }
        Colour colour = colour(ifd0);
        int hueSatCount = hueSat1 == null ? 0 : hueSat1.length;
        float[] look = new float[LOOK_MAPS + hueSatCount + (table == null ? 0 : table.length)];
        double[] proPhotoToPcs = toPcs(PROPHOTO);
        double[] toProPhoto = multiply(invert(proPhotoToPcs), colour.cameraToPcs);
        double[] white = colour.neutral;
        if (whiteBalanced) {
            toProPhoto = multiply(toProPhoto, diagonal(white[0], white[1], white[2]));
            white = new double[] {1, 1, 1};
        }
        double[] toSrgb = multiply(pcsToSrgb(), proPhotoToPcs);
        for (int i = 0; i < 9; i++) {
            look[LOOK_TO_PROPHOTO + i] = (float) toProPhoto[i];
            look[LOOK_TO_SRGB + i] = (float) toSrgb[i];
        }
        for (int i = 0; i < 3; i++) {
            look[LOOK_WHITE + i] = (float) white[i];
        }

        // The exposure ramp, as the SDK's dng_function_exposure_ramp.
        boolean outputReferred = first(ifd0, TAG_COLORIMETRIC_REFERENCE) != 0;
        double shadows = outputReferred || first(ifd0, TAG_DEFAULT_BLACK_RENDER) == 1 ? 0
                : DEFAULT_SHADOWS;
        double[] shadowScale = ifd0.numbers(TAG_SHADOW_SCALE);
        double rampWhite = 1 / Math.pow(2, Math.max(0, colour.exposure));
        double black = Math.min(rampWhite * 0.99, shadows * 0.001
                * (shadowScale != null && shadowScale.length > 0 ? shadowScale[0] : 1));
        double slope = 1 / (rampWhite - black);
        double radius = Math.min(0.5 * black, 1 / (16 * slope));
        look[LOOK_RAMP] = (float) black;
        look[LOOK_RAMP + 1] = (float) slope;
        look[LOOK_RAMP + 2] = (float) radius;
        look[LOOK_RAMP + 3] = radius > 0 ? (float) (slope / (4 * radius)) : 0;

        // The maps: the hue and saturation map weighed between the two as dng_render does.
        int at = LOOK_MAPS;
        if (hueSat1 != null) {
            put(look, LOOK_HUE_SAT_MAP, hueSatSteps, first(ifd0, TAG_HUE_SAT_MAP_ENCODING) == 1);
            float weight = (float) hueSatWeight(ifd0, colour, hueSat2 != null);
            for (int i = 0; i < hueSat1.length; i++) {
                look[at++] = weight >= 1 || hueSat2 == null ? (float) hueSat1[i]
                        : weight <= 0 ? (float) hueSat2[i]
                        : weight * (float) hueSat1[i] + (1 - weight) * (float) hueSat2[i];
            }
        }
        if (table != null) {
            put(look, LOOK_TABLE, tableSteps, first(ifd0, TAG_LOOK_TABLE_ENCODING) == 1);
            for (double entry : table) {
                look[at++] = (float) entry;
            }
        }

        // The tables: the tone curve after the darkening, and sRGB's encoding and decoding.
        for (int i = 0; i < LOOK_TABLE_ENTRIES; i++) {
            double x = i / (LOOK_TABLE_ENTRIES - 1.0);
            double darkened = exposureTone(x, colour.exposure);
            look[LOOK_TONE + i] = (float) (curve != null ? curve.at(darkened)
                    : outputReferred ? darkened : tone(darkened));
            look[LOOK_GAMMA + i] = (float) srgb(x);
            look[LOOK_DECODE + i] = (float) (x <= 0.04045 ? x / 12.92
                    : Math.pow((x + 0.055) / 1.055, 2.4));
        }
        return look;
    }

    /** A map's steps and encoding, where a look holds them. */
    private static void put(@NonNull float[] look, int at, @NonNull int[] steps,
            boolean encoded) {
        look[at] = steps[0];
        look[at + 1] = steps[1];
        look[at + 2] = steps[2];
        look[at + 3] = encoded ? 1 : 0;
    }

    /**
     * A map's hue, saturation and value steps, or null without them or with too few: a hue step
     * or more, two saturation steps or more. No value steps, or 0, is one.
     */
    @Nullable
    private static int[] steps(@NonNull Ifd ifd0, int tag) throws IOException {
        double[] steps = ifd0.numbers(tag);
        if (steps == null || (steps.length != 2 && steps.length != 3)) {
            return null;
        }
        int hues = (int) steps[0];
        int saturations = (int) steps[1];
        int values = steps.length == 3 ? Math.max(1, (int) steps[2]) : 1;
        if (hues < 1 || saturations < 2 || hues > MAX_MAP_STEPS
                || saturations > MAX_MAP_STEPS || values > MAX_MAP_STEPS) {
            return null;
        }
        return new int[] {hues, saturations, values};
    }

    /** A map's entries, three each, or null without them or without as many as its steps. */
    @Nullable
    private static double[] entries(@NonNull Ifd ifd0, int tag, @Nullable int[] steps)
            throws IOException {
        if (steps == null) {
            return null;
        }
        double[] entries = ifd0.numbers(tag);
        long count = 3L * steps[0] * steps[1] * steps[2];
        return entries != null && entries.length == count ? entries : null;
    }

    /**
     * The first hue and saturation map's weight, as the DNG SDK's HueSatMapForWhite: by the
     * white's colour temperature between the two illuminants', in inverse temperature; 1 with
     * one map, or an illuminant of no known temperature.
     */
    private static double hueSatWeight(@NonNull Ifd ifd0, @NonNull Colour colour, boolean two)
            throws IOException {
        double t1 = temperature(first(ifd0, TAG_CALIBRATION_ILLUMINANT_1));
        double t2 = temperature(first(ifd0, TAG_CALIBRATION_ILLUMINANT_2));
        if (!two || t1 <= 0 || t2 <= 0 || t1 == t2) {
            return 1;
        }
        double low = Math.min(t1, t2);
        double high = Math.max(t1, t2);
        double t = temperatureOf(colour.whiteXy);
        double g = t <= low ? 1 : t >= high ? 0 : (1 / t - 1 / high) / (1 / low - 1 / high);
        return t1 < t2 ? g : 1 - g;
    }

    /**
     * The DNG SDK's darkening for a negative exposure, which dng_render puts before the tone
     * curve: the exposure's slope below a quarter, and a quadratic to 1 above.
     */
    @VisibleForTesting
    static double exposureTone(double x, double exposure) {
        if (exposure >= 0) {
            return x;
        }
        double slope = Math.pow(2, exposure);
        double a = 16.0 / 9.0 * (1 - slope);
        double b = slope - 0.5 * a;
        double c = 1 - a - b;
        return x <= 0.25 ? x * slope : (a * x + b) * x + c;
    }

    /** A colour space's matrix to XYZ D50, scaled so its white is D50, as the SDK's. */
    @NonNull
    private static double[] toPcs(@NonNull double[] m) {
        double[] white = xyz(D50[0], D50[1]);
        double[] sums = apply(m, new double[] {1, 1, 1});
        return multiply(diagonal(white[0] / sums[0], white[1] / sums[1], white[2] / sums[2]), m);
    }

    /**
     * A ProfileToneCurve as the DNG SDK's dng_spline_solver solves it: a cubic through each
     * point, its slopes such that the curve is smooth to the second derivative, which is 0 at
     * the ends; the end points' outputs past them.
     */
    @VisibleForTesting
    static final class Spline {
        /** Each point's input, rising. */
        @NonNull
        private final double[] mX;

        /** Each point's output. */
        @NonNull
        private final double[] mY;

        /** Each point's slope. */
        @NonNull
        private final double[] mS;

        private Spline(@NonNull double[] x, @NonNull double[] y) {
            mX = x;
            mY = y;
            int n = x.length;
            double[] s = new double[n];
            double a = x[1] - x[0];
            double b = (y[1] - y[0]) / a;
            s[0] = b;
            for (int j = 2; j < n; j++) {
                double c = x[j] - x[j - 1];
                double d = (y[j] - y[j - 1]) / c;
                s[j - 1] = (b * c + d * a) / (a + c);
                a = c;
                b = d;
            }
            s[n - 1] = 2 * b - s[n - 2];
            s[0] = 2 * s[0] - s[1];
            if (n > 2) {
                double[] e = new double[n];
                double[] f = new double[n];
                double[] g = new double[n];
                f[0] = 0.5;
                e[n - 1] = 0.5;
                g[0] = 0.75 * (s[0] + s[1]);
                g[n - 1] = 0.75 * (s[n - 2] + s[n - 1]);
                for (int j = 1; j < n - 1; j++) {
                    a = (x[j + 1] - x[j - 1]) * 2;
                    e[j] = (x[j + 1] - x[j]) / a;
                    f[j] = (x[j] - x[j - 1]) / a;
                    g[j] = 1.5 * s[j];
                }
                for (int j = 1; j < n; j++) {
                    a = 1 - f[j - 1] * e[j];
                    if (j != n - 1) {
                        f[j] /= a;
                    }
                    g[j] = (g[j] - g[j - 1] * e[j]) / a;
                }
                for (int j = n - 2; j >= 0; j--) {
                    g[j] = g[j] - f[j] * g[j + 1];
                }
                s = g;
            }
            mS = s;
        }

        /**
         * A tone curve's spline, or null for none or one the SDK wouldn't take: fewer than two
         * points, a value outside 0..1, or inputs that don't rise.
         */
        @Nullable
        static Spline of(@Nullable double[] pairs) {
            if (pairs == null || pairs.length < 4 || pairs.length % 2 != 0) {
                return null;
            }
            double[] x = new double[pairs.length / 2];
            double[] y = new double[x.length];
            for (int i = 0; i < x.length; i++) {
                x[i] = pairs[2 * i];
                y[i] = pairs[2 * i + 1];
                if (!(x[i] >= 0 && x[i] <= 1 && y[i] >= 0 && y[i] <= 1)
                        || (i > 0 && !(x[i] > x[i - 1]))) {
                    return null;
                }
            }
            return new Spline(x, y);
        }

        /** The curve at an input, as the SDK's Evaluate and EvaluateSplineSegment. */
        double at(double t) {
            int n = mX.length;
            if (t <= mX[0]) {
                return mY[0];
            }
            if (t >= mX[n - 1]) {
                return mY[n - 1];
            }
            int j = 1;
            while (t > mX[j]) {
                j++;
            }
            double a = mX[j] - mX[j - 1];
            double b = (t - mX[j - 1]) / a;
            double c = (mX[j] - t) / a;
            return ((mY[j - 1] * (2 - c + b) + mS[j - 1] * a * b) * c * c)
                    + ((mY[j] * (2 - b + c) - mS[j] * a * c) * b * b);
        }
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

    /**
     * A profile's one or two calibrations, and how the DNG SDK weighs them by the colour
     * temperature of the white: each ColorMatrix, ForwardMatrix and CameraCalibration with the
     * temperature of its illuminant. With one, or an illuminant of no known temperature, only
     * the D65 calibration, or else the first, is used.
     */
    private static final class Calibrations {
        /** The first calibration's ColorMatrix: XYZ to the camera's colours. */
        @NonNull
        final double[] colorMatrix1;

        /** The second's, or the first's where only one is used. */
        @NonNull
        final double[] colorMatrix2;

        /** The first calibration's ForwardMatrix, or null. */
        @Nullable
        final double[] forwardMatrix1;

        /** The second's, or null. */
        @Nullable
        final double[] forwardMatrix2;

        /** The first calibration's CameraCalibration, or the identity. */
        @NonNull
        final double[] calibration1;

        /** The second's. */
        @NonNull
        final double[] calibration2;

        /** The first's illuminant's colour temperature, the lower of the two. */
        final double temperature1;

        /** The second's, or the first's where only one is used. */
        final double temperature2;

        /** AnalogBalance, as a matrix. */
        @NonNull
        final double[] analog;

        Calibrations(@NonNull Ifd ifd0, @NonNull double[] analog) throws IOException {
            this.analog = analog;
            double[] m1 = matrix(ifd0, TAG_COLOR_MATRIX_1);
            double[] m2 = matrix(ifd0, TAG_COLOR_MATRIX_2);
            double t1 = temperature(first(ifd0, TAG_CALIBRATION_ILLUMINANT_1));
            double t2 = temperature(first(ifd0, TAG_CALIBRATION_ILLUMINANT_2));
            int[] tags1 = {TAG_COLOR_MATRIX_1, TAG_FORWARD_MATRIX_1, TAG_CAMERA_CALIBRATION_1};
            int[] tags2 = {TAG_COLOR_MATRIX_2, TAG_FORWARD_MATRIX_2, TAG_CAMERA_CALIBRATION_2};
            if (m1 == null) {
                throw new IOException("A DNG without a colour matrix for three colours");
            }
            if (m2 == null || t1 <= 0 || t2 <= 0 || t1 == t2) {
                // One calibration: the D65 one where there is one.
                double[] illuminant1 = ifd0.numbers(TAG_CALIBRATION_ILLUMINANT_1);
                boolean second = m2 != null && (illuminant1 == null || illuminant1.length == 0
                        || illuminant1[0] != ILLUMINANT_D65);
                tags2 = second ? tags2 : tags1;
                tags1 = tags2;
                t1 = 5000;
                t2 = 5000;
            } else if (t1 > t2) {
                int[] swap = tags1;
                tags1 = tags2;
                tags2 = swap;
                double t = t1;
                t1 = t2;
                t2 = t;
            }
            colorMatrix1 = matrix(ifd0, tags1[0]);
            colorMatrix2 = matrix(ifd0, tags2[0]);
            double[] f1 = matrix(ifd0, tags1[1]);
            double[] f2 = matrix(ifd0, tags2[1]);
            // A forward matrix for one calibration alone stands for both.
            forwardMatrix1 = f1 != null ? f1 : f2;
            forwardMatrix2 = f2 != null ? f2 : f1;
            double[] c1 = matrix(ifd0, tags1[2]);
            double[] c2 = matrix(ifd0, tags2[2]);
            calibration1 = c1 != null ? c1 : diagonal(1, 1, 1);
            calibration2 = c2 != null ? c2 : diagonal(1, 1, 1);
            temperature1 = t1;
            temperature2 = t2;
        }

        /** The weight of the first calibration for a white, by inverse temperature. */
        double weight(@NonNull double[] whiteXy) {
            if (temperature1 == temperature2) {
                return 1;
            }
            double t = temperatureOf(whiteXy);
            if (t <= temperature1) {
                return 1;
            }
            if (t >= temperature2) {
                return 0;
            }
            return (1 / t - 1 / temperature2) / (1 / temperature1 - 1 / temperature2);
        }

        /** Two matrices weighted, either null standing for the other. */
        @Nullable
        double[] blend(@Nullable double[] first, @Nullable double[] second, double g) {
            if (first == null || second == null) {
                return first != null ? first : second;
            }
            double[] out = new double[9];
            for (int i = 0; i < 9; i++) {
                out[i] = g * first[i] + (1 - g) * second[i];
            }
            return out;
        }

        /** XYZ to the camera's colours for a white: AnalogBalance, calibration and ColorMatrix. */
        @NonNull
        double[] xyzToCamera(@NonNull double[] whiteXy) {
            double g = weight(whiteXy);
            return blend(multiply(multiply(analog, calibration1), colorMatrix1),
                    multiply(multiply(analog, calibration2), colorMatrix2), g);
        }

        /**
         * The white a neutral stands for, as the DNG SDK's NeutralToXY finds it: from D50, each
         * pass maps the neutral to XYZ by the matrices that pass's white weighs, until it holds
         * still; or, oscillating at the last pass, the mean of the last two.
         */
        @NonNull
        double[] whiteOf(@NonNull double[] neutral) throws IOException {
            double[] last = D50.clone();
            for (int pass = 0; pass < WHITE_PASSES; pass++) {
                double[] xyz = apply(invert(xyzToCamera(last)), neutral);
                double sum = xyz[0] + xyz[1] + xyz[2];
                if (!(sum > 0)) {
                    throw new IOException("A white balance that is no colour");
                }
                double[] next = {xyz[0] / sum, xyz[1] / sum};
                if (Math.abs(next[0] - last[0]) + Math.abs(next[1] - last[1]) < 1e-7) {
                    return next;
                }
                if (pass == WHITE_PASSES - 1) {
                    next = new double[] {(last[0] + next[0]) / 2, (last[1] + next[1]) / 2};
                }
                last = next;
            }
            return last;
        }
    }

    /**
     * The colour temperature of a white, by Robertson's method as the DNG SDK has it: between
     * the two isotemperature lines it falls between, interpolated in reciprocal temperature.
     */
    @VisibleForTesting
    static double temperatureOf(@NonNull double[] xy) {
        double denominator = 1.5 - xy[0] + 6 * xy[1];
        double u = 2 * xy[0] / denominator;
        double v = 3 * xy[1] / denominator;
        double lastDt = 0;
        for (int i = 1; i < ISOTHERMS.length; i++) {
            double du = 1;
            double dv = ISOTHERMS[i][3];
            double length = Math.sqrt(1 + dv * dv);
            du /= length;
            dv /= length;
            double uu = u - ISOTHERMS[i][1];
            double vv = v - ISOTHERMS[i][2];
            double dt = -uu * dv + vv * du;
            if (dt <= 0 || i == ISOTHERMS.length - 1) {
                dt = Math.max(0, -dt);
                double f = i == 1 ? 0 : dt / (lastDt + dt);
                return 1e6 / (ISOTHERMS[i - 1][0] * f + ISOTHERMS[i][0] * (1 - f));
            }
            lastDt = dt;
        }
        return 0;
    }

    /**
     * An Exif light source's colour temperature, as the DNG SDK's IlluminantToTemperature has
     * it, or 0 for one it doesn't know.
     */
    @VisibleForTesting
    static double temperature(double illuminant) {
        switch ((int) illuminant) {
            case 17: // Standard light A
            case 3: // Tungsten
                return 2850;
            case 16: // Warm white fluorescent
                return 2925;
            case 24: // ISO studio tungsten
                return 3200;
            case 15: // White fluorescent
                return 3525;
            case 14: // Cool white fluorescent
            case 2: // Fluorescent
                return 4150;
            case 23: // D50
                return 5000;
            case 13: // Day white fluorescent
                return 5050;
            case 20: // D55
            case 1: // Daylight
            case 9: // Fine weather
            case 4: // Flash
            case 18: // Standard light B
                return 5500;
            case 12: // Daylight fluorescent
                return 6400;
            case 21: // D65
            case 19: // Standard light C
            case 10: // Cloudy
                return 6500;
            case 22: // D75
            case 11: // Shade
                return 7500;
            default:
                return 0;
        }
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
