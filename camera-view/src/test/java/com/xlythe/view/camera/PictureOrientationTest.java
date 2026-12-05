package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import androidx.exifinterface.media.ExifInterface;

import org.junit.Test;

/** Points between a stored picture and the picture shown upright, for each Exif orientation. */
public class PictureOrientationTest {
    private static final int[] ORIENTATIONS = {
            ExifInterface.ORIENTATION_NORMAL,
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL,
            ExifInterface.ORIENTATION_ROTATE_180,
            ExifInterface.ORIENTATION_FLIP_VERTICAL,
            ExifInterface.ORIENTATION_TRANSPOSE,
            ExifInterface.ORIENTATION_ROTATE_90,
            ExifInterface.ORIENTATION_TRANSVERSE,
            ExifInterface.ORIENTATION_ROTATE_270,
    };

    @Test
    public void eachWayBackUndoesTheWayThere() {
        for (int orientation : ORIENTATIONS) {
            float[] upright = PictureOrientation.toUpright(orientation, 0.2f, 0.7f);
            float[] stored = PictureOrientation.toStored(orientation, upright[0], upright[1]);
            assertArrayEquals("orientation " + orientation, new float[] {0.2f, 0.7f}, stored,
                    1e-6f);
        }
    }

    /** A quarter turn clockwise moves the stored top-left corner to the top-right. */
    @Test
    public void aQuarterTurnMovesTheCorners() {
        assertArrayEquals(new float[] {1, 0},
                PictureOrientation.toUpright(ExifInterface.ORIENTATION_ROTATE_90, 0, 0), 0f);
        assertArrayEquals(new float[] {0, 1},
                PictureOrientation.toUpright(ExifInterface.ORIENTATION_ROTATE_270, 0, 0), 0f);
        assertArrayEquals(new float[] {1, 0},
                PictureOrientation.toUpright(ExifInterface.ORIENTATION_FLIP_HORIZONTAL, 0, 0), 0f);
    }

    @Test
    public void quarterTurnsSwapTheSides() {
        int swapped = 0;
        for (int orientation : ORIENTATIONS) {
            if (PictureOrientation.swapsSides(orientation)) {
                swapped++;
            }
        }
        assertEquals(4, swapped);
    }
}
