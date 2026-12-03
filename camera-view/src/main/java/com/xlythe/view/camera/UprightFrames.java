package com.xlythe.view.camera;

import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.media.Image;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.WorkerThread;

import java.nio.ByteBuffer;

/**
 * Turns a camera's YUV frame into a small upright bitmap, for a model that takes pictures rather
 * than camera frames, as MediaPipe's tasks do.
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
        int width = image.getWidth();
        int height = image.getHeight();
        int step = step(width, height, maxSide);
        int keptWidth = Math.max(1, width / step);
        int keptHeight = Math.max(1, height / step);
        int turn = ((rotationDegrees % 360) + 360) % 360;
        boolean sideways = turn == 90 || turn == 270;
        int outWidth = sideways ? keptHeight : keptWidth;
        int outHeight = sideways ? keptWidth : keptHeight;

        ByteBuffer y = planes[0].getBuffer();
        ByteBuffer u = planes[1].getBuffer();
        ByteBuffer v = planes[2].getBuffer();
        int yRow = planes[0].getRowStride();
        int yPixel = planes[0].getPixelStride();
        int uRow = planes[1].getRowStride();
        int uPixel = planes[1].getPixelStride();
        int vRow = planes[2].getRowStride();
        int vPixel = planes[2].getPixelStride();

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
