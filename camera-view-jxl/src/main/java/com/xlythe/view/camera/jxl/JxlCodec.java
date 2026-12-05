package com.xlythe.view.camera.jxl;

import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.os.Build;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.List;

/**
 * Decodes JPEG XL with libjxl, for CameraView's viewers and editor.
 *
 * <p>The library finds this class on the classpath and calls it by reflection, as it does
 * CameraX. An app that leaves the add-on out builds and runs as before, and one that includes it
 * needs nothing more.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public final class JxlCodec {
    private static final String TAG = "JxlCodec";

    /** What {@link #getInfo} says of a picture, in its third value. */
    @IntDef(flag = true, value = {FLAG_ALPHA, FLAG_PQ, FLAG_HLG, FLAG_HIGH_PRECISION,
            FLAG_WIDE_GAMUT, FLAG_ANIMATED})
    @Retention(RetentionPolicy.SOURCE)
    @interface Flags {}

    /** It has an alpha channel. */
    public static final int FLAG_ALPHA = 1;
    /** It is HDR, with the perceptual quantizer's transfer. */
    public static final int FLAG_PQ = 1 << 1;
    /** It is HDR, with hybrid log-gamma's transfer. */
    public static final int FLAG_HLG = 1 << 2;
    /** It has more than 8 bits a channel. */
    public static final int FLAG_HIGH_PRECISION = 1 << 3;
    /** Its colours reach beyond sRGB, or an ICC profile alone describes them. */
    public static final int FLAG_WIDE_GAMUT = 1 << 4;
    /** It is an animation, of which the first frame is decoded. */
    public static final int FLAG_ANIMATED = 1 << 5;

    /** How the pixels are written, as the native code names them. */
    @IntDef({TARGET_SRGB_8, TARGET_DISPLAY_P3_8, TARGET_LINEAR_F16, TARGET_PQ_1010102,
            TARGET_HLG_1010102})
    @Retention(RetentionPolicy.SOURCE)
    @interface Target {}

    /** ARGB_8888 in sRGB, tone mapped if the picture is HDR. */
    @VisibleForTesting
    static final int TARGET_SRGB_8 = 0;
    /** ARGB_8888 in Display P3, tone mapped if the picture is HDR. */
    @VisibleForTesting
    static final int TARGET_DISPLAY_P3_8 = 1;
    /** RGBA_F16 in linear extended sRGB, which holds any gamut and any brightness. */
    @VisibleForTesting
    static final int TARGET_LINEAR_F16 = 2;
    /** RGBA_1010102 in BT.2020 with the PQ transfer. */
    @VisibleForTesting
    static final int TARGET_PQ_1010102 = 3;
    /** RGBA_1010102 in BT.2020 with the HLG transfer. */
    @VisibleForTesting
    static final int TARGET_HLG_1010102 = 4;

    /** The most a metadata box may hold once decompressed, so a damaged one cannot run away. */
    private static final int MAX_BOX_BYTES = 16 * 1024 * 1024;

    /** The most pixels a bitmap is made with: 4 GB of RGBA_F16 is beyond any device. */
    private static final long MAX_PIXELS = 1L << 28;

    /**
     * Where a development recipe's per-plane scales start: three numbers that, with the offsets,
     * map a decoded sample (1 at the codestream's largest value) to 0 at the black level and 1 at
     * the white level.
     */
    private static final int RECIPE_SCALE = 0;

    /** Where a recipe's three per-plane offsets start. */
    private static final int RECIPE_OFFSET = 3;

    /**
     * Where a recipe's polynomials start: one per plane, as OpcodeList2's MapPolynomial gives
     * them, of {@code POLYNOMIAL_TERMS} coefficients each, the constant first.
     */
    private static final int RECIPE_POLYNOMIALS = 6;

    /** How many coefficients each polynomial has: MapPolynomial's highest degree is 8. */
    private static final int POLYNOMIAL_TERMS = 9;

    /** Where a recipe's 3x3 matrix from the camera's colours to linear sRGB starts, by rows. */
    private static final int RECIPE_MATRIX = RECIPE_POLYNOMIALS + 3 * POLYNOMIAL_TERMS;

    /**
     * Where a recipe's tone table starts. It fills the rest of the recipe: evenly spaced values
     * from linear 0 to 1, each the tone curve's output in sRGB's encoding.
     */
    private static final int RECIPE_TONE = RECIPE_MATRIX + 9;

    /**
     * Where a CFA layout's crop starts: the part of the image shown, as top, left, bottom and
     * right, after its width, height, tile width and height, and the ActiveArea's four sides.
     */
    private static final int LAYOUT_CROP = 8;

    /**
     * Where a CFA layout's linearization table starts, as long as it is, after the colour plane
     * at each of the 2x2 pattern's four sites.
     */
    private static final int LAYOUT_TABLE = 16;

    /** How long a corrected linear raw's layout is: a CFA layout up to the part shown. */
    private static final int LINEAR_LAYOUT_SIZE = 12;

    /**
     * Where a CFA recipe's tone table starts: after four black levels, a scale, four white
     * balance gains, one polynomial and the matrix.
     */
    private static final int CFA_RECIPE_TONE = 9 + POLYNOMIAL_TERMS + 9;

    /** Whether the native library loaded, or null before it is first asked for. */
    @Nullable
    private static Boolean sLoaded;

    private JxlCodec() {}

    /** Whether the native library is here and loads on this device. */
    @AnyThread
    public static synchronized boolean isAvailable() {
        if (sLoaded == null) {
            try {
                System.loadLibrary("cameraview_jxl");
                sLoaded = true;
            } catch (UnsatisfiedLinkError | SecurityException e) {
                Log.w(TAG, "The JPEG XL decoder does not load here", e);
                sLoaded = false;
            }
        }
        return sLoaded;
    }

    /**
     * What a picture is, from its headers alone.
     *
     * @return its width and height, upright, and its {@link Flags}; or null if libjxl cannot
     *     read it
     */
    @WorkerThread
    @Nullable
    public static int[] getInfo(@NonNull byte[] file) {
        return isAvailable() ? nativeInfo(file) : null;
    }

    /**
     * Decodes a picture, upright, with its colour profile applied, at a fraction of its size.
     *
     * @param sampleSize how many pixels across and down each decoded one stands for: every
     *     sampleSize-th pixel of every sampleSize-th row is kept
     * @param hdr whether an HDR picture may stay HDR. From Android 14 a PQ or HLG picture is then
     *     RGBA_1010102 in its BT.2020 colour space, and from Android 8 one of more than 8 bits a
     *     channel is RGBA_F16 in linear extended sRGB. Otherwise it is tone mapped into an
     *     ARGB_8888 bitmap: Display P3 for a wide gamut from Android 8, and sRGB before then
     * @return the picture, or null if it cannot be decoded
     */
    @WorkerThread
    @Nullable
    public static Bitmap decode(@NonNull byte[] file, int sampleSize, boolean hdr) {
        int[] info = getInfo(file);
        if (info == null || sampleSize < 1) {
            return null;
        }
        int width = (info[0] + sampleSize - 1) / sampleSize;
        int height = (info[1] + sampleSize - 1) / sampleSize;
        if ((long) width * height > MAX_PIXELS) {
            return null;
        }
        int target = target(info[2], hdr, Build.VERSION.SDK_INT);
        Bitmap bitmap = createBitmap(width, height, target, (info[2] & FLAG_ALPHA) != 0);
        if (!nativeDecode(file, bitmap, target, sampleSize)) {
            bitmap.recycle();
            return null;
        }
        return bitmap;
    }

    /**
     * Develops one strip or tile of a DNG's JPEG XL linear raw into an sRGB picture.
     *
     * <p>Its samples are decoded as they were stored, without colour management, since a raw's
     * codestream labels camera data with a colour space it is not in. Each pixel's planes then go
     * through the black and white levels and the polynomials, the three together through the
     * matrix, and each colour through the tone table.</p>
     *
     * @param tile one strip or tile: a JPEG XL codestream of three colour channels
     * @param recipe the numbers to develop it with: per-plane scales and offsets, three
     *     polynomials, a matrix and a tone table, in that order
     * @param sampleSize how many pixels across and down each developed one stands for: above 1,
     *     each is the mean of its block's linear values
     * @return the developed picture in ARGB_8888, or null if it cannot be developed
     */
    @WorkerThread
    @Nullable
    public static Bitmap developLinearRaw(@NonNull byte[] tile, @NonNull float[] recipe,
            int sampleSize) {
        int[] info = getInfo(tile);
        if (info == null || sampleSize < 1 || recipe.length < RECIPE_TONE + 2) {
            return null;
        }
        int width = (info[0] + sampleSize - 1) / sampleSize;
        int height = (info[1] + sampleSize - 1) / sampleSize;
        if ((long) width * height > MAX_PIXELS) {
            return null;
        }
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        if (!nativeDevelopLinear(tile, recipe, null, bitmap, sampleSize)) {
            bitmap.recycle();
            return null;
        }
        return bitmap;
    }

    /**
     * Develops one strip or tile of a DNG's JPEG XL linear raw as
     * {@link #developLinearRaw(byte[], float[], int)} does, its samples first through the raw's
     * LinearizationTable.
     *
     * @param linearization the largest integer the codestream stores, which its samples are
     *     decoded as a fraction of, then the table: each stored integer's linear value. The
     *     recipe's scales and offsets map those values
     * @return the developed picture in ARGB_8888, or null if it cannot be developed
     */
    @WorkerThread
    @Nullable
    public static Bitmap developLinearRaw(@NonNull byte[] tile, @NonNull float[] recipe,
            @NonNull float[] linearization, int sampleSize) {
        int[] info = getInfo(tile);
        if (info == null || sampleSize < 1 || recipe.length < RECIPE_TONE + 2
                || linearization.length < 2) {
            return null;
        }
        int width = (info[0] + sampleSize - 1) / sampleSize;
        int height = (info[1] + sampleSize - 1) / sampleSize;
        if ((long) width * height > MAX_PIXELS) {
            return null;
        }
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        if (!nativeDevelopLinear(tile, recipe, linearization, bitmap, sampleSize)) {
            bitmap.recycle();
            return null;
        }
        return bitmap;
    }

    /**
     * Develops a DNG's JPEG XL CFA raw, a Bayer mosaic, into an sRGB picture of the part its
     * layout shows: the raw's crop, or any region of it.
     *
     * <p>Each tile is decoded as the integers it stores. Each sample goes through its CFA site's
     * linearization table, black and white levels, polynomial and white balance gain; then
     * Malvar-He-Cutler demosaicing, which reads across tile edges and past the part shown; then
     * the matrix and the tone table. A row of tiles is decoded at a time, only the tiles under
     * the part shown and the two pixels around it, and only the rows demosaicing still needs are
     * held. So a region develops exactly as it does in the whole.</p>
     *
     * @param tiles each strip or tile, left to right and then top to bottom: a JPEG XL
     *     codestream of one channel. Only those under the part shown are asked for, each once,
     *     when its row is reached
     * @param layout the image's width and height, its tiles' width and height, the ActiveArea,
     *     the part shown, the colour plane at each site of the 2x2 pattern, and the linearization
     *     table, in that order
     * @param recipe the black level at each site, a scale, the white balance gain at each site,
     *     a polynomial, a matrix and a tone table, in that order
     * @param sampleSize how many pixels across and down each developed one stands for, counted
     *     from the shown part's top left. Above 1, each is the mean of each colour's samples in
     *     its block, not demosaiced
     * @return the developed picture in ARGB_8888, or null if it cannot be developed
     * @throws OutOfMemoryError if there is not the memory to develop it
     */
    @WorkerThread
    @Nullable
    public static Bitmap developCfaRaw(@NonNull List<byte[]> tiles, @NonNull int[] layout,
            @NonNull float[] recipe, int sampleSize) {
        if (!isAvailable() || sampleSize < 1 || layout.length < LAYOUT_TABLE
                || recipe.length < CFA_RECIPE_TONE + 2) {
            return null;
        }
        long shownHeight = (long) layout[LAYOUT_CROP + 2] - layout[LAYOUT_CROP];
        long shownWidth = (long) layout[LAYOUT_CROP + 3] - layout[LAYOUT_CROP + 1];
        if (shownWidth <= 0 || shownHeight <= 0) {
            return null;
        }
        long width = (shownWidth + sampleSize - 1) / sampleSize;
        long height = (shownHeight + sampleSize - 1) / sampleSize;
        if (width * height > MAX_PIXELS) {
            return null;
        }
        Bitmap bitmap = Bitmap.createBitmap((int) width, (int) height, Bitmap.Config.ARGB_8888);
        boolean developed = false;
        try {
            developed = nativeDevelopCfa(tiles, layout, recipe, bitmap, sampleSize);
        } finally {
            if (!developed) {
                bitmap.recycle();
            }
        }
        return developed ? bitmap : null;
    }

    /**
     * Develops a DNG's JPEG XL CFA raw as {@link #developCfaRaw(List, int[], float[], int)}
     * does, with corrections: its stored rows and columns interleaved, and the opcodes the DNG
     * specification applies to its stored samples, to its linear ones and after demosaicing.
     *
     * <p>Everything under the part shown is gathered at once, with the margins the corrections
     * read around it, rather than a row of tiles at a time, so a large part takes more memory:
     * the caller develops one a piece at a time. A piece develops exactly as it does in the
     * whole.</p>
     *
     * @param corrections records, each its kind, how many numbers follow, and those numbers:
     *     <ul>
     *       <li>1, interleaving: the row and column factors, over the whole stored image;</li>
     *       <li>2, FixBadPixelsConstant: its list (1 or 2), the constant and the Bayer
     *           phase;</li>
     *       <li>3, FixBadPixelsList: its list, the Bayer phase, the number of points and of
     *           rectangles, then each point's row and column and each rectangle's top, left,
     *           bottom and right, in the list's coordinates;</li>
     *       <li>4, MapPolynomial: OpcodeList2's, of the one plane, nine coefficients the constant
     *           first; for a linear raw, its first plane and number of planes before them;</li>
     *       <li>5, GainMap: its top, left, bottom and right, plane, planes, row and column
     *           pitch, points down and across, spacing down and across, origin down and across
     *           and map planes, then the gains;</li>
     *       <li>6, WarpRectilinear: each of three planes' kr0 to kr3, kt0 and kt1, then the
     *           optical centre across and down;</li>
     *       <li>7, FixVignetteRadial: k0 to k4, then the optical centre across and down;</li>
     *       <li>8, WarpRectilinear2: each of three planes' kr0 to kr14, kt0, kt1 and its least
     *           and greatest valid radius, then the optical centre across and down, then 1 if
     *           the radial term is the polynomial's reciprocal or 0.</li>
     *     </ul>
     *     OpcodeList2's records are in its order, and the recipe's polynomial is the identity.
     *     So are OpcodeList3's, of which there is at most one warp.
     * @return the developed picture in ARGB_8888, or null if it cannot be developed
     * @throws OutOfMemoryError if there is not the memory to develop it
     */
    @WorkerThread
    @Nullable
    public static Bitmap developCfaRaw(@NonNull List<byte[]> tiles, @NonNull int[] layout,
            @NonNull float[] recipe, @NonNull float[] corrections, int sampleSize) {
        if (!isAvailable() || sampleSize < 1 || layout.length < LAYOUT_TABLE
                || recipe.length < CFA_RECIPE_TONE + 2) {
            return null;
        }
        long shownHeight = (long) layout[LAYOUT_CROP + 2] - layout[LAYOUT_CROP];
        long shownWidth = (long) layout[LAYOUT_CROP + 3] - layout[LAYOUT_CROP + 1];
        if (shownWidth <= 0 || shownHeight <= 0) {
            return null;
        }
        long width = (shownWidth + sampleSize - 1) / sampleSize;
        long height = (shownHeight + sampleSize - 1) / sampleSize;
        if (width * height > MAX_PIXELS) {
            return null;
        }
        Bitmap bitmap = Bitmap.createBitmap((int) width, (int) height, Bitmap.Config.ARGB_8888);
        boolean developed = false;
        try {
            developed = nativeDevelopCorrectedCfa(tiles, layout, recipe, corrections, bitmap,
                    sampleSize);
        } finally {
            if (!developed) {
                bitmap.recycle();
            }
        }
        return developed ? bitmap : null;
    }

    /**
     * Develops a DNG's JPEG XL linear raw into an sRGB picture of the part its layout shows, with
     * corrections: its stored rows and columns interleaved, and the opcodes the DNG
     * specification applies to its linear samples and to the image they make.
     *
     * <p>Everything under the part shown is gathered at once, as for a corrected CFA raw: the
     * stored tiles under it, each sample through the LinearizationTable, the levels and the
     * recipe's polynomials, then OpcodeList2 in its order; each pixel, or above a sample size of
     * 1 the mean of its block counted from the shown part's top left, through OpcodeList3; then
     * the matrix and the tone table. The caller develops a large part a piece at a time. A piece
     * develops exactly as it does in the whole.</p>
     *
     * @param tiles each strip or tile, left to right and then top to bottom: a JPEG XL
     *     codestream of three colour channels. Only those under the part shown are asked for
     * @param layout the image's width and height, its tiles' width and height, the ActiveArea
     *     and the part shown, as {@link #developCfaRaw(List, int[], float[], int)} has them, and
     *     nothing more
     * @param recipe as {@link #developLinearRaw(byte[], float[], int)} has it, its polynomials
     *     the identity where the corrections carry OpcodeList2's
     * @param linearization the largest integer the codestream stores and then the table, as
     *     {@link #developLinearRaw(byte[], float[], float[], int)} has it, or null for none
     * @param corrections records, as {@link #developCfaRaw(List, int[], float[], float[], int)}
     *     has them, but for the bad pixels, which a Bayer CFA alone has. A GainMap applies to
     *     each of its planes, each from the map's plane of that number or its last
     * @return the developed picture in ARGB_8888, or null if it cannot be developed
     * @throws OutOfMemoryError if there is not the memory to develop it
     */
    @WorkerThread
    @Nullable
    public static Bitmap developLinearRaw(@NonNull List<byte[]> tiles, @NonNull int[] layout,
            @NonNull float[] recipe, @Nullable float[] linearization,
            @NonNull float[] corrections, int sampleSize) {
        if (!isAvailable() || sampleSize < 1 || layout.length != LINEAR_LAYOUT_SIZE
                || recipe.length < RECIPE_TONE + 2
                || (linearization != null && linearization.length < 2)) {
            return null;
        }
        long shownHeight = (long) layout[LAYOUT_CROP + 2] - layout[LAYOUT_CROP];
        long shownWidth = (long) layout[LAYOUT_CROP + 3] - layout[LAYOUT_CROP + 1];
        if (shownWidth <= 0 || shownHeight <= 0) {
            return null;
        }
        long width = (shownWidth + sampleSize - 1) / sampleSize;
        long height = (shownHeight + sampleSize - 1) / sampleSize;
        if (width * height > MAX_PIXELS) {
            return null;
        }
        Bitmap bitmap = Bitmap.createBitmap((int) width, (int) height, Bitmap.Config.ARGB_8888);
        boolean developed = false;
        try {
            developed = nativeDevelopCorrectedLinear(tiles, layout, recipe, linearization,
                    corrections, bitmap, sampleSize);
        } finally {
            if (!developed) {
                bitmap.recycle();
            }
        }
        return developed ? bitmap : null;
    }

    /**
     * Develops a DNG's JPEG XL CFA raw as {@link #developCfaRaw(List, int[], float[], float[],
     * int)} does, its pixels rendered with the camera profile's look in place of the recipe's
     * matrix and tone table.
     *
     * <p>As the DNG SDK's dng_render: each white-balanced value held at the look's white, then
     * the look's matrix to linear ProPhoto RGB, held to 0..1; the hue and saturation map; the
     * exposure ramp; the look table; the tone table on each pixel's largest and smallest value,
     * its middle one placed between them as it lay; the matrix to linear sRGB, held to 0..1; and
     * the table of sRGB's encoding.</p>
     *
     * @param corrections as that method has them, or none for a raw without, which develops a
     *     row of tiles at a time as {@link #developCfaRaw(List, int[], float[], int)} does
     * @param look the camera white; the matrix from the camera's values to linear ProPhoto RGB
     *     and from that to linear sRGB, by rows; the exposure ramp's black, slope, rounding radius
     *     and the rounding quadratic's scale; the hue and saturation map's hue, saturation and
     *     value steps (no hue steps for none) and 1 if its values are sRGB-encoded, and the same
     *     for the look table; the tone table, the table of sRGB's encoding and that of its
     *     decoding, 4097 entries each from 0 to 1; then the hue and saturation map's entries and
     *     the look table's, value step by hue step by saturation step, each a hue shift in
     *     degrees, a saturation scale and a value scale
     * @return the developed picture in ARGB_8888, or null if it cannot be developed
     * @throws OutOfMemoryError if there is not the memory to develop it
     */
    @WorkerThread
    @Nullable
    public static Bitmap developCfaRaw(@NonNull List<byte[]> tiles, @NonNull int[] layout,
            @NonNull float[] recipe, @NonNull float[] corrections, @NonNull float[] look,
            int sampleSize) {
        if (!isAvailable() || sampleSize < 1 || layout.length < LAYOUT_TABLE
                || recipe.length < CFA_RECIPE_TONE + 2) {
            return null;
        }
        long shownHeight = (long) layout[LAYOUT_CROP + 2] - layout[LAYOUT_CROP];
        long shownWidth = (long) layout[LAYOUT_CROP + 3] - layout[LAYOUT_CROP + 1];
        if (shownWidth <= 0 || shownHeight <= 0) {
            return null;
        }
        long width = (shownWidth + sampleSize - 1) / sampleSize;
        long height = (shownHeight + sampleSize - 1) / sampleSize;
        if (width * height > MAX_PIXELS) {
            return null;
        }
        Bitmap bitmap = Bitmap.createBitmap((int) width, (int) height, Bitmap.Config.ARGB_8888);
        boolean developed = false;
        try {
            developed = nativeDevelopLookCfa(tiles, layout, recipe, corrections, look, bitmap,
                    sampleSize);
        } finally {
            if (!developed) {
                bitmap.recycle();
            }
        }
        return developed ? bitmap : null;
    }

    /**
     * Develops a DNG's JPEG XL linear raw as {@link #developLinearRaw(List, int[], float[],
     * float[], float[], int)} does, its pixels rendered with the camera profile's look as
     * {@link #developCfaRaw(List, int[], float[], float[], float[], int)} renders them, from
     * camera values not white balanced.
     *
     * @param corrections as that method has them, or none for a raw without
     * @param look as that method has it
     * @return the developed picture in ARGB_8888, or null if it cannot be developed
     * @throws OutOfMemoryError if there is not the memory to develop it
     */
    @WorkerThread
    @Nullable
    public static Bitmap developLinearRaw(@NonNull List<byte[]> tiles, @NonNull int[] layout,
            @NonNull float[] recipe, @Nullable float[] linearization,
            @NonNull float[] corrections, @NonNull float[] look, int sampleSize) {
        if (!isAvailable() || sampleSize < 1 || layout.length != LINEAR_LAYOUT_SIZE
                || recipe.length < RECIPE_TONE + 2
                || (linearization != null && linearization.length < 2)) {
            return null;
        }
        long shownHeight = (long) layout[LAYOUT_CROP + 2] - layout[LAYOUT_CROP];
        long shownWidth = (long) layout[LAYOUT_CROP + 3] - layout[LAYOUT_CROP + 1];
        if (shownWidth <= 0 || shownHeight <= 0) {
            return null;
        }
        long width = (shownWidth + sampleSize - 1) / sampleSize;
        long height = (shownHeight + sampleSize - 1) / sampleSize;
        if (width * height > MAX_PIXELS) {
            return null;
        }
        Bitmap bitmap = Bitmap.createBitmap((int) width, (int) height, Bitmap.Config.ARGB_8888);
        boolean developed = false;
        try {
            developed = nativeDevelopLookLinear(tiles, layout, recipe, linearization,
                    corrections, look, bitmap, sampleSize);
        } finally {
            if (!developed) {
                bitmap.recycle();
            }
        }
        return developed ? bitmap : null;
    }

    /**
     * The samples of one strip or tile of a linear raw, decoded as {@link #developLinearRaw}
     * decodes them, for the device tests to check its development against a reference.
     *
     * @return three floats a pixel, row by row, or null if it cannot be decoded
     */
    @VisibleForTesting
    @WorkerThread
    @Nullable
    static float[] decodeLinearSamples(@NonNull byte[] tile) {
        return isAvailable() ? nativeDecodeLinear(tile) : null;
    }

    /**
     * Decompresses a Brotli stream, as a JPEG XL brob box holds the box it stands for.
     *
     * @return the contents, or null if they are not Brotli or would be too large
     */
    @WorkerThread
    @Nullable
    public static byte[] decompress(@NonNull byte[] brotli) {
        return isAvailable() ? nativeDecompress(brotli, MAX_BOX_BYTES) : null;
    }

    /** How a picture with these flags is written on a release, as {@link #decode} says. */
    @VisibleForTesting
    @Target
    static int target(@Flags int flags, boolean hdr, int sdk) {
        boolean hdrTransfer = (flags & (FLAG_PQ | FLAG_HLG)) != 0;
        if (hdr && sdk >= 34 && hdrTransfer) {
            return (flags & FLAG_PQ) != 0 ? TARGET_PQ_1010102 : TARGET_HLG_1010102;
        }
        if (hdr && sdk >= 26 && !hdrTransfer && (flags & FLAG_HIGH_PRECISION) != 0) {
            return TARGET_LINEAR_F16;
        }
        if (sdk >= 26 && (flags & FLAG_WIDE_GAMUT) != 0) {
            return TARGET_DISPLAY_P3_8;
        }
        return TARGET_SRGB_8;
    }

    /** A bitmap for a target, in its config and colour space. */
    @NonNull
    private static Bitmap createBitmap(int width, int height, @Target int target,
            boolean alpha) {
        if (Build.VERSION.SDK_INT >= 34
                && (target == TARGET_PQ_1010102 || target == TARGET_HLG_1010102)) {
            return Bitmap.createBitmap(width, height, Bitmap.Config.RGBA_1010102, alpha,
                    ColorSpace.get(target == TARGET_PQ_1010102 ? ColorSpace.Named.BT2020_PQ
                            : ColorSpace.Named.BT2020_HLG));
        }
        if (Build.VERSION.SDK_INT >= 26 && target == TARGET_LINEAR_F16) {
            return Bitmap.createBitmap(width, height, Bitmap.Config.RGBA_F16, alpha,
                    ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB));
        }
        if (Build.VERSION.SDK_INT >= 26 && target == TARGET_DISPLAY_P3_8) {
            return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888, alpha,
                    ColorSpace.get(ColorSpace.Named.DISPLAY_P3));
        }
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bitmap.setHasAlpha(alpha);
        return bitmap;
    }

    @Nullable
    private static native int[] nativeInfo(@NonNull byte[] file);

    private static native boolean nativeDecode(@NonNull byte[] file, @NonNull Bitmap bitmap,
            @Target int target, int sampleSize);

    private static native boolean nativeDevelopLinear(@NonNull byte[] tile,
            @NonNull float[] recipe, @Nullable float[] linearization, @NonNull Bitmap bitmap,
            int sampleSize);

    @Nullable
    private static native float[] nativeDecodeLinear(@NonNull byte[] tile);

    private static native boolean nativeDevelopCfa(@NonNull List<byte[]> tiles,
            @NonNull int[] layout, @NonNull float[] recipe, @NonNull Bitmap bitmap,
            int sampleSize);

    private static native boolean nativeDevelopCorrectedCfa(@NonNull List<byte[]> tiles,
            @NonNull int[] layout, @NonNull float[] recipe, @NonNull float[] corrections,
            @NonNull Bitmap bitmap, int sampleSize);

    private static native boolean nativeDevelopCorrectedLinear(@NonNull List<byte[]> tiles,
            @NonNull int[] layout, @NonNull float[] recipe, @Nullable float[] linearization,
            @NonNull float[] corrections, @NonNull Bitmap bitmap, int sampleSize);

    private static native boolean nativeDevelopLookCfa(@NonNull List<byte[]> tiles,
            @NonNull int[] layout, @NonNull float[] recipe, @NonNull float[] corrections,
            @NonNull float[] look, @NonNull Bitmap bitmap, int sampleSize);

    private static native boolean nativeDevelopLookLinear(@NonNull List<byte[]> tiles,
            @NonNull int[] layout, @NonNull float[] recipe, @Nullable float[] linearization,
            @NonNull float[] corrections, @NonNull float[] look, @NonNull Bitmap bitmap,
            int sampleSize);

    @Nullable
    private static native byte[] nativeDecompress(@NonNull byte[] brotli, int maxBytes);
}
