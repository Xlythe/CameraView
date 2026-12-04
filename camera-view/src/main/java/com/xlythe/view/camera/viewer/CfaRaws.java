package com.xlythe.view.camera.viewer;

import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.IOException;
import java.nio.channels.FileChannel;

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
 * <p>A raw the development can't follow gives way to the file's other images: a pattern other
 * than Bayer's 2x2, interleaved rows or columns, floating-point samples, a black level varying by
 * row or column, a DefaultScale other than 1, or an opcode that may not be skipped.</p>
 */
final class CfaRaws {
    /** Where a layout's image width is; its height follows. */
    @VisibleForTesting
    static final int LAYOUT_WIDTH = 0;

    /** Where a layout's tile width is, or the width for strips; the tile height follows. */
    @VisibleForTesting
    static final int LAYOUT_TILE_WIDTH = 2;

    /** Where a layout's ActiveArea starts: top, left, bottom and right, in the image. */
    @VisibleForTesting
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
    @VisibleForTesting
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

        Recipe(@NonNull int[] layout, @NonNull float[] numbers) {
            this.layout = layout;
            this.numbers = numbers;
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
        if (!raw.cfaRaw) {
            throw new IOException("Not a CFA raw");
        }
        LinearRaws.Ifd[] ifds = LinearRaws.ifds(channel, raw.ifd);
        LinearRaws.Ifd image = ifds[1];
        int bits = bits(image);
        refuseWhatIsNotDeveloped(image);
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
        // OpcodeList2 applies to the linearized active area, of one plane.
        LinearRaws.polynomials(image, 1, active[3] - active[1], active[2] - active[0], numbers,
                RECIPE_POLYNOMIAL);
        // The samples are white balanced already, so the matrix takes the balance back out.
        for (int row = 0; row < 3; row++) {
            for (int column = 0; column < 3; column++) {
                numbers[RECIPE_MATRIX + row * 3 + column] =
                        (float) (matrix[row * 3 + column] * neutral[column]);
            }
        }
        LinearRaws.toneTable(numbers, RECIPE_TONE);
        return new Recipe(layout, numbers);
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

    /** Throws for the tags whose layout or maths the development doesn't follow. */
    private static void refuseWhatIsNotDeveloped(@NonNull LinearRaws.Ifd image)
            throws IOException {
        if (image.has(TAG_BLACK_LEVEL_DELTA_H) || image.has(TAG_BLACK_LEVEL_DELTA_V)) {
            throw new IOException("A black level varying by row or column isn't developed");
        }
        if (single(image, TAG_ROW_INTERLEAVE_FACTOR, 1) != 1
                || single(image, TAG_COLUMN_INTERLEAVE_FACTOR, 1) != 1) {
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
