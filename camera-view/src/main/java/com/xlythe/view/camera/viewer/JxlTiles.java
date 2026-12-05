package com.xlythe.view.camera.viewer;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.JpegXl;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.AbstractList;
import java.util.List;

/**
 * A DNG's JPEG XL preview or raw, decoded or developed by the add-on: each strip or tile is a
 * codestream of its own. A preview's or linear raw's are decoded in turn and laid into one bitmap
 * where their row and column say, less a raw's crop. A CFA raw's are handed to the add-on
 * together, each read as it asks for it, since demosaicing reads across their edges. A tile at
 * the right or bottom edge is padded past the picture, as TIFF's tiles are, and the padding falls
 * outside.
 *
 * <p>A raw can be developed a region at a time, for {@link RawRegionSource}: only the pieces under
 * the region are read and decoded, and the region comes out as it does in the whole development.
 * At a sample size above 1 the add-on averages each block a pixel stands for.</p>
 *
 * <p>A raw with corrections, CFA or linear, is handed to the add-on with its pieces together, as a
 * CFA raw is, since its opcodes read across their edges; its whole is developed a part at a
 * time. So is a linear raw rendered with its profile's look.</p>
 */
final class JxlTiles {
    /** The longest a single strip or tile may be, against a file that lies. */
    private static final long MAX_PIECE_BYTES = 256L * 1024 * 1024;

    /**
     * The most stored pixels across or down a corrected CFA raw is developed in at once. The
     * add-on gathers everything a corrected part reads at once, about 8 bytes a stored pixel and
     * 12 a pixel of a warp's source, so a larger part is developed a piece of this at a time.
     */
    private static final int CORRECTED_PIECE = 2048;

    /**
     * The most pixels across or down a corrected linear raw is developed in at once: the add-on
     * gathers 12 bytes a pixel of its stored samples, and 12 a pixel of a warp's source.
     */
    private static final int CORRECTED_LINEAR_PIECE = 1024;

    /** A strip or tile that can't be read, as the add-on's list of them throws it. */
    private static final class UnreadablePiece extends RuntimeException {
        UnreadablePiece(@NonNull IOException cause) {
            super(cause);
        }
    }

    private JxlTiles() {}

    /**
     * Decodes a JPEG XL preview into an SDR bitmap at a fraction of its size.
     *
     * @param sampleSize how many of the preview's pixels each pixel of the bitmap stands for,
     *     across and down
     * @throws IOException if a piece cannot be read or decoded, which includes the add-on being
     *     missing
     */
    @WorkerThread
    @NonNull
    static Bitmap decode(@NonNull FileChannel channel, @NonNull RawPreview.Found preview,
            int sampleSize) throws IOException {
        if (!preview.jpegXl || preview.isRaw() || !JpegXl.isAvailable()) {
            throw new IOException("A JPEG XL preview needs the JPEG XL add-on");
        }
        return lay(channel, preview, null, null,
                new Rect(0, 0, preview.width, preview.height), sampleSize);
    }

    /**
     * Develops a JPEG XL linear raw into an sRGB bitmap at a fraction of its size. Each piece is
     * developed at that fraction, so the memory of its full size is never needed.
     *
     * @param recipe how to develop it, from {@link LinearRaws#recipe}
     * @param sampleSize how many of the raw's pixels each pixel of the bitmap stands for, across
     *     and down
     * @throws IOException if a piece cannot be read or developed, which includes the add-on being
     *     missing or too old to develop raws
     */
    @WorkerThread
    @NonNull
    static Bitmap develop(@NonNull FileChannel channel, @NonNull RawPreview.Found raw,
            @NonNull float[] recipe, int sampleSize) throws IOException {
        return develop(channel, raw, recipe, null, sampleSize);
    }

    /**
     * As {@link #develop(FileChannel, RawPreview.Found, float[], int)}, through the raw's
     * LinearizationTable where it has one.
     *
     * @param linearization from {@link LinearRaws#linearization}, or null
     */
    @WorkerThread
    @NonNull
    static Bitmap develop(@NonNull FileChannel channel, @NonNull RawPreview.Found raw,
            @NonNull float[] recipe, @Nullable float[] linearization, int sampleSize)
            throws IOException {
        return developRegion(channel, raw, recipe, linearization,
                new Rect(0, 0, raw.width, raw.height), sampleSize);
    }

    /**
     * Develops a JPEG XL linear raw as {@link #develop(FileChannel, RawPreview.Found, float[],
     * float[], int)} does, with its corrections where it has them: a part at a time, each exactly
     * that part of the whole.
     *
     * @param recipe how to develop it, from {@link LinearRaws#of}
     * @throws IOException if a piece cannot be read or developed, which includes the add-on being
     *     missing or too old to develop or correct raws
     */
    @WorkerThread
    @NonNull
    static Bitmap develop(@NonNull FileChannel channel, @NonNull RawPreview.Found raw,
            @NonNull LinearRaws.Recipe recipe, int sampleSize) throws IOException {
        if (recipe.corrections == null && recipe.look == null) {
            return develop(channel, raw, recipe.numbers, recipe.linearization, sampleSize);
        }
        int span = Math.max(1, CORRECTED_LINEAR_PIECE / sampleSize) * sampleSize;
        Bitmap whole = Bitmap.createBitmap(Tiles.ceilDivide(raw.width, sampleSize),
                Tiles.ceilDivide(raw.height, sampleSize), Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(whole);
            for (int top = 0; top < raw.height; top += span) {
                for (int left = 0; left < raw.width; left += span) {
                    Bitmap piece = developRegion(channel, raw, recipe, new Rect(left, top,
                            Math.min(raw.width, left + span), Math.min(raw.height, top + span)),
                            sampleSize);
                    try {
                        canvas.drawBitmap(piece, left / sampleSize, top / sampleSize, null);
                    } finally {
                        piece.recycle();
                    }
                }
            }
            return whole;
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            whole.recycle();
            throw e;
        }
    }

    /**
     * Develops part of a JPEG XL linear raw's part shown, as {@link #develop(FileChannel,
     * RawPreview.Found, LinearRaws.Recipe, int)} develops the whole. Without corrections, only
     * the pieces under the region are read, each developed on its own. With them, the add-on asks
     * for the pieces under the region and those its warp reads, and at a sample size above 1 its
     * blocks fall where the whole's do.
     *
     * @param region the part, in the shown part's pixels, inside it. With corrections, its left
     *     and top are multiples of the sample size, as a viewer's tiles are
     */
    @WorkerThread
    @NonNull
    static Bitmap developRegion(@NonNull FileChannel channel, @NonNull RawPreview.Found raw,
            @NonNull LinearRaws.Recipe recipe,
            @NonNull Rect region, int sampleSize) throws IOException {
        if (recipe.corrections == null && recipe.look == null) {
            return developRegion(channel, raw, recipe.numbers, recipe.linearization, region,
                    sampleSize);
        }
        if (!raw.linearRaw || (recipe.look == null ? !JpegXl.canCorrectLinearRaws()
                : !JpegXl.canRenderLooks())) {
            throw new IOException("A corrected JPEG XL linear raw needs an add-on that corrects");
        }
        if (region.left < 0 || region.top < 0 || region.right > raw.width
                || region.bottom > raw.height || region.isEmpty()) {
            throw new IOException("A region outside the raw's part shown");
        }
        int[] layout = recipe.layout.clone();
        layout[CfaRaws.LAYOUT_CROP] = raw.top + region.top;
        layout[CfaRaws.LAYOUT_CROP + 1] = raw.left + region.left;
        layout[CfaRaws.LAYOUT_CROP + 2] = raw.top + region.bottom;
        layout[CfaRaws.LAYOUT_CROP + 3] = raw.left + region.right;
        Bitmap developed = recipe.look == null
                ? JpegXl.developLinearRaw(pieces(channel, raw), layout, recipe.numbers,
                        recipe.linearization, recipe.corrections, sampleSize)
                : JpegXl.developLinearRaw(pieces(channel, raw), layout, recipe.numbers,
                        recipe.linearization,
                        recipe.corrections == null ? new float[0] : recipe.corrections,
                        recipe.look, sampleSize);
        if (developed == null) {
            throw new IOException("Unable to develop a corrected JPEG XL linear raw");
        }
        return developed;
    }

    /**
     * Develops part of a JPEG XL linear raw's part shown, as {@link #develop} develops the whole:
     * only the pieces under the region are read.
     *
     * @param region the part, in the shown part's pixels, inside it
     */
    @WorkerThread
    @NonNull
    static Bitmap developRegion(@NonNull FileChannel channel, @NonNull RawPreview.Found raw,
            @NonNull float[] recipe, @Nullable float[] linearization, @NonNull Rect region,
            int sampleSize) throws IOException {
        if (!raw.linearRaw || !JpegXl.canDevelopLinearRaws()) {
            throw new IOException("A JPEG XL linear raw needs an add-on that develops raws");
        }
        if (linearization != null && !JpegXl.canLinearizeLinearRaws()) {
            throw new IOException("A linearization table needs an add-on that follows one");
        }
        return lay(channel, raw, recipe, linearization, region, sampleSize);
    }

    /**
     * Develops a JPEG XL CFA raw's part shown into an sRGB bitmap at a fraction of its size,
     * each pixel the mean of its block, the blocks counted from that part's top left.
     *
     * @param recipe how to develop it, from {@link CfaRaws#recipe}
     * @throws IOException if a piece cannot be read, or the raw developed, which includes the
     *     add-on being missing or too old to demosaic
     */
    @WorkerThread
    @NonNull
    static Bitmap developCfa(@NonNull FileChannel channel, @NonNull RawPreview.Found raw,
            @NonNull CfaRaws.Recipe recipe, int sampleSize) throws IOException {
        if (recipe.corrections == null) {
            return developCfaRegion(channel, raw, recipe, new Rect(0, 0, raw.width, raw.height),
                    sampleSize);
        }
        // A piece at a time, each exactly that part of the whole.
        int span = Math.max(1, CORRECTED_PIECE / sampleSize) * sampleSize;
        Bitmap whole = Bitmap.createBitmap(Tiles.ceilDivide(raw.width, sampleSize),
                Tiles.ceilDivide(raw.height, sampleSize), Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(whole);
            for (int top = 0; top < raw.height; top += span) {
                for (int left = 0; left < raw.width; left += span) {
                    Bitmap piece = developCfaRegion(channel, raw, recipe, new Rect(left, top,
                            Math.min(raw.width, left + span), Math.min(raw.height, top + span)),
                            sampleSize);
                    try {
                        canvas.drawBitmap(piece, left / sampleSize, top / sampleSize, null);
                    } finally {
                        piece.recycle();
                    }
                }
            }
            return whole;
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            whole.recycle();
            throw e;
        }
    }

    /**
     * Develops part of a JPEG XL CFA raw's part shown, exactly as that part of
     * {@link #developCfa}'s whole development: demosaicing reads past the region's edges, and at
     * a sample size above 1 its blocks fall where the whole's do. The add-on asks only for the
     * tiles under the region and the two pixels around it.
     *
     * @param region the part, in the shown part's pixels, inside it. Its left and top are
     *     multiples of the sample size, as a viewer's tiles are, for its pixels to be the whole's
     */
    @WorkerThread
    @NonNull
    static Bitmap developCfaRegion(@NonNull final FileChannel channel,
            @NonNull final RawPreview.Found raw, @NonNull CfaRaws.Recipe recipe,
            @NonNull Rect region, int sampleSize) throws IOException {
        if (!raw.cfaRaw || !JpegXl.canDevelopCfaRaws()) {
            throw new IOException("A JPEG XL CFA raw needs an add-on that demosaics");
        }
        if (recipe.corrections != null && !JpegXl.canCorrectCfaRaws()) {
            throw new IOException("A corrected JPEG XL CFA raw needs an add-on that corrects");
        }
        if (recipe.look != null && !JpegXl.canRenderLooks()) {
            throw new IOException("A JPEG XL raw's look needs an add-on that renders looks");
        }
        List<byte[]> pieces = pieces(channel, raw);
        if (region.left < 0 || region.top < 0 || region.right > raw.width
                || region.bottom > raw.height || region.isEmpty()) {
            throw new IOException("A region outside the raw's part shown");
        }
        int[] layout = recipe.layout.clone();
        layout[CfaRaws.LAYOUT_CROP] = raw.top + region.top;
        layout[CfaRaws.LAYOUT_CROP + 1] = raw.left + region.left;
        layout[CfaRaws.LAYOUT_CROP + 2] = raw.top + region.bottom;
        layout[CfaRaws.LAYOUT_CROP + 3] = raw.left + region.right;
        // A piece that can't be read fails the development, which the add-on's bridge logs and
        // reports as null.
        Bitmap developed = recipe.look != null
                ? JpegXl.developCfaRaw(pieces, layout, recipe.numbers,
                        recipe.corrections == null ? new float[0] : recipe.corrections,
                        recipe.look, sampleSize)
                : recipe.corrections == null
                        ? JpegXl.developCfaRaw(pieces, layout, recipe.numbers, sampleSize)
                        : JpegXl.developCfaRaw(pieces, layout, recipe.numbers,
                                recipe.corrections, sampleSize);
        if (developed == null) {
            throw new IOException("Unable to develop a JPEG XL CFA raw");
        }
        return developed;
    }

    /**
     * Decodes, or with a recipe develops, each piece and lays it in one bitmap of a region of the
     * part shown. A piece outside the region isn't read.
     *
     * @param region the region, in the part shown's pixels
     */
    @WorkerThread
    @NonNull
    private static Bitmap lay(@NonNull FileChannel channel, @NonNull RawPreview.Found found,
            @Nullable float[] recipe, @Nullable float[] linearization, @NonNull Rect region,
            int sampleSize) throws IOException {
        if (region.left < 0 || region.top < 0 || region.right > found.width
                || region.bottom > found.height || region.isEmpty()) {
            throw new IOException("A region outside the part shown");
        }
        Bitmap whole = Bitmap.createBitmap(Tiles.ceilDivide(region.width(), sampleSize),
                Tiles.ceilDivide(region.height(), sampleSize), Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(whole);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
            int across = Tiles.ceilDivide(found.imageWidth, found.pieceWidth);
            for (int i = 0; i < found.pieceOffsets.length; i++) {
                int pieceLeft = (i % across) * found.pieceWidth - found.left - region.left;
                int pieceTop = (i / across) * found.pieceHeight - found.top - region.top;
                if (pieceLeft >= region.width() || pieceTop >= region.height()
                        || pieceLeft + found.pieceWidth <= 0
                        || pieceTop + found.pieceHeight <= 0) {
                    continue;
                }
                byte[] bytes = read(channel, found.pieceOffsets[i], found.pieceLengths[i]);
                Bitmap piece = recipe == null ? JpegXl.decode(bytes, 1, false)
                        : linearization == null
                                ? JpegXl.developLinearRaw(bytes, recipe, sampleSize)
                                : JpegXl.developLinearRaw(bytes, recipe, linearization,
                                        sampleSize);
                if (piece == null) {
                    throw new IOException("Unable to decode piece " + i + " of a JPEG XL image");
                }
                try {
                    // At a sample size above 1, a crop that isn't on the sample grid moves the
                    // picture by less than a pixel.
                    float left = (float) pieceLeft / sampleSize;
                    float top = (float) pieceTop / sampleSize;
                    if (recipe == null) {
                        canvas.drawBitmap(piece, null, new RectF(left, top,
                                left + (float) piece.getWidth() / sampleSize,
                                top + (float) piece.getHeight() / sampleSize), paint);
                    } else {
                        // Already at the bitmap's scale, so drawn as it is: exactly where a
                        // piece's size is a multiple of the sample size, as tiles' usually are.
                        canvas.drawBitmap(piece, Math.round(left), Math.round(top), null);
                    }
                } finally {
                    piece.recycle();
                }
            }
            return whole;
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            whole.recycle();
            throw e;
        }
    }

    /**
     * A raw's strips or tiles, each read when the add-on asks for it. One that can't be read
     * fails the development, which the add-on's bridge logs and reports as null.
     */
    @NonNull
    private static List<byte[]> pieces(@NonNull final FileChannel channel,
            @NonNull final RawPreview.Found raw) {
        return new AbstractList<byte[]>() {
            @Override
            public byte[] get(int index) {
                try {
                    return read(channel, raw.pieceOffsets[index], raw.pieceLengths[index]);
                } catch (IOException e) {
                    throw new UnreadablePiece(e);
                }
            }

            @Override
            public int size() {
                return raw.pieceOffsets.length;
            }
        };
    }

    /** A piece's bytes. */
    @WorkerThread
    @NonNull
    private static byte[] read(@NonNull FileChannel channel, long offset, long length)
            throws IOException {
        if (length > MAX_PIECE_BYTES) {
            throw new IOException("A piece of a JPEG XL preview is too large to decode");
        }
        ByteBuffer buffer = ByteBuffer.allocate((int) length);
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, offset + buffer.position()) < 0) {
                throw new IOException("A JPEG XL preview ends early");
            }
        }
        return buffer.array();
    }
}
