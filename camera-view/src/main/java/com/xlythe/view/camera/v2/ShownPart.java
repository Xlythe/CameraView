package com.xlythe.view.camera.v2;

import android.graphics.Rect;
import android.util.Size;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import com.xlythe.view.camera.PictureCrop;

/**
 * The part of a camera stream that shows what the preview shows.
 *
 * <p>The camera fills every stream from the same crop region of its sensor, keeping the largest
 * centred part of it in the stream's own shape. Streams of different shapes therefore see
 * different parts of the sensor, and a recording cut to the view's shape from a 16:9 stream shows
 * more than a preview cut to it from a 20:9 one. So the part kept is worked out on the sensor:
 * the preview stream's part, cut to the view's shape as the preview is, then found in the
 * stream.</p>
 */
@RequiresApi(21)
final class ShownPart {
    /** The least a side has to lose, as a fraction of it, to be worth cutting; PictureCrop's. */
    private static final float MIN_TRIM = 0.01f;

    private ShownPart() {}

    /**
     * The centred part of a stream that shows what the preview shows, in the stream's pixels.
     *
     * <p>Where the stream holds less than the preview shows, the largest part of it in the view's
     * shape, which is all of it along one side. Where the camera doesn't say what its sensor's
     * shape is, or there is no preview stream, the stream is cut to the view's shape alone.</p>
     *
     * @param stream the stream's size, as the camera writes it
     * @param preview the preview stream's size, or null if there is none
     * @param activeArray the sensor's active array, which the crop region has the shape of, or
     *     null where the camera doesn't say
     * @param rotation how far the camera's frames are turned clockwise to be shown
     * @param viewWidth the view's width, as it is shown
     * @param viewHeight the view's height, as it is shown
     * @return the part to keep, or null to keep the whole stream
     */
    @AnyThread
    @Nullable
    static Rect of(@NonNull Size stream, @Nullable Size preview, @Nullable Rect activeArray,
            int rotation, int viewWidth, int viewHeight) {
        if (stream.getWidth() <= 0 || stream.getHeight() <= 0 || viewWidth <= 0
                || viewHeight <= 0) {
            return null;
        }
        if (preview == null || preview.getWidth() <= 0 || preview.getHeight() <= 0
                || activeArray == null || activeArray.width() <= 0
                || activeArray.height() <= 0) {
            return PictureCrop.centerCrop(stream.getWidth(), stream.getHeight(), rotation,
                    viewWidth, viewHeight);
        }
        // Lengths on the sensor, in its orientation, as fractions of the active array's height.
        double sensorShape = (double) activeArray.width() / activeArray.height();
        boolean quarterTurned = ((rotation % 360 + 360) % 360) % 180 != 0;
        double viewShape = quarterTurned
                ? (double) viewHeight / viewWidth : (double) viewWidth / viewHeight;
        double[] previewPart = largestCentred(sensorShape, 1, shape(preview));
        double[] shown = largestCentred(previewPart[0], previewPart[1], viewShape);
        double[] streamPart = largestCentred(sensorShape, 1, shape(stream));
        double keptWidth = shown[0] / streamPart[0];
        double keptHeight = shown[1] / streamPart[1];
        double over = Math.max(keptWidth, keptHeight);
        if (over > 1) {
            keptWidth /= over;
            keptHeight /= over;
        }
        int cropWidth = (int) Math.round(stream.getWidth() * keptWidth);
        int cropHeight = (int) Math.round(stream.getHeight() * keptHeight);
        if (stream.getWidth() - cropWidth < stream.getWidth() * MIN_TRIM
                && stream.getHeight() - cropHeight < stream.getHeight() * MIN_TRIM) {
            return null;
        }
        int left = (stream.getWidth() - cropWidth) / 2;
        int top = (stream.getHeight() - cropHeight) / 2;
        return new Rect(left, top, left + cropWidth, top + cropHeight);
    }

    /** A size's width over its height. */
    private static double shape(@NonNull Size size) {
        return (double) size.getWidth() / size.getHeight();
    }

    /** The width and height of the largest centred part of a rectangle that has a shape. */
    @NonNull
    private static double[] largestCentred(double width, double height, double shape) {
        return width / height > shape
                ? new double[] {height * shape, height} : new double[] {width, width / shape};
    }
}
