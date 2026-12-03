package com.xlythe.view.camera.viewer;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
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
 */
final class JxlTiles {
    /** The longest a single strip or tile may be, against a file that lies. */
    private static final long MAX_PIECE_BYTES = 256L * 1024 * 1024;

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
        return lay(channel, preview, null, sampleSize);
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
        if (!raw.linearRaw || !JpegXl.canDevelopLinearRaws()) {
            throw new IOException("A JPEG XL linear raw needs an add-on that develops raws");
        }
        return lay(channel, raw, recipe, sampleSize);
    }

    /**
     * Develops a JPEG XL CFA raw's part shown into an sRGB bitmap at a fraction of its size,
     * keeping every sampleSize-th pixel from that part's top left.
     *
     * @param recipe how to develop it, from {@link CfaRaws#recipe}
     * @throws IOException if a piece cannot be read, or the raw developed, which includes the
     *     add-on being missing or too old to demosaic
     */
    @WorkerThread
    @NonNull
    static Bitmap developCfa(@NonNull final FileChannel channel,
            @NonNull final RawPreview.Found raw, @NonNull CfaRaws.Recipe recipe, int sampleSize)
            throws IOException {
        if (!raw.cfaRaw || !JpegXl.canDevelopCfaRaws()) {
            throw new IOException("A JPEG XL CFA raw needs an add-on that demosaics");
        }
        List<byte[]> pieces = new AbstractList<byte[]>() {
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
        // A piece that can't be read fails the development, which the add-on's bridge logs and
        // reports as null.
        Bitmap developed = JpegXl.developCfaRaw(pieces, recipe.layout, recipe.numbers,
                sampleSize);
        if (developed == null) {
            throw new IOException("Unable to develop a JPEG XL CFA raw");
        }
        return developed;
    }

    /**
     * Decodes, or with a recipe develops, each piece and lays it in one bitmap of the part shown.
     * A piece outside that part isn't read.
     */
    @WorkerThread
    @NonNull
    private static Bitmap lay(@NonNull FileChannel channel, @NonNull RawPreview.Found found,
            @Nullable float[] recipe, int sampleSize) throws IOException {
        Bitmap whole = Bitmap.createBitmap(Tiles.ceilDivide(found.width, sampleSize),
                Tiles.ceilDivide(found.height, sampleSize), Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(whole);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
            int across = Tiles.ceilDivide(found.imageWidth, found.pieceWidth);
            for (int i = 0; i < found.pieceOffsets.length; i++) {
                int pieceLeft = (i % across) * found.pieceWidth - found.left;
                int pieceTop = (i / across) * found.pieceHeight - found.top;
                if (pieceLeft >= found.width || pieceTop >= found.height
                        || pieceLeft + found.pieceWidth <= 0
                        || pieceTop + found.pieceHeight <= 0) {
                    continue;
                }
                byte[] bytes = read(channel, found.pieceOffsets[i], found.pieceLengths[i]);
                Bitmap piece = recipe == null ? JpegXl.decode(bytes, 1, false)
                        : JpegXl.developLinearRaw(bytes, recipe, sampleSize);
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
