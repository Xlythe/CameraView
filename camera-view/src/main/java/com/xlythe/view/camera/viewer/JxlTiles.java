package com.xlythe.view.camera.viewer;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;

import androidx.annotation.NonNull;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.JpegXl;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/**
 * A DNG's JPEG XL preview, decoded by the add-on: each strip or tile is a codestream of its own,
 * decoded in turn and laid into one bitmap where its row and column say. A tile at the right or
 * bottom edge is padded past the picture, as TIFF's tiles are, and the padding falls outside.
 */
final class JxlTiles {
    /** The longest a single strip or tile may be, against a file that lies. */
    private static final long MAX_PIECE_BYTES = 256L * 1024 * 1024;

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
        if (!preview.jpegXl || !JpegXl.isAvailable()) {
            throw new IOException("A JPEG XL preview needs the JPEG XL add-on");
        }
        Bitmap whole = Bitmap.createBitmap(Tiles.ceilDivide(preview.width, sampleSize),
                Tiles.ceilDivide(preview.height, sampleSize), Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(whole);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
            int across = Tiles.ceilDivide(preview.width, preview.pieceWidth);
            for (int i = 0; i < preview.pieceOffsets.length; i++) {
                Bitmap piece = JpegXl.decode(read(channel, preview.pieceOffsets[i],
                        preview.pieceLengths[i]), 1, false);
                if (piece == null) {
                    throw new IOException("Unable to decode piece " + i + " of a JPEG XL preview");
                }
                try {
                    float left = (float) (i % across) * preview.pieceWidth / sampleSize;
                    float top = (float) (i / across) * preview.pieceHeight / sampleSize;
                    canvas.drawBitmap(piece, null, new RectF(left, top,
                            left + (float) piece.getWidth() / sampleSize,
                            top + (float) piece.getHeight() / sampleSize), paint);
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
