package com.xlythe.view.camera.legacy;

import android.graphics.Matrix;

import androidx.annotation.NonNull;

/**
 * How the old API draws a camera's preview frames into a stream set up for another camera's.
 *
 * <p>A stream's receiver shows every frame turned and mirrored as the camera it started on shows
 * its own, as its header says. So the new camera's frame is drawn turned and mirrored the way
 * that camera shows it, scaled to cover the stream's frame as it is shown, then turned and
 * mirrored back the way the stream's camera would be shown. The receiver's turn and mirror then
 * show it as the new camera would.</p>
 */
final class StreamFrames {
    private StreamFrames() {}

    /**
     * The matrix to draw a camera's frame into a stream's with, in pixels; the identity where
     * the two are alike.
     *
     * @param cameraOrientation how far the camera's frames are turned clockwise to be shown
     * @param cameraFront whether they are then mirrored, as a front camera's are
     * @param streamOrientation how far the stream's frames are, as its header says
     * @param streamFront whether they are then mirrored
     */
    @NonNull
    static Matrix toStream(int cameraWidth, int cameraHeight, int cameraOrientation,
            boolean cameraFront, int streamWidth, int streamHeight, int streamOrientation,
            boolean streamFront) {
        Matrix matrix = new Matrix();
        if (cameraWidth == streamWidth && cameraHeight == streamHeight
                && turn(cameraOrientation) == turn(streamOrientation)
                && cameraFront == streamFront) {
            return matrix;
        }
        matrix.postTranslate(-cameraWidth / 2f, -cameraHeight / 2f);
        matrix.postRotate(turn(cameraOrientation));
        if (cameraFront) {
            matrix.postScale(-1f, 1f);
        }
        boolean cameraQuarter = turn(cameraOrientation) % 180 != 0;
        boolean streamQuarter = turn(streamOrientation) % 180 != 0;
        float cameraShownWidth = cameraQuarter ? cameraHeight : cameraWidth;
        float cameraShownHeight = cameraQuarter ? cameraWidth : cameraHeight;
        float streamShownWidth = streamQuarter ? streamHeight : streamWidth;
        float streamShownHeight = streamQuarter ? streamWidth : streamHeight;
        float scale = Math.max(streamShownWidth / cameraShownWidth,
                streamShownHeight / cameraShownHeight);
        matrix.postScale(scale, scale);
        if (streamFront) {
            matrix.postScale(-1f, 1f);
        }
        matrix.postRotate(-turn(streamOrientation));
        matrix.postTranslate(streamWidth / 2f, streamHeight / 2f);
        return matrix;
    }

    /** Degrees as a turn from 0 to 270. */
    private static int turn(int degrees) {
        return ((degrees % 360) + 360) % 360;
    }
}
