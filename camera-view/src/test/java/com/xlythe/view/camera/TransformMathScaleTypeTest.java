package com.xlythe.view.camera;

import static com.xlythe.view.camera.ImageViewPlacement.assertPlaced;
import static org.junit.Assert.assertTrue;

import android.graphics.Matrix;
import android.graphics.RectF;
import android.widget.ImageView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

/** TransformMath places content as ImageView does, for every scale type, held to ImageView. */
@RunWith(RobolectricTestRunner.class)
public class TransformMathScaleTypeTest {
    /**
     * Content and view sizes, as {contentWidth, contentHeight, viewWidth, viewHeight}: larger
     * and smaller than the view each way, odd sizes that leave half pixels for ImageView to
     * round, and content exactly the view's size.
     */
    private static final int[][] SIZES = {
            {640, 480, 300, 400},
            {64, 48, 300, 400},
            {480, 640, 400, 300},
            {1001, 333, 300, 400},
            {301, 199, 300, 400},
            {33, 777, 300, 400},
            {300, 400, 300, 400},
    };

    @Test
    public void scaleTypeIsImageViews() {
        for (ImageView.ScaleType type : ImageView.ScaleType.values()) {
            for (int[] size : SIZES) {
                RectF placed = new RectF(0, 0, size[0], size[1]);
                TransformMath.scaleType(type, size[0], size[1], size[2], size[3])
                        .mapRect(placed);
                assertPlaced(type + " " + size[0] + "x" + size[1] + " in " + size[2] + "x"
                                + size[3],
                        ImageViewPlacement.of(type, size[0], size[1], size[2], size[3]), placed,
                        1e-3f);
            }
        }
    }

    /** A buffer turned upright, or mirrored, is placed by its upright size. */
    @Test
    public void placeTurnsUprightFirst() {
        for (ImageView.ScaleType type : ImageView.ScaleType.values()) {
            for (int rotation : new int[] {0, 90, 180, 270}) {
                for (boolean mirrored : new boolean[] {false, true}) {
                    // A 640x480 buffer, upright 480x640 after a quarter turn.
                    boolean turned = rotation % 180 != 0;
                    int uprightWidth = turned ? 480 : 640;
                    int uprightHeight = turned ? 640 : 480;
                    Matrix matrix = TransformMath.place(new RectF(0, 0, 640, 480), rotation,
                            mirrored, 300, 400, type);
                    RectF placed = new RectF(0, 0, 640, 480);
                    matrix.mapRect(placed);
                    assertPlaced(type + " turned " + rotation + (mirrored ? " mirrored" : ""),
                            ImageViewPlacement.of(type, uprightWidth, uprightHeight, 300, 400),
                            placed, 1e-3f);
                }
            }
        }
    }

    @Test
    public void emptyContentOrViewIsLeftAlone() {
        for (ImageView.ScaleType type : ImageView.ScaleType.values()) {
            assertTrue(TransformMath.scaleType(type, 0, 10, 10, 10).isIdentity());
            assertTrue(TransformMath.scaleType(type, 10, 10, 10, 0).isIdentity());
            assertTrue(TransformMath.place(new RectF(), 0, false, 10, 10, type)
                    .isIdentity());
        }
    }
}
