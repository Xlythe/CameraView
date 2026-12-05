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
import java.util.List;

/**
 * How to develop a DNG's JPEG XL CFA raw for display: the layout and recipe the add-on's
 * developCfaRaw reads, worked out from the raw's IFD and IFD0's camera profile by the DNG
 * specification's maths.
 *
 * <p>The raw is a Bayer mosaic. Each stored sample goes through the LinearizationTable, its CFA
 * site's black level (BlackLevel repeating from the ActiveArea's top left, as the CFA pattern
 * does), the WhiteLevel and OpcodeList2's MapPolynomial, and then the white balance, clipped at
 * the camera's white so that clipped highlights stay white. The add-on demosaics that, and one
 * matrix takes the white-balanced colours to linear sRGB: {@link LinearRaws}'s, with the white
 * balance taken out. The same tone table follows. The part shown is the raw's DefaultCrop.</p>
 *
 * <p>Where the add-on corrects CFA raws, the development also follows the raw's stored rows and
 * columns interleaved (RowInterleaveFactor and ColumnInterleaveFactor), and the opcodes a phone's
 * raw carries: OpcodeList1's FixBadPixelsConstant and FixBadPixelsList on the stored samples;
 * OpcodeList2's GainMap (lens shading), MapPolynomial and bad pixels, in its order; and
 * OpcodeList3's WarpRectilinear or WarpRectilinear2 (distortion and lateral colour) and
 * FixVignetteRadial, in its order. These are handed over as corrections; a raw with none develops
 * without. {@link LinearRaws} reads a linear raw's opcodes with the same parsers.</p>
 *
 * <p>Where the profile has a look and the add-on renders looks, the white-balanced values are
 * rendered with it, as {@link LinearRaws#look} describes, in place of the matrix and tone
 * table.</p>
 *
 * <p>A raw the development can't follow gives way to the file's other images: a pattern other
 * than Bayer's 2x2, floating-point samples, a black level varying by row or column, a
 * DefaultScale other than 1, or an opcode it doesn't apply that may not be skipped; and, where
 * the add-on doesn't correct, interleaved rows or columns.</p>
 */
final class CfaRaws {
    /** Where a layout's image width is; its height follows. */
    static final int LAYOUT_WIDTH = 0;

    /** Where a layout's tile width is, or the width for strips; the tile height follows. */
    static final int LAYOUT_TILE_WIDTH = 2;

    /** Where a layout's ActiveArea starts: top, left, bottom and right, in the image. */
    static final int LAYOUT_ACTIVE = 4;

    /**
     * Where the part shown starts: top, left, bottom and right, in the image. {@link JxlTiles}
     * moves it to develop a region.
     */
    static final int LAYOUT_CROP = 8;

    /**
     * Where the colour plane at each site of the 2x2 pattern starts, from the active area's top
     * left, row by row: 0, 1 and 2 for the camera's first, second and third colours, of which
     * the second is the green on the pattern's diagonal.
     */
    static final int LAYOUT_PLANES = 12;

    /** Where a layout's LinearizationTable starts; it fills the rest, and may be empty. */
    @VisibleForTesting
    static final int LAYOUT_TABLE = 16;

    /** Where a recipe's black level at each of the four sites starts. */
    @VisibleForTesting
    static final int RECIPE_BLACK = 0;

    /** Where a recipe's scale is: 1 / (WhiteLevel - the largest black level). */
    @VisibleForTesting
    static final int RECIPE_SCALE = 4;

    /** Where a recipe's white balance gain at each of the four sites starts. */
    @VisibleForTesting
    static final int RECIPE_GAINS = 5;

    /** Where a recipe's MapPolynomial for the one plane starts, the constant first. */
    @VisibleForTesting
    static final int RECIPE_POLYNOMIAL = 9;

    /** Where a recipe's matrix from white-balanced colours to linear sRGB starts, by rows. */
    @VisibleForTesting
    static final int RECIPE_MATRIX = RECIPE_POLYNOMIAL + LinearRaws.POLYNOMIAL_TERMS;

    /** Where a recipe's tone table starts; it fills the rest. */
    @VisibleForTesting
    static final int RECIPE_TONE = RECIPE_MATRIX + 9;

    /** The plane the add-on demosaics as green: the one sampled twice. */
    private static final int GREEN = 1;

    /** The TIFF tag of each sample's bits. */
    private static final int TAG_BITS_PER_SAMPLE = 0x0102;

    /** The TIFF tag of whether samples are integers or floats. */
    private static final int TAG_SAMPLE_FORMAT = 0x0153;

    /** TIFF's sample format for floats. */
    private static final int SAMPLE_FORMAT_FLOAT = 3;

    /** The TIFF/EP tag of the CFA pattern's rows and columns. */
    private static final int TAG_CFA_REPEAT_PATTERN_DIM = 33421;

    /** The TIFF/EP tag of the colour at each site of the CFA pattern, row by row. */
    private static final int TAG_CFA_PATTERN = 33422;

    /** The DNG tag of the colour of each of the camera's planes. */
    private static final int TAG_CFA_PLANE_COLOR = 50710;

    /** The DNG tag of how the sensor's sites are laid out: 1 for a rectangular grid. */
    private static final int TAG_CFA_LAYOUT = 50711;

    /** The DNG tag of a table that maps stored samples to linear ones. */
    private static final int TAG_LINEARIZATION_TABLE = 50712;

    /** The DNG tag of the rows and columns of BlackLevel's repeating pattern. */
    private static final int TAG_BLACK_LEVEL_REPEAT_DIM = 50713;

    /** The DNG tag of the black level, as a repeating pattern. */
    private static final int TAG_BLACK_LEVEL = 50714;

    /** The DNG tag of per-column changes to the black level. */
    private static final int TAG_BLACK_LEVEL_DELTA_H = 50715;

    /** The DNG tag of per-row changes to the black level. */
    private static final int TAG_BLACK_LEVEL_DELTA_V = 50716;

    /** The DNG tag of the white level. */
    private static final int TAG_WHITE_LEVEL = 50717;

    /** The DNG tag of how much to stretch the raw across and down, for non-square pixels. */
    private static final int TAG_DEFAULT_SCALE = 50718;

    /** The DNG tag of the sensor's unmasked pixels: top, left, bottom and right. */
    private static final int TAG_ACTIVE_AREA = 50829;

    /** The DNG tag of how many fields the rows are stored interleaved in. */
    private static final int TAG_ROW_INTERLEAVE_FACTOR = 50975;

    /** DNG 1.7's tag of how many fields the columns are stored interleaved in. */
    private static final int TAG_COLUMN_INTERLEAVE_FACTOR = 52547;

    /** The DNG tag of the opcodes applied to the raw as it is stored. */
    private static final int TAG_OPCODE_LIST_1 = 51008;

    /** The DNG tag of the opcodes applied once the raw is mapped to linear values. */
    private static final int TAG_OPCODE_LIST_2 = 51009;

    /** The DNG tag of the opcodes applied after demosaicing. */
    private static final int TAG_OPCODE_LIST_3 = 51022;

    /** The DNG opcode that warps each plane by a radial and tangential lens model. */
    static final int OPCODE_WARP_RECTILINEAR = 1;

    /** The DNG opcode that multiplies the image by a radial gain, for vignetting. */
    static final int OPCODE_FIX_VIGNETTE_RADIAL = 3;

    /** The DNG opcode that fixes samples equal to a constant from their neighbours. */
    private static final int OPCODE_FIX_BAD_PIXELS_CONSTANT = 4;

    /** The DNG opcode that fixes listed samples and rectangles from their neighbours. */
    private static final int OPCODE_FIX_BAD_PIXELS_LIST = 5;

    /** The DNG opcode that maps a plane through a polynomial. */
    static final int OPCODE_MAP_POLYNOMIAL = 8;

    /** The DNG opcode that multiplies an area by an interpolated map of gains. */
    static final int OPCODE_GAIN_MAP = 9;

    /**
     * DNG 1.6's opcode that warps each plane by a radial polynomial in r of up to 15 terms, or
     * its reciprocal, held to a valid radius, and the tangential terms.
     */
    static final int OPCODE_WARP_RECTILINEAR_2 = 14;

    /** An opcode's flag: a reader that doesn't know it may skip it. */
    private static final int OPCODE_OPTIONAL = 1;

    /** An opcode's flag: it may be skipped for a preview, as this development is. */
    private static final int OPCODE_PREVIEW_SKIPPABLE = 2;

    /** A correction's kind, as the add-on reads it: the row and column interleave factors. */
    static final int CORRECT_INTERLEAVE = 1;

    /** A correction's kind: FixBadPixelsConstant's list, constant and Bayer phase. */
    @VisibleForTesting
    static final int CORRECT_BAD_CONSTANT = 2;

    /** A correction's kind: FixBadPixelsList's list, phase, counts, points and rectangles. */
    @VisibleForTesting
    static final int CORRECT_BAD_LIST = 3;

    /** A correction's kind: an OpcodeList2 MapPolynomial of the one plane, in its place. */
    static final int CORRECT_POLYNOMIAL = 4;

    /** A correction's kind: a GainMap, its area, pitch, map and gains. */
    @VisibleForTesting
    static final int CORRECT_GAIN_MAP = 5;

    /** A correction's kind: WarpRectilinear's three planes' coefficients and its centre. */
    @VisibleForTesting
    static final int CORRECT_WARP = 6;

    /** A correction's kind: FixVignetteRadial's five coefficients and its centre. */
    @VisibleForTesting
    static final int CORRECT_VIGNETTE = 7;

    /**
     * A correction's kind: WarpRectilinear2's three planes' coefficients and valid radii, its
     * centre, and whether its radial term is a reciprocal.
     */
    @VisibleForTesting
    static final int CORRECT_WARP_2 = 8;

    /** How many radial coefficients WarpRectilinear2 has for each plane: kr0 to kr14. */
    private static final int WARP_2_TERMS = 15;

    /** The most bad points and rectangles a FixBadPixelsList is followed for. */
    private static final int MAX_BAD_PIXELS = 1 << 20;

    /** The most entries a LinearizationTable can usefully have: one per 16-bit value. */
    private static final int MAX_TABLE = 65536;

    /** The smallest active area the add-on demosaics, which reflects two pixels at each edge. */
    private static final int MIN_ACTIVE = 4;

    /** A CFA raw's layout and recipe, as the add-on reads them. */
    static final class Recipe {
        /** Where the raw lies, how it is tiled, its CFA pattern and its linearization table. */
        @NonNull
        final int[] layout;

        /** The levels, white balance, polynomial, matrix and tone table. */
        @NonNull
        final float[] numbers;

        /**
         * The interleaving and opcodes the add-on corrects, as it reads them; or null for a raw
         * with none, which develops without.
         */
        @Nullable
        final float[] corrections;

        /** The profile's look, as the add-on renders it; or null for none. */
        @Nullable
        final float[] look;

        Recipe(@NonNull int[] layout, @NonNull float[] numbers, @Nullable float[] corrections,
                @Nullable float[] look) {
            this.layout = layout;
            this.numbers = numbers;
            this.corrections = corrections;
            this.look = look;
        }
    }

    private CfaRaws() {}

    /**
     * The layout and recipe that develop a JPEG XL CFA raw.
     *
     * @throws IOException if its tags cannot be read, or it needs something this doesn't do
     */
    @WorkerThread
    @NonNull
    static Recipe recipe(@NonNull FileChannel channel, @NonNull RawPreview.Found raw)
            throws IOException {
        return recipe(channel, raw, JpegXl.canCorrectCfaRaws(), JpegXl.canRenderLooks());
    }

    /**
     * The layout and recipe that develop a JPEG XL CFA raw, with corrections where the add-on
     * makes them, or as an add-on that doesn't would develop it; without a look.
     *
     * @throws IOException if its tags cannot be read, or it needs something this doesn't do
     */
    @VisibleForTesting
    @WorkerThread
    @NonNull
    static Recipe recipe(@NonNull FileChannel channel, @NonNull RawPreview.Found raw,
            boolean correct) throws IOException {
        return recipe(channel, raw, correct, false);
    }

    /**
     * The layout and recipe that develop a JPEG XL CFA raw, with corrections and the profile's
     * look where the add-on follows them.
     *
     * @throws IOException if its tags cannot be read, or it needs something this doesn't do
     */
    @VisibleForTesting
    @WorkerThread
    @NonNull
    static Recipe recipe(@NonNull FileChannel channel, @NonNull RawPreview.Found raw,
            boolean correct, boolean looks) throws IOException {
        if (!raw.cfaRaw) {
            throw new IOException("Not a CFA raw");
        }
        LinearRaws.Ifd[] ifds = LinearRaws.ifds(channel, raw.ifd);
        LinearRaws.Ifd image = ifds[1];
        int bits = bits(image);
        refuseWhatIsNotDeveloped(image, correct);
        int[] active = activeArea(image, raw);
        int[] planes = planes(image);
        double[] black = black(image);
        double white = single(image, TAG_WHITE_LEVEL, Math.pow(2, bits) - 1);
        double largestBlack = Math.max(Math.max(black[0], black[1]), Math.max(black[2], black[3]));
        if (!(white > largestBlack)) {
            throw new IOException("A white level at or below the black level");
        }
        double[] table = image.numbers(TAG_LINEARIZATION_TABLE);
        if (table != null && (table.length == 0 || table.length > MAX_TABLE)) {
            throw new IOException("A linearization table of " + table.length + " entries");
        }

        int[] layout = new int[LAYOUT_TABLE + (table == null ? 0 : table.length)];
        layout[LAYOUT_WIDTH] = raw.imageWidth;
        layout[LAYOUT_WIDTH + 1] = raw.imageHeight;
        layout[LAYOUT_TILE_WIDTH] = raw.pieceWidth;
        layout[LAYOUT_TILE_WIDTH + 1] = raw.pieceHeight;
        System.arraycopy(active, 0, layout, LAYOUT_ACTIVE, 4);
        layout[LAYOUT_CROP] = raw.top;
        layout[LAYOUT_CROP + 1] = raw.left;
        layout[LAYOUT_CROP + 2] = raw.top + raw.height;
        layout[LAYOUT_CROP + 3] = raw.left + raw.width;
        if (raw.top < active[0] || raw.left < active[1] || raw.top + raw.height > active[2]
                || raw.left + raw.width > active[3]) {
            throw new IOException("A crop outside the active area");
        }
        System.arraycopy(planes, 0, layout, LAYOUT_PLANES, 4);
        for (int i = 0; table != null && i < table.length; i++) {
            if (!(table[i] >= 0) || table[i] > 65535) {
                throw new IOException("A linearization table entry out of range");
            }
            layout[LAYOUT_TABLE + i] = (int) table[i];
        }

        float[] numbers = new float[RECIPE_TONE + LinearRaws.TONE_SIZE];
        double[] neutral = new double[3];
        double[] matrix = LinearRaws.colourMatrix(ifds[0], neutral);
        for (int site = 0; site < 4; site++) {
            numbers[RECIPE_BLACK + site] = (float) black[site];
            numbers[RECIPE_GAINS + site] = (float) (1 / neutral[planes[site]]);
        }
        numbers[RECIPE_SCALE] = (float) (1 / (white - largestBlack));
        float[] corrections = correct ? corrections(image, active) : null;
        if (corrections == null) {
            // OpcodeList2 applies to the linearized active area, of one plane.
            LinearRaws.polynomials(image, 1, active[3] - active[1], active[2] - active[0],
                    numbers, RECIPE_POLYNOMIAL);
        } else {
            // The corrections carry OpcodeList2's polynomials, each in its place.
            numbers[RECIPE_POLYNOMIAL + 1] = 1;
        }
        // The samples are white balanced already, so the matrix takes the balance back out.
        for (int row = 0; row < 3; row++) {
            for (int column = 0; column < 3; column++) {
                numbers[RECIPE_MATRIX + row * 3 + column] =
                        (float) (matrix[row * 3 + column] * neutral[column]);
            }
        }
        LinearRaws.toneTable(numbers, RECIPE_TONE);
        return new Recipe(layout, numbers, corrections,
                looks ? LinearRaws.look(ifds[0], true) : null);
    }

    /**
     * The corrections a raw needs, as the add-on reads them: its interleaving and the opcodes it
     * applies, each list's in its order; or null if it needs none beyond one polynomial over the
     * whole plane, which the recipe holds.
     *
     * @param active the ActiveArea's top, left, bottom and right
     * @throws IOException if an opcode that isn't applied may not be skipped, or one is damaged
     */
    @Nullable
    private static float[] corrections(@NonNull LinearRaws.Ifd image, @NonNull int[] active)
            throws IOException {
        List<Float> out = new ArrayList<>();
        boolean needed = false;
        double rowFactor = single(image, TAG_ROW_INTERLEAVE_FACTOR, 1);
        double columnFactor = single(image, TAG_COLUMN_INTERLEAVE_FACTOR, 1);
        if (!(rowFactor >= 1) || !(columnFactor >= 1) || rowFactor > 0xFFFF
                || columnFactor > 0xFFFF) {
            throw new IOException("An interleave factor of " + rowFactor + ", " + columnFactor);
        }
        if (rowFactor != 1 || columnFactor != 1) {
            add(out, CORRECT_INTERLEAVE, (float) rowFactor, (float) columnFactor);
            needed = true;
        }
        long width = active[3] - active[1];
        long height = active[2] - active[0];
        int polynomials = 0;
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
                    if ((list == 1 || list == 2) && id == OPCODE_FIX_BAD_PIXELS_CONSTANT) {
                        applied = badConstant(parameters, list, out);
                    } else if ((list == 1 || list == 2) && id == OPCODE_FIX_BAD_PIXELS_LIST) {
                        applied = badList(parameters, list, out);
                    } else if (list == 2 && id == OPCODE_MAP_POLYNOMIAL) {
                        applied = polynomial(parameters, width, height, out);
                        polynomials += applied ? 1 : 0;
                    } else if (list == 2 && id == OPCODE_GAIN_MAP) {
                        applied = gainMap(parameters, 1, out);
                    } else if (list == 3 && id == OPCODE_WARP_RECTILINEAR && !warped) {
                        applied = warped = warp(parameters, out);
                    } else if (list == 3 && id == OPCODE_WARP_RECTILINEAR_2 && !warped) {
                        applied = warped = warp2(parameters, out);
                    } else if (list == 3 && id == OPCODE_FIX_VIGNETTE_RADIAL) {
                        applied = vignette(parameters, out);
                    }
                    if (applied && id != OPCODE_MAP_POLYNOMIAL) {
                        needed = true;
                    }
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
        if (!needed && polynomials <= 1) {
            return null;
        }
        float[] corrections = new float[out.size()];
        for (int i = 0; i < corrections.length; i++) {
            corrections[i] = out.get(i);
        }
        return corrections;
    }

    /** Adds a record: its kind, how many numbers follow, and those numbers. */
    static void add(@NonNull List<Float> out, int kind, float... numbers) {
        out.add((float) kind);
        out.add((float) numbers.length);
        for (float number : numbers) {
            out.add(number);
        }
    }

    /** FixBadPixelsConstant: the constant and the Bayer phase. */
    private static boolean badConstant(@NonNull ByteBuffer p, int list,
            @NonNull List<Float> out) {
        if (p.remaining() != 8) {
            return false;
        }
        long constant = p.getInt() & 0xFFFFFFFFL;
        long phase = p.getInt() & 0xFFFFFFFFL;
        if (constant > 0xFFFF || phase > 3) {
            return false;
        }
        add(out, CORRECT_BAD_CONSTANT, list, constant, phase);
        return true;
    }

    /** FixBadPixelsList: the Bayer phase, then each point and rectangle. */
    private static boolean badList(@NonNull ByteBuffer p, int list, @NonNull List<Float> out) {
        if (p.remaining() < 12) {
            return false;
        }
        long phase = p.getInt() & 0xFFFFFFFFL;
        long points = p.getInt() & 0xFFFFFFFFL;
        long rectangles = p.getInt() & 0xFFFFFFFFL;
        if (phase > 3 || points + rectangles > MAX_BAD_PIXELS
                || p.remaining() != 8 * points + 16 * rectangles) {
            return false;
        }
        float[] numbers = new float[(int) (4 + 2 * points + 4 * rectangles)];
        numbers[0] = list;
        numbers[1] = phase;
        numbers[2] = points;
        numbers[3] = rectangles;
        for (int i = 4; i < numbers.length; i++) {
            numbers[i] = p.getInt();
        }
        add(out, CORRECT_BAD_LIST, numbers);
        return true;
    }

    /** A MapPolynomial of the one plane, over the whole active area a pixel at a time. */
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
        if (top != 0 || left != 0 || bottom < height || right < width || plane != 0
                || planes < 1 || rowPitch != 1 || columnPitch != 1
                || degree >= LinearRaws.POLYNOMIAL_TERMS
                || p.remaining() < 8 * (degree + 1)) {
            return false;
        }
        float[] terms = new float[LinearRaws.POLYNOMIAL_TERMS];
        for (int k = 0; k <= degree; k++) {
            terms[k] = (float) p.getDouble();
        }
        add(out, CORRECT_POLYNOMIAL, terms);
        return true;
    }

    /**
     * A GainMap: its area, in the active area's coordinates, its pitch, and the map. One on
     * other planes alone than the image has doesn't touch it, and is followed by doing nothing.
     *
     * @param imagePlanes the image's planes: a CFA raw's one, or a linear raw's three
     */
    static boolean gainMap(@NonNull ByteBuffer p, int imagePlanes, @NonNull List<Float> out) {
        if (p.remaining() < 76) {
            return false;
        }
        int top = p.getInt();
        int left = p.getInt();
        int bottom = p.getInt();
        int right = p.getInt();
        long plane = p.getInt() & 0xFFFFFFFFL;
        long planes = p.getInt() & 0xFFFFFFFFL;
        long rowPitch = p.getInt() & 0xFFFFFFFFL;
        long columnPitch = p.getInt() & 0xFFFFFFFFL;
        long pointsV = p.getInt() & 0xFFFFFFFFL;
        long pointsH = p.getInt() & 0xFFFFFFFFL;
        double spacingV = p.getDouble();
        double spacingH = p.getDouble();
        double originV = p.getDouble();
        double originH = p.getDouble();
        long mapPlanes = p.getInt() & 0xFFFFFFFFL;
        if (planes < 1 || rowPitch < 1 || columnPitch < 1 || pointsV < 1 || pointsH < 1
                || mapPlanes < 1 || !(spacingV > 0) || !(spacingH > 0)
                || pointsV * pointsH * mapPlanes > MAX_BAD_PIXELS
                || p.remaining() != 4 * pointsV * pointsH * mapPlanes) {
            return false;
        }
        if (plane >= imagePlanes) {
            return true;
        }
        float[] numbers = new float[(int) (15 + pointsV * pointsH * mapPlanes)];
        float[] head = {top, left, bottom, right, plane, planes, rowPitch, columnPitch, pointsV,
                pointsH, (float) spacingV, (float) spacingH, (float) originV, (float) originH,
                mapPlanes};
        System.arraycopy(head, 0, numbers, 0, head.length);
        for (int i = head.length; i < numbers.length; i++) {
            numbers[i] = p.getFloat();
        }
        add(out, CORRECT_GAIN_MAP, numbers);
        return true;
    }

    /** WarpRectilinear of one plane, as all three, or of three. */
    static boolean warp(@NonNull ByteBuffer p, @NonNull List<Float> out) {
        if (p.remaining() < 4) {
            return false;
        }
        long planes = p.getInt() & 0xFFFFFFFFL;
        if ((planes != 1 && planes != 3) || p.remaining() != 48 * planes + 16) {
            return false;
        }
        double[] coefficients = new double[(int) (6 * planes)];
        for (int i = 0; i < coefficients.length; i++) {
            coefficients[i] = p.getDouble();
        }
        double centreH = p.getDouble();
        double centreV = p.getDouble();
        if (!(centreH >= 0 && centreH <= 1 && centreV >= 0 && centreV <= 1)) {
            return false;
        }
        float[] numbers = new float[20];
        for (int plane = 0; plane < 3; plane++) {
            for (int k = 0; k < 6; k++) {
                numbers[plane * 6 + k] = (float) coefficients[(planes == 1 ? 0 : plane) * 6 + k];
            }
        }
        numbers[18] = (float) centreH;
        numbers[19] = (float) centreV;
        add(out, CORRECT_WARP, numbers);
        return true;
    }

    /**
     * WarpRectilinear2 of one plane, as all three, or of three: each plane's kr0 to kr14, kt0,
     * kt1 and the least and greatest radius its radial term holds to, then the centre and whether
     * the radial term is the polynomial's reciprocal.
     */
    static boolean warp2(@NonNull ByteBuffer p, @NonNull List<Float> out) {
        if (p.remaining() < 4) {
            return false;
        }
        long planes = p.getInt() & 0xFFFFFFFFL;
        int perPlane = WARP_2_TERMS + 4;
        if ((planes != 1 && planes != 3) || p.remaining() != 8 * perPlane * planes + 16 + 4) {
            return false;
        }
        double[] coefficients = new double[(int) (perPlane * planes)];
        for (int i = 0; i < coefficients.length; i++) {
            coefficients[i] = p.getDouble();
        }
        for (int plane = 0; plane < planes; plane++) {
            double least = coefficients[plane * perPlane + WARP_2_TERMS + 2];
            double greatest = coefficients[plane * perPlane + WARP_2_TERMS + 3];
            if (!(least >= 0 && least < greatest && greatest <= 1)) {
                return false;
            }
        }
        double centreH = p.getDouble();
        double centreV = p.getDouble();
        long reciprocal = p.getInt() & 0xFFFFFFFFL;
        if (!(centreH >= 0 && centreH <= 1 && centreV >= 0 && centreV <= 1)) {
            return false;
        }
        float[] numbers = new float[3 * perPlane + 3];
        for (int plane = 0; plane < 3; plane++) {
            for (int k = 0; k < perPlane; k++) {
                numbers[plane * perPlane + k] =
                        (float) coefficients[(planes == 1 ? 0 : plane) * perPlane + k];
            }
        }
        numbers[3 * perPlane] = (float) centreH;
        numbers[3 * perPlane + 1] = (float) centreV;
        numbers[3 * perPlane + 2] = reciprocal != 0 ? 1 : 0;
        add(out, CORRECT_WARP_2, numbers);
        return true;
    }

    /** FixVignetteRadial: k0 to k4 of its gain in r squared, then its centre. */
    static boolean vignette(@NonNull ByteBuffer p, @NonNull List<Float> out) {
        if (p.remaining() != 7 * 8) {
            return false;
        }
        float[] numbers = new float[7];
        for (int i = 0; i < numbers.length; i++) {
            numbers[i] = (float) p.getDouble();
        }
        if (!(numbers[5] >= 0 && numbers[5] <= 1 && numbers[6] >= 0 && numbers[6] <= 1)) {
            return false;
        }
        add(out, CORRECT_VIGNETTE, numbers);
        return true;
    }

    /** The bits each stored sample has, as integers of up to 16. */
    private static int bits(@NonNull LinearRaws.Ifd image) throws IOException {
        double[] format = image.numbers(TAG_SAMPLE_FORMAT);
        if (format != null && format.length > 0 && format[0] == SAMPLE_FORMAT_FLOAT) {
            throw new IOException("A CFA raw of floats isn't developed");
        }
        double[] bits = image.numbers(TAG_BITS_PER_SAMPLE);
        if (bits == null || bits.length != 1 || bits[0] < 1 || bits[0] > 16) {
            throw new IOException("A CFA raw of other than 1 to 16 bits isn't developed");
        }
        return (int) bits[0];
    }

    /**
     * Throws for the tags whose layout or maths the development doesn't follow: interleaving
     * too, unless the add-on corrects it.
     */
    private static void refuseWhatIsNotDeveloped(@NonNull LinearRaws.Ifd image, boolean correct)
            throws IOException {
        if (image.has(TAG_BLACK_LEVEL_DELTA_H) || image.has(TAG_BLACK_LEVEL_DELTA_V)) {
            throw new IOException("A black level varying by row or column isn't developed");
        }
        if (!correct && (single(image, TAG_ROW_INTERLEAVE_FACTOR, 1) != 1
                || single(image, TAG_COLUMN_INTERLEAVE_FACTOR, 1) != 1)) {
            throw new IOException("Interleaved rows or columns aren't developed");
        }
        if (single(image, TAG_CFA_LAYOUT, 1) != 1) {
            throw new IOException("Only a rectangular CFA is developed");
        }
        double[] scale = image.numbers(TAG_DEFAULT_SCALE);
        if (scale != null && (scale.length != 2 || scale[0] != 1 || scale[1] != 1)) {
            throw new IOException("A DefaultScale other than 1 isn't developed");
        }
    }

    /** The ActiveArea's top, left, bottom and right, or the whole image without one. */
    @NonNull
    private static int[] activeArea(@NonNull LinearRaws.Ifd image, @NonNull RawPreview.Found raw)
            throws IOException {
        double[] area = image.numbers(TAG_ACTIVE_AREA);
        if (area == null) {
            area = new double[] {0, 0, raw.imageHeight, raw.imageWidth};
        }
        if (area.length != 4 || !(area[0] >= 0) || !(area[1] >= 0)
                || area[2] > raw.imageHeight || area[3] > raw.imageWidth
                || area[2] - area[0] < MIN_ACTIVE || area[3] - area[1] < MIN_ACTIVE) {
            throw new IOException("An active area that can't be demosaiced");
        }
        return new int[] {(int) area[0], (int) area[1], (int) area[2], (int) area[3]};
    }

    /**
     * The camera's plane at each site of the 2x2 pattern, row by row from the active area's top
     * left, as the DNG SDK places the pattern: a Bayer pattern, green on one diagonal.
     */
    @NonNull
    private static int[] planes(@NonNull LinearRaws.Ifd image) throws IOException {
        double[] dimensions = image.numbers(TAG_CFA_REPEAT_PATTERN_DIM);
        byte[] pattern = image.bytes(TAG_CFA_PATTERN);
        if (dimensions == null || dimensions.length != 2 || dimensions[0] != 2
                || dimensions[1] != 2 || pattern == null || pattern.length != 4) {
            throw new IOException("Only a 2x2 CFA pattern is developed");
        }
        byte[] colours = image.bytes(TAG_CFA_PLANE_COLOR);
        if (colours == null) {
            // Red, green and blue, as the DNG specification has it by default.
            colours = new byte[] {0, 1, 2};
        }
        if (colours.length != 3) {
            throw new IOException("A CFA of other than three colours");
        }
        int[] planes = new int[4];
        for (int site = 0; site < 4; site++) {
            planes[site] = -1;
            for (int plane = 0; plane < 3; plane++) {
                if (colours[plane] == pattern[site]) {
                    planes[site] = plane;
                }
            }
        }
        if (!isBayer(planes)) {
            throw new IOException("Only a Bayer pattern is developed");
        }
        return planes;
    }

    /**
     * Whether a 2x2 pattern of planes is Bayer's, as the add-on demosaics: the second plane on
     * one diagonal, the other two once each on the other.
     */
    @VisibleForTesting
    static boolean isBayer(@NonNull int[] planes) {
        for (int plane : planes) {
            if (plane < 0 || plane > 2) {
                return false;
            }
        }
        if (planes[0] == GREEN && planes[3] == GREEN) {
            return planes[1] != GREEN && planes[2] != GREEN && planes[1] != planes[2];
        }
        return planes[1] == GREEN && planes[2] == GREEN && planes[0] != GREEN
                && planes[3] != GREEN && planes[0] != planes[3];
    }

    /**
     * The black level at each site of the 2x2 pattern, row by row from the active area's top
     * left, from a BlackLevel repeating every one or two rows and columns.
     */
    @NonNull
    private static double[] black(@NonNull LinearRaws.Ifd image) throws IOException {
        double[] repeat = image.numbers(TAG_BLACK_LEVEL_REPEAT_DIM);
        int rows = 1;
        int columns = 1;
        if (repeat != null) {
            if (repeat.length != 2 || (repeat[0] != 1 && repeat[0] != 2)
                    || (repeat[1] != 1 && repeat[1] != 2)) {
                throw new IOException("A black level repeating other than every 1 or 2");
            }
            rows = (int) repeat[0];
            columns = (int) repeat[1];
        }
        double[] levels = image.numbers(TAG_BLACK_LEVEL);
        if (levels == null) {
            levels = new double[rows * columns];
        }
        if (levels.length != rows * columns) {
            throw new IOException("A black level of " + levels.length + " values");
        }
        double[] black = new double[4];
        for (int site = 0; site < 4; site++) {
            black[site] = levels[(site / 2 % rows) * columns + site % 2 % columns];
        }
        return black;
    }

    /** A tag's one value, or a default without it. */
    private static double single(@NonNull LinearRaws.Ifd image, int tag, double otherwise)
            throws IOException {
        double[] values = image.numbers(tag);
        if (values == null) {
            return otherwise;
        }
        if (values.length != 1) {
            throw new IOException("Tag " + tag + " of " + values.length + " values");
        }
        return values[0];
    }
}
