package com.xlythe.view.camera;

import android.graphics.Bitmap;
import android.graphics.PointF;
import android.media.FaceDetector;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.WorkerThread;

import java.util.ArrayList;
import java.util.List;

/**
 * Finds the faces in an upright picture, for face retouch where the camera has no retouch of its
 * own. The platform's own detector does it, which every release has, so it needs nothing from the
 * app and works on every backend.
 */
interface FaceFinder {
    /** Log tag shared with CameraView. */
    String TAG = CameraView.class.getSimpleName();

    /** The most faces looked for in one picture. */
    int MAX_FACES = 8;

    /**
     * Below this confidence the platform's detector is guessing. Its documentation recommends
     * 0.3 as the least a face worth acting on has.
     */
    float MIN_CONFIDENCE = 0.3f;

    /** An upright face, by the point between its eyes and their distance, in pixels. */
    final class Eyes {
        /** The point between the eyes, across. */
        final float x;
        /** The point between the eyes, down. */
        final float y;
        /** The distance between the eyes. */
        final float distance;

        Eyes(float x, float y, float distance) {
            this.x = x;
            this.y = y;
            this.distance = distance;
        }
    }

    /** The faces in an upright picture, in its pixels, or none. */
    @WorkerThread
    @NonNull
    List<Eyes> find(@NonNull Bitmap upright);

    /** The platform's detector, which wants an RGB 565 picture of an even width. */
    FaceFinder PLATFORM = upright -> {
        List<Eyes> found = new ArrayList<>();
        int width = upright.getWidth() & ~1;
        int height = upright.getHeight();
        if (width < 2 || height < 2) {
            return found;
        }
        Bitmap rgb565 = null;
        try {
            rgb565 = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565);
            new android.graphics.Canvas(rgb565).drawBitmap(upright, 0, 0, null);
            FaceDetector.Face[] faces = new FaceDetector.Face[MAX_FACES];
            int count = new FaceDetector(width, height, MAX_FACES).findFaces(rgb565, faces);
            PointF eyes = new PointF();
            for (int i = 0; i < count; i++) {
                FaceDetector.Face face = faces[i];
                if (face == null || face.confidence() < MIN_CONFIDENCE) {
                    continue;
                }
                face.getMidPoint(eyes);
                found.add(new Eyes(eyes.x, eyes.y, face.eyesDistance()));
            }
        } catch (RuntimeException | LinkageError error) {
            // A device whose detector fails still takes the picture, untouched.
            Log.w(TAG, "The platform's face detector failed", error);
        } finally {
            if (rgb565 != null) {
                rgb565.recycle();
            }
        }
        return found;
    };
}
