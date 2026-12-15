package com.xlythe.view.camera;

import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.media.Image;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.nio.ByteBuffer;

/**
 * Turns a camera's YUV frame upright: into a small bitmap, for a model that takes pictures rather
 * than camera frames, as MediaPipe's tasks do, or into NV21 at full size, for ML Kit's text
 * recognition, which boxes words where they are only in text that reads the right way up.
 *
 * <p>It reads only the samples it keeps, so a full-size frame costs no more than a small one, and
 * it turns the frame upright as it reads, so the model sees faces and hands the right way up
 * and its answers are already in the upright frame's coordinates. It never mirrors: a model is
 * given the scene as the lens saw it, and its answer is mirrored afterwards where the preview
 * is.</p>
 *
 * @hide
 */
@RequiresApi(19)
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class UprightFrames {
    /** How much V adds to red, in the full-range BT.601 a camera uses, scaled by 1024. */
    private static final int RED_FROM_V = 1436;
    /** How much U takes from green, scaled as {@link #RED_FROM_V}. */
    private static final int GREEN_FROM_U = 352;
    /** How much V takes from green, scaled as {@link #RED_FROM_V}. */
    private static final int GREEN_FROM_V = 731;
    /** How much U adds to blue, scaled as {@link #RED_FROM_V}. */
    private static final int BLUE_FROM_U = 1815;
    /** The shift that undoes the scaling of the coefficients. */
    private static final int SCALE_SHIFT = 10;
    /** The value chroma is centred on. */
    private static final int CHROMA_ZERO = 128;

    private UprightFrames() {}

    /**
     * The frame as an upright ARGB bitmap no longer than {@code maxSide} on either side.
     *
     * @param rotationDegrees the clockwise turn that makes the frame upright: 0, 90, 180 or 270
     * @throws IllegalArgumentException if the frame is not YUV_420_888
     */
    @WorkerThread
    @NonNull
    public static Bitmap toBitmap(@NonNull Image image, int rotationDegrees, int maxSide) {
        if (image.getFormat() != ImageFormat.YUV_420_888) {
            throw new IllegalArgumentException("Only YUV_420_888 frames can be read, not format "
                    + image.getFormat());
        }
        Image.Plane[] planes = image.getPlanes();
        return toBitmap(planes[0].getBuffer(), planes[0].getRowStride(),
                planes[0].getPixelStride(), planes[1].getBuffer(), planes[1].getRowStride(),
                planes[1].getPixelStride(), planes[2].getBuffer(), planes[2].getRowStride(),
                planes[2].getPixelStride(), image.getWidth(), image.getHeight(),
                rotationDegrees, maxSide);
    }

    /**
     * A frame stream's frame as an upright ARGB bitmap, as {@link #toBitmap(Image, int, int)}
     * makes one, from its planes, which every frame has.
     *
     * @throws IllegalArgumentException if the frame is not YUV_420_888
     */
    @WorkerThread
    @NonNull
    public static Bitmap toBitmap(@NonNull FrameStream.Frame frame, int maxSide) {
        if (frame.getFormat() != ImageFormat.YUV_420_888) {
            throw new IllegalArgumentException("Only YUV_420_888 frames can be read, not format "
                    + frame.getFormat());
        }
        FrameStream.Plane[] planes = frame.getPlanes();
        return toBitmap(planes[0].getBuffer(), planes[0].getRowStride(),
                planes[0].getPixelStride(), planes[1].getBuffer(), planes[1].getRowStride(),
                planes[1].getPixelStride(), planes[2].getBuffer(), planes[2].getRowStride(),
                planes[2].getPixelStride(), frame.getWidth(), frame.getHeight(),
                frame.getRotationDegrees(), maxSide);
    }

    /** {@link #toBitmap(Image, int, int)} from a YUV_420_888 frame's three planes. */
    @NonNull
    private static Bitmap toBitmap(@NonNull ByteBuffer y, int yRow, int yPixel,
            @NonNull ByteBuffer u, int uRow, int uPixel, @NonNull ByteBuffer v, int vRow,
            int vPixel, int width, int height, int rotationDegrees, int maxSide) {
        int step = step(width, height, maxSide);
        int keptWidth = Math.max(1, width / step);
        int keptHeight = Math.max(1, height / step);
        int turn = ((rotationDegrees % 360) + 360) % 360;
        boolean sideways = turn == 90 || turn == 270;
        int outWidth = sideways ? keptHeight : keptWidth;
        int outHeight = sideways ? keptWidth : keptHeight;

        int[] argb = new int[outWidth * outHeight];
        for (int row = 0; row < keptHeight; row++) {
            int sourceY = row * step;
            int chromaY = sourceY / 2;
            for (int column = 0; column < keptWidth; column++) {
                int sourceX = column * step;
                int chromaX = sourceX / 2;
                int luma = y.get(sourceY * yRow + sourceX * yPixel) & 0xFF;
                int cb = (u.get(chromaY * uRow + chromaX * uPixel) & 0xFF) - CHROMA_ZERO;
                int cr = (v.get(chromaY * vRow + chromaX * vPixel) & 0xFF) - CHROMA_ZERO;
                int red = clamp(luma + ((RED_FROM_V * cr) >> SCALE_SHIFT));
                int green = clamp(luma - ((GREEN_FROM_U * cb + GREEN_FROM_V * cr) >> SCALE_SHIFT));
                int blue = clamp(luma + ((BLUE_FROM_U * cb) >> SCALE_SHIFT));
                int x;
                int yOut;
                switch (turn) {
                    case 90:
                        x = keptHeight - 1 - row;
                        yOut = column;
                        break;
                    case 180:
                        x = keptWidth - 1 - column;
                        yOut = keptHeight - 1 - row;
                        break;
                    case 270:
                        x = row;
                        yOut = keptWidth - 1 - column;
                        break;
                    default:
                        x = column;
                        yOut = row;
                        break;
                }
                argb[yOut * outWidth + x] = 0xFF000000 | (red << 16) | (green << 8) | blue;
            }
        }
        return Bitmap.createBitmap(argb, outWidth, outHeight, Bitmap.Config.ARGB_8888);
    }

    /**
     * The frame copied into NV21 and turned on the way: a full-size luma plane, then a half-size
     * plane of V and U bytes, interleaved. The image is only read, and can be closed once this
     * returns.
     *
     * @param rotationDegrees the clockwise turn: 0, 90, 180 or 270
     */
    @AnyThread
    @NonNull
    static byte[] toNv21(@NonNull Image image, int rotationDegrees) {
        Image.Plane[] planes = image.getPlanes();
        return toNv21(planes[0].getBuffer(), planes[0].getRowStride(),
                planes[0].getPixelStride(), planes[1].getBuffer(), planes[1].getRowStride(),
                planes[1].getPixelStride(), planes[2].getBuffer(), planes[2].getRowStride(),
                planes[2].getPixelStride(), image.getWidth(), image.getHeight(),
                rotationDegrees);
    }

    /**
     * A frame stream's frame copied into NV21 and turned, as {@link #toNv21(Image, int)} copies
     * an image, from its planes, which every frame has.
     *
     * @param rotationDegrees the clockwise turn: 0, 90, 180 or 270
     */
    @AnyThread
    @NonNull
    static byte[] toNv21(@NonNull FrameStream.Frame frame, int rotationDegrees) {
        FrameStream.Plane[] planes = frame.getPlanes();
        return toNv21(planes[0].getBuffer(), planes[0].getRowStride(),
                planes[0].getPixelStride(), planes[1].getBuffer(), planes[1].getRowStride(),
                planes[1].getPixelStride(), planes[2].getBuffer(), planes[2].getRowStride(),
                planes[2].getPixelStride(), frame.getWidth(), frame.getHeight(),
                rotationDegrees);
    }

    /**
     * NV21 bytes turned clockwise. A frame that needs no turn comes back as it is.
     *
     * @param rotationDegrees the clockwise turn: 0, 90, 180 or 270
     */
    @AnyThread
    @NonNull
    static byte[] toNv21(@NonNull byte[] nv21, int width, int height, int rotationDegrees) {
        if (((rotationDegrees % 360) + 360) % 360 == 0) {
            return nv21;
        }
        int luma = width * height;
        return toNv21(ByteBuffer.wrap(nv21), width, 1,
                ByteBuffer.wrap(nv21, luma + 1, nv21.length - luma - 1).slice(), width, 2,
                ByteBuffer.wrap(nv21, luma, nv21.length - luma).slice(), width, 2,
                width, height, rotationDegrees);
    }

    /**
     * Three planes, laid out as YUV_420_888 describes them, copied into NV21 and turned
     * clockwise. Each plane is read from its start, wherever its position is. The frame's sides
     * are even, as a camera's are, which the half-size chroma needs.
     */
    @VisibleForTesting
    @AnyThread
    @NonNull
    static byte[] toNv21(@NonNull ByteBuffer y, int yRowStride, int yPixelStride,
            @NonNull ByteBuffer u, int uRowStride, int uPixelStride,
            @NonNull ByteBuffer v, int vRowStride, int vPixelStride,
            int width, int height, int rotationDegrees) {
        int turn = ((rotationDegrees % 360) + 360) % 360;
        int luma = width * height;
        int chromaWidth = width / 2;
        int chromaHeight = height / 2;
        byte[] out = new byte[luma + 2 * chromaWidth * chromaHeight];
        int outWidth = turn % 180 == 0 ? width : height;
        byte[] row = new byte[width];
        ByteBuffer rows = y.duplicate();
        for (int line = 0; line < height; line++) {
            int from = line * yRowStride;
            if (yPixelStride == 1) {
                rows.position(from);
                rows.get(row, 0, width);
            } else {
                for (int x = 0; x < width; x++) {
                    row[x] = y.get(from + x * yPixelStride);
                }
            }
            int at = rowStart(line, width, height, outWidth, turn);
            int step = rowStep(outWidth, turn);
            for (int x = 0; x < width; x++) {
                out[at] = row[x];
                at += step;
            }
        }
        int outChromaWidth = turn % 180 == 0 ? chromaWidth : chromaHeight;
        for (int line = 0; line < chromaHeight; line++) {
            int at = rowStart(line, chromaWidth, chromaHeight, outChromaWidth, turn);
            int step = rowStep(outChromaWidth, turn);
            int fromV = line * vRowStride;
            int fromU = line * uRowStride;
            for (int x = 0; x < chromaWidth; x++) {
                out[luma + 2 * at] = v.get(fromV + x * vPixelStride);
                out[luma + 2 * at + 1] = u.get(fromU + x * uPixelStride);
                at += step;
            }
        }
        return out;
    }

    /** Where the first pixel of a row lands, once a width by height frame is turned. */
    private static int rowStart(int line, int width, int height, int outWidth, int turn) {
        switch (turn) {
            case 90:
                return height - 1 - line;
            case 180:
                return (height - 1 - line) * outWidth + width - 1;
            case 270:
                return (width - 1) * outWidth + line;
            default:
                return line * outWidth;
        }
    }

    /** How far the next pixel along a row lands from the last, once the frame is turned. */
    private static int rowStep(int outWidth, int turn) {
        switch (turn) {
            case 90:
                return outWidth;
            case 180:
                return -1;
            case 270:
                return -outWidth;
            default:
                return 1;
        }
    }

    /** The whole-pixel stride that brings the longer side within the bound. */
    static int step(int width, int height, int maxSide) {
        int longer = Math.max(width, height);
        if (maxSide <= 0 || longer <= maxSide) {
            return 1;
        }
        return (longer + maxSide - 1) / maxSide;
    }

    private static int clamp(int value) {
        return value < 0 ? 0 : Math.min(255, value);
    }
}
