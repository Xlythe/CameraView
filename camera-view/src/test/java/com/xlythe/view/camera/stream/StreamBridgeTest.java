package com.xlythe.view.camera.stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.xlythe.view.camera.gl.GlMath;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * Where the bridge reads a new lens's frame for each point of the stream's: the point the stream's
 * header shows there is the point the new lens shows there, so the receiver sees the new lens
 * the right way up.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class StreamBridgeTest {
    private static final float TOLERANCE = 1e-4f;

    /** A lens like the stream's own is read as it is. */
    @Test
    public void theSameLensIsReadAsItIs() {
        VideoRecorder.Geometry back = new VideoRecorder.Geometry(1280, 720, 90, false);
        float[] matrix = StreamBridge.streamToCamera(back, back);
        float[] identity = GlMath.identity();
        for (int i = 0; i < identity.length; i++) {
            assertEquals("entry " + i, identity[i], matrix[i], TOLERANCE);
        }
    }

    /**
     * A front lens, turned the other way and mirrored, shows at each point of the stream what it
     * would show there itself.
     */
    @Test
    public void aFrontLensShowsWhereTheStreamShowsIt() {
        VideoRecorder.Geometry back = new VideoRecorder.Geometry(1280, 720, 90, false);
        VideoRecorder.Geometry front = new VideoRecorder.Geometry(1280, 720, 270, true);
        float[] matrix = StreamBridge.streamToCamera(back, front);
        float[] streamShown = GlMath.asShown(90, false);
        float[] frontShown = GlMath.asShown(270, true);
        for (float s = 0; s <= 1; s += 0.25f) {
            for (float t = 0; t <= 1; t += 0.25f) {
                float[] point = {s, t, 0, 1};
                float[] read = apply(matrix, point);
                assertShowsTheSame(apply(streamShown, point), apply(frontShown, read));
            }
        }
        // The stream's bottom left, shown at its top left, reads the front buffer where the
        // front lens shows its own top left.
        float[] corner = apply(matrix, new float[] {0, 0, 0, 1});
        float[] frontTopLeft = apply(GlMath.invertAffine(frontShown), apply(streamShown,
                new float[] {0, 0, 0, 1}));
        assertShowsTheSame(frontTopLeft, corner);
    }

    /**
     * A lens whose frame is wider than the stream's, as shown, is cropped about its middle to the
     * stream's shape, rather than squeezed.
     */
    @Test
    public void aWiderLensIsCroppedToTheStreamsShape() {
        VideoRecorder.Geometry stream = new VideoRecorder.Geometry(1280, 960, 0, false);
        VideoRecorder.Geometry wide = new VideoRecorder.Geometry(1920, 1080, 0, false);
        float[] matrix = StreamBridge.streamToCamera(stream, wide);
        float[] left = apply(matrix, new float[] {0, 0.5f, 0, 1});
        float[] right = apply(matrix, new float[] {1, 0.5f, 0, 1});
        float shown = (4f / 3f) / (16f / 9f);
        assertEquals("the stream's width takes the middle of the wide frame's",
                shown, right[0] - left[0], TOLERANCE);
        assertEquals(0.5f, (left[0] + right[0]) / 2, TOLERANCE);
        float[] bottom = apply(matrix, new float[] {0.5f, 0, 0, 1});
        float[] top = apply(matrix, new float[] {0.5f, 1, 0, 1});
        assertEquals("and all of its height", 1f, top[1] - bottom[1], TOLERANCE);
    }

    /** A column-major 4x4 matrix applied to a point. */
    private static float[] apply(float[] matrix, float[] point) {
        float[] out = new float[4];
        for (int row = 0; row < 4; row++) {
            for (int column = 0; column < 4; column++) {
                out[row] += matrix[column * 4 + row] * point[column];
            }
        }
        return out;
    }

    private static void assertShowsTheSame(float[] expected, float[] actual) {
        assertTrue("expected (" + expected[0] + ", " + expected[1] + ") but was (" + actual[0]
                + ", " + actual[1] + ")", Math.abs(expected[0] - actual[0]) < TOLERANCE
                && Math.abs(expected[1] - actual[1]) < TOLERANCE);
    }
}
