package com.xlythe.view.camera;

import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.edit.DocumentDetector;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Finds a page, a receipt or a card in the camera's frames while a shot is framed.
 *
 * <p>A frame's brightness plane is averaged down to no more than {@link DocumentDetector#SIZE}
 * pixels across, the size the crop reads a picture at, and the page is found there as the crop
 * finds it. Its shape says what it is: a long narrow one is a receipt, one in a card's
 * proportions a card, and anything squarer a page.</p>
 *
 * <p>A finder keeps its buffers from one frame to the next, so each analysis thread has its
 * own.</p>
 */
final class DocumentFinder {
    /** What a document is, by its shape. */
    @IntDef({PAGE, RECEIPT, CARD})
    @Retention(RetentionPolicy.SOURCE)
    @interface Shape {}

    /** A sheet of paper, or anything squarer than a card. */
    static final int PAGE = 0;

    /** A till receipt: long and narrow. */
    static final int RECEIPT = 1;

    /** A business card or an ID card. */
    static final int CARD = 2;

    /**
     * The least ratio of a card's long side to its short one. An ID card is 1.59, business
     * cards run from 1.55 to 1.75, and paper is squarer: A4 is 1.41, US Letter 1.29.
     */
    @VisibleForTesting
    static final float MIN_CARD_ASPECT = 1.5f;

    /** The least ratio of a receipt's sides: a till roll is 57 to 80 mm wide, and long. */
    @VisibleForTesting
    static final float MIN_RECEIPT_ASPECT = 2.1f;

    /** The fewest pixels the shrunk frame has across its shorter side for a page to be read. */
    private static final int MIN_SHRUNK_SIDE = 16;

    /** The contrast at which a page counts as fully standing out from what it lies on. */
    private static final float FULL_CONTRAST = 0.4f;

    /** The least fill a page found has, below which the detector turns it down. */
    private static final float MIN_FILL = 0.85f;

    /** The shrunk frame's brightness, kept for the next frame. Analysis thread only. */
    @NonNull
    private int[] mLuma = new int[0];

    /** Each shrunk column's running sum over the rows of a block. Analysis thread only. */
    @NonNull
    private int[] mColumnSums = new int[0];

    /** One row of the frame, copied out of its plane. Analysis thread only. */
    @NonNull
    private byte[] mRow = new byte[0];

    /**
     * The document in a frame of an NV21 preview callback, whose brightness comes first, a byte
     * a pixel; or null if there is none.
     */
    @WorkerThread
    @Nullable
    Document findInNv21(@NonNull byte[] nv21, int width, int height) {
        return find(ByteBuffer.wrap(nv21), width, height, width);
    }

    /**
     * The document in a frame, or null if there is none.
     *
     * @param luma the frame's brightness plane, a byte a pixel, as YUV's first plane has it
     * @param rowStride the bytes from the start of one row to the next
     */
    @WorkerThread
    @Nullable
    Document find(@NonNull ByteBuffer luma, int width, int height, int rowStride) {
        int factor = (Math.max(width, height) + DocumentDetector.SIZE - 1) / DocumentDetector.SIZE;
        int shrunkWidth = width / factor;
        int shrunkHeight = height / factor;
        if (Math.min(shrunkWidth, shrunkHeight) < MIN_SHRUNK_SIDE) {
            return null;
        }
        int[] shrunk = shrink(luma, rowStride, factor, shrunkWidth, shrunkHeight);
        DocumentDetector.Page page = DocumentDetector.find(shrunk, shrunkWidth, shrunkHeight);
        if (page == null) {
            return null;
        }
        // The blocks cover the frame but for the few pixels past the last whole one.
        float[] corners = new float[8];
        for (int i = 0; i < 8; i += 2) {
            corners[i] = page.corners[i] * shrunkWidth * factor;
            corners[i + 1] = page.corners[i + 1] * shrunkHeight * factor;
        }
        return new Document(corners, shapeOf(aspect(corners)),
                confidence(page.fill, page.contrast));
    }

    /**
     * The frame's brightness averaged over square blocks of {@code factor} pixels a side.
     * The array returned is the finder's own, valid until the next frame.
     */
    @NonNull
    private int[] shrink(@NonNull ByteBuffer luma, int rowStride, int factor, int shrunkWidth,
            int shrunkHeight) {
        int size = shrunkWidth * shrunkHeight;
        if (mLuma.length != size) {
            mLuma = new int[size];
        }
        if (mColumnSums.length < shrunkWidth) {
            mColumnSums = new int[shrunkWidth];
        }
        int rowLength = shrunkWidth * factor;
        if (mRow.length < rowLength) {
            mRow = new byte[rowLength];
        }
        // A duplicate, so that reading moves no position the camera's buffer is read by.
        ByteBuffer plane = luma.duplicate();
        int area = factor * factor;
        for (int y = 0; y < shrunkHeight; y++) {
            Arrays.fill(mColumnSums, 0, shrunkWidth, 0);
            for (int k = 0; k < factor; k++) {
                plane.position((y * factor + k) * rowStride);
                plane.get(mRow, 0, rowLength);
                int at = 0;
                for (int x = 0; x < shrunkWidth; x++) {
                    int sum = 0;
                    for (int j = 0; j < factor; j++) {
                        sum += mRow[at++] & 0xFF;
                    }
                    mColumnSums[x] += sum;
                }
            }
            int row = y * shrunkWidth;
            for (int x = 0; x < shrunkWidth; x++) {
                mLuma[row + x] = mColumnSums[x] / area;
            }
        }
        return mLuma;
    }

    /**
     * The ratio of a quadrilateral's longer pair of opposite sides to its shorter pair, each
     * pair averaged, so a page seen at an angle keeps roughly its own proportions.
     */
    @VisibleForTesting
    static float aspect(@NonNull float[] corners) {
        float top = distance(corners, 0, 1);
        float right = distance(corners, 1, 2);
        float bottom = distance(corners, 2, 3);
        float left = distance(corners, 3, 0);
        float across = (top + bottom) / 2;
        float down = (left + right) / 2;
        float shorter = Math.min(across, down);
        return shorter <= 0 ? 0f : Math.max(across, down) / shorter;
    }

    /** What a document with sides in this ratio is. */
    @VisibleForTesting
    @Shape
    static int shapeOf(float aspect) {
        if (aspect >= MIN_RECEIPT_ASPECT) {
            return RECEIPT;
        }
        if (aspect >= MIN_CARD_ASPECT) {
            return CARD;
        }
        return PAGE;
    }

    /**
     * How sure the finder is, from 0 to 1: half from how fully the page fills its four corners,
     * and half from how far its shade is from what it lies on.
     */
    @VisibleForTesting
    static float confidence(float fill, float contrast) {
        float squareness = clamp((fill - MIN_FILL) / (1 - MIN_FILL));
        float standsOut = clamp(contrast / FULL_CONTRAST);
        return (squareness + standsOut) / 2;
    }

    private static float distance(@NonNull float[] corners, int a, int b) {
        float dx = corners[b * 2] - corners[a * 2];
        float dy = corners[b * 2 + 1] - corners[a * 2 + 1];
        return (float) Math.hypot(dx, dy);
    }

    private static float clamp(float value) {
        return Math.max(0f, Math.min(1f, value));
    }

    /** A document found in a frame. */
    static final class Document {
        /**
         * Its corners in the frame's pixels, as the camera wrote it, clockwise from the top left,
         * each x then y.
         */
        @NonNull
        final float[] corners;

        /** What it is, by its shape. */
        @Shape
        final int shape;

        /** How sure the finder is, from 0 to 1. */
        final float confidence;

        Document(@NonNull float[] corners, @Shape int shape, float confidence) {
            this.corners = corners;
            this.shape = shape;
            this.confidence = confidence;
        }
    }
}
