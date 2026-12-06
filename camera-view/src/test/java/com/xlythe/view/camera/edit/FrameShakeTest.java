package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Measuring how a picture moved between two frames from the frames alone: a shift, a roll and a
 * change of scale, through a crossing subject, a change of exposure and a fast pan.
 */
public class FrameShakeTest {
    /** A frame at the size a 16:9 recording is shrunk to. */
    private static final int WIDTH = 320;
    private static final int HEIGHT = 180;

    /** How close a measured shift has to be, in samples. */
    private static final double SHIFT = 0.15;

    /** How close a measured roll has to be: 0.03°. */
    private static final double ROLL = Math.toRadians(0.03);

    private static final ShakyScene SCENE = new ShakyScene(WIDTH, HEIGHT, 7);

    private static final double[] STILL = {0, 0, 0, 1};

    @Test
    public void aShiftIsMeasuredToAFractionOfASample() {
        assertMeasures(new double[] {3.3, -2.7, 0, 1});
        assertMeasures(new double[] {-0.4, 0.6, 0, 1});
    }

    @Test
    public void aStillCameraMeasuresNoMotion() {
        assertMeasures(STILL);
    }

    /** A fast pan moves the picture further than the full-size search reaches on its own. */
    @Test
    public void aFastPanIsFoundAtHalfSize() {
        assertMeasures(new double[] {17.6, -9.2, 0, 1});
    }

    @Test
    public void aRollIsMeasuredAboutTheMiddle() {
        assertMeasures(new double[] {1.2, 0.8, Math.toRadians(0.6), 1});
        assertMeasures(new double[] {-2, 0, Math.toRadians(-0.3), 1});
    }

    @Test
    public void aChangeOfScaleIsMeasured() {
        double[] measured = assertMeasures(new double[] {0.5, -0.5, 0, 1.01});
        assertEquals(1.01, measured[3], 0.001);
    }

    /** Normalised correlation matches a block whatever the exposure did between the frames. */
    @Test
    public void aChangeOfExposureDoesNotMoveThePicture() {
        double[] moved = {2.4, 1.1, 0, 1};
        float[] later = SCENE.frame(moved);
        for (int i = 0; i < later.length; i++) {
            later[i] = later[i] * 1.3f + 12;
        }
        assertClose(moved, FrameShake.measure(SCENE.frame(STILL), later, WIDTH, HEIGHT));
    }

    /**
     * A subject crossing a quarter of the frame its own way is left out, and the camera's own
     * motion measured from the rest. Blocks that straddle its edge, half moved each way, are
     * harder to tell apart, so the camera is measured a little less closely than without it.
     */
    @Test
    public void aCrossingSubjectDoesNotMoveTheCamera() {
        double[] camera = {-1.6, 0.9, 0, 1};
        float[] before = SCENE.frame(STILL);
        float[] after = SCENE.frame(camera);
        ShakyScene subject = new ShakyScene(WIDTH, HEIGHT, 99);
        float[] subjectBefore = subject.frame(STILL);
        float[] subjectAfter = subject.frame(new double[] {9, 3, 0, 1});
        // The subject fills the middle of the left half of the frame, in both frames.
        for (int y = HEIGHT / 4; y < 3 * HEIGHT / 4; y++) {
            for (int x = WIDTH / 8; x < WIDTH / 2; x++) {
                before[y * WIDTH + x] = subjectBefore[y * WIDTH + x];
                after[y * WIDTH + x] = subjectAfter[y * WIDTH + x];
            }
        }
        assertClose(camera, FrameShake.measure(before, after, WIDTH, HEIGHT), 2 * SHIFT,
                2 * ROLL);
    }

    /** A flat frame, in the dark or of a wall, has nothing to match. */
    @Test
    public void aFlatFrameMeasuresNothing() {
        float[] flat = new float[WIDTH * HEIGHT];
        Arrays.fill(flat, 40);
        assertNull(FrameShake.measure(flat, flat, WIDTH, HEIGHT));
        assertNull(FrameShake.measure(SCENE.frame(STILL), flat, WIDTH, HEIGHT));
    }

    /** Two unrelated pictures, as across a cut, measure nothing rather than a jump. */
    @Test
    public void aCutMeasuresNothing() {
        ShakyScene other = new ShakyScene(WIDTH, HEIGHT, 1234);
        assertNull(FrameShake.measure(SCENE.frame(STILL), other.frame(STILL), WIDTH, HEIGHT));
    }

    /** The fit keeps the blocks that agree, from the median out, and needs enough of them. */
    @Test
    public void theFitLeavesOutBlocksThatDisagree() {
        List<double[]> blocks = new ArrayList<>();
        double[] truth = {1, -2, Math.toRadians(0.5), 1.002};
        for (int y = -60; y <= 60; y += 30) {
            for (int x = -120; x <= 120; x += 40) {
                double[] moved = FrameShake.apply(truth, x, y);
                blocks.add(new double[] {x, y, moved[0] - x, moved[1] - y, 0.9});
            }
        }
        // A third as many again, all moved together some other way.
        int honest = blocks.size();
        for (int i = 0; i < honest / 3; i++) {
            blocks.add(new double[] {-100 + 10 * i, 20, 7, 7, 0.95});
        }
        double[] fitted = FrameShake.fit(blocks, WIDTH, HEIGHT);
        assertNotNull(fitted);
        assertArrayEquals(truth, fitted, 1e-6);

        assertNull("too few to trust",
                FrameShake.fit(blocks.subList(0, FrameShake.MIN_BLOCKS - 1), WIDTH, HEIGHT));
    }

    /** A frame is averaged down so its longer side is the working size, in either orientation. */
    @Test
    public void aFrameIsShrunkToTheWorkingSize() {
        int width = 1280;
        int height = 720;
        int stride = 1300;
        byte[] luma = new byte[stride * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                luma[y * stride + x] = (byte) (x < width / 2 ? 40 : 200);
            }
            // Padding past the picture, which is never read.
            for (int x = width; x < stride; x++) {
                luma[y * stride + x] = (byte) 255;
            }
        }
        int[] size = new int[2];
        float[] shrunk = FrameShake.shrink(luma, width, height, stride, size);
        assertArrayEquals(new int[] {FrameShake.WORKING_SIZE, 180}, size);
        assertEquals(40, shrunk[0], 1e-3);
        assertEquals(200, shrunk[size[0] - 1], 1e-3);
        assertEquals(40, shrunk[size[0] / 2 - 1], 1e-3);

        float[] portrait = FrameShake.shrink(new byte[720 * 1280], 720, 1280, 720, size);
        assertArrayEquals(new int[] {180, FrameShake.WORKING_SIZE}, size);
        assertEquals(180 * FrameShake.WORKING_SIZE, portrait.length);

        FrameShake.shrink(new byte[200 * 100], 200, 100, 200, size);
        assertArrayEquals("a small frame is kept as it is", new int[] {200, 100}, size);
    }

    /** Measures the motion from the scene's first frame to one moved by a similarity. */
    private static double[] assertMeasures(double[] moved) {
        double[] measured = FrameShake.measure(SCENE.frame(STILL), SCENE.frame(moved), WIDTH,
                HEIGHT);
        assertClose(moved, measured);
        return measured;
    }

    private static void assertClose(double[] expected, double[] measured) {
        assertClose(expected, measured, SHIFT, ROLL);
    }

    private static void assertClose(double[] expected, double[] measured, double shift,
            double roll) {
        assertNotNull("measured", measured);
        String what = Arrays.toString(expected) + " measured as " + Arrays.toString(measured);
        assertEquals(what, expected[0], measured[0], shift);
        assertEquals(what, expected[1], measured[1], shift);
        assertEquals(what, expected[2], measured[2], roll);
        assertEquals(what, expected[3], measured[3], 0.002);
    }
}
