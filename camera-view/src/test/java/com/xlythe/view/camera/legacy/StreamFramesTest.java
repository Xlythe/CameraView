package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.graphics.Matrix;
import android.graphics.RectF;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * How the old API draws a new lens's preview frames into a stream that started on another: turned,
 * mirrored and scaled so the stream's receiver shows them as the new lens would.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class StreamFramesTest {
    private static final float TOLERANCE = 0.01f;

    @Test
    public void aLikeLensIsDrawnAsItIs() {
        assertTrue(StreamFrames.toStream(640, 480, 90, false, 640, 480, 90, false).isIdentity());
    }

    /**
     * A front lens turned the other way into a stream from a back lens comes out mirrored left
     * to right in the stream's frame: turned half round and mirrored as the receiver shows it,
     * which the half turn between the two lenses undoes.
     */
    @Test
    public void aFrontLensIntoABackStreamIsMirrored() {
        Matrix matrix = StreamFrames.toStream(640, 480, 270, true, 640, 480, 90, false);
        assertMapsTo(matrix, 0, 0, 640, 0);
        assertMapsTo(matrix, 640, 480, 0, 480);
        assertMapsTo(matrix, 320, 240, 320, 240);
    }

    /** A larger frame of another shape is scaled about the middle to cover the stream's. */
    @Test
    public void aLargerFrameCoversTheStreams() {
        Matrix matrix = StreamFrames.toStream(1280, 720, 90, false, 640, 480, 90, false);
        assertMapsTo(matrix, 640, 360, 320, 240);
        RectF covered = new RectF(0, 0, 1280, 720);
        matrix.mapRect(covered);
        assertTrue("covers the stream's frame: " + covered,
                covered.left <= TOLERANCE && covered.top <= TOLERANCE
                        && covered.right >= 640 - TOLERANCE && covered.bottom >= 480 - TOLERANCE);
        assertEquals("fills its height exactly", 480, covered.height(), TOLERANCE);
    }

    private static void assertMapsTo(Matrix matrix, float x, float y, float toX, float toY) {
        float[] point = {x, y};
        matrix.mapPoints(point);
        assertEquals("x of (" + x + ", " + y + ")", toX, point[0], TOLERANCE);
        assertEquals("y of (" + x + ", " + y + ")", toY, point[1], TOLERANCE);
    }
}
