package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.exifinterface.media.ExifInterface;

/**
 * Maps points between a picture as it is stored and as it is shown, by its Exif orientation, for
 * the library's photo modes, which find faces and subjects upright and change the stored pixels.
 *
 * <p>Points are given as a share of each side, from 0 to 1, so the two shapes need no sizes.</p>
 */
final class PictureOrientation {
    private PictureOrientation() {}

    /** Whether an orientation turns the picture a quarter turn, swapping its width and height. */
    static boolean swapsSides(int orientation) {
        switch (orientation) {
            case ExifInterface.ORIENTATION_TRANSPOSE:
            case ExifInterface.ORIENTATION_ROTATE_90:
            case ExifInterface.ORIENTATION_TRANSVERSE:
            case ExifInterface.ORIENTATION_ROTATE_270:
                return true;
            default:
                return false;
        }
    }

    /** Where a point of the stored picture is in the picture shown upright, as {u, v}. */
    @NonNull
    static float[] toUpright(int orientation, float u, float v) {
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:
                return new float[] {1 - u, v};
            case ExifInterface.ORIENTATION_ROTATE_180:
                return new float[] {1 - u, 1 - v};
            case ExifInterface.ORIENTATION_FLIP_VERTICAL:
                return new float[] {u, 1 - v};
            case ExifInterface.ORIENTATION_TRANSPOSE:
                return new float[] {v, u};
            case ExifInterface.ORIENTATION_ROTATE_90:
                return new float[] {1 - v, u};
            case ExifInterface.ORIENTATION_TRANSVERSE:
                return new float[] {1 - v, 1 - u};
            case ExifInterface.ORIENTATION_ROTATE_270:
                return new float[] {v, 1 - u};
            default:
                return new float[] {u, v};
        }
    }

    /** Where a point of the picture shown upright is in the stored picture, as {u, v}. */
    @NonNull
    static float[] toStored(int orientation, float u, float v) {
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:
                return new float[] {1 - u, v};
            case ExifInterface.ORIENTATION_ROTATE_180:
                return new float[] {1 - u, 1 - v};
            case ExifInterface.ORIENTATION_FLIP_VERTICAL:
                return new float[] {u, 1 - v};
            case ExifInterface.ORIENTATION_TRANSPOSE:
                return new float[] {v, u};
            case ExifInterface.ORIENTATION_ROTATE_90:
                return new float[] {v, 1 - u};
            case ExifInterface.ORIENTATION_TRANSVERSE:
                return new float[] {1 - v, 1 - u};
            case ExifInterface.ORIENTATION_ROTATE_270:
                return new float[] {1 - v, u};
            default:
                return new float[] {u, v};
        }
    }
}
