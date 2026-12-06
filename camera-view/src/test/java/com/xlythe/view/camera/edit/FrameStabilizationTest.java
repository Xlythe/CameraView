package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Locale;

/**
 * Steadying a recording from the motion measured in its frames: the measured motion chained into
 * the picture's path, kept within the crop, and the warp that takes the shake out of it and
 * keeps the pan.
 */
public class FrameStabilizationTest {
    /** 30 frames a second. */
    private static final long FRAME_US = 33_333;

    /** The zoom the crop margin gives. */
    private static final double ZOOM = 1 / (1 - 2 * VideoStabilizer.MARGIN);

    /**
     * The warp from one frame's place on the path to the next's takes each point of the first
     * frame where the measured motion puts it in the second, out to the corners.
     */
    @Test
    public void thePathMovesThePictureAsMeasured() {
        double[] motion = {12.5, -7.25, Math.toRadians(0.4), 1.003};
        double[][] path = FrameStabilizer.path(new double[][] {motion}, 2, 0);
        double[] homography = FrameStabilizer.homography(path[1], path[0], 1, 1920, 1080);
        for (double[] point : new double[][] {{960, 540}, {0, 0}, {1920, 1080}, {1500, 200}}) {
            double[] expected = FrameShake.apply(motion, point[0] - 960, point[1] - 540);
            double[] moved = VideoStabilizer.apply(homography, point[0], point[1]);
            assertNotNull(moved);
            assertEquals(expected[0] + 960, moved[0], 1e-9);
            assertEquals(expected[1] + 540, moved[1], 1e-9);
        }
    }

    /**
     * Motion measured in the picture as the file stores it is turned with the picture where it
     * arrives turned, as a portrait recording does: a stored shift to the right arrives as a
     * shift down, and a roll stays a roll.
     */
    @Test
    public void aTurnedPictureMovesAsItIsTurned() {
        double[] stored = {10, -4, Math.toRadians(0.3), 1};
        assertArrayEquals(new double[] {4, 10, Math.toRadians(0.3), 1},
                FrameStabilizer.turned(stored, 90), 1e-12);
        assertArrayEquals(new double[] {-10, 4, Math.toRadians(0.3), 1},
                FrameStabilizer.turned(stored, 180), 1e-12);
        assertArrayEquals(new double[] {-4, -10, Math.toRadians(0.3), 1},
                FrameStabilizer.turned(stored, 270), 1e-12);
        assertArrayEquals(stored, FrameStabilizer.turned(stored, 0), 0);

        double[][] path = FrameStabilizer.path(new double[][] {stored}, 2, 90);
        assertArrayEquals(new double[] {4, 10, Math.toRadians(0.3), 1}, path[1], 1e-12);
    }

    /** A frame whose motion could not be measured is taken not to have moved. */
    @Test
    public void anUnmeasuredFrameStaysWhereItWas() {
        double[][] path = FrameStabilizer.path(
                new double[][] {{5, 0, 0, 1}, null, {5, 0, 0, 1}}, 4, 0);
        assertArrayEquals(new double[] {5, 0, 0, 1}, path[1], 1e-12);
        assertArrayEquals(path[1], path[2], 0);
        assertArrayEquals(new double[] {10, 0, 0, 1}, path[3], 1e-12);
    }

    /** Similarities chain, and undo, as points moved one after another do. */
    @Test
    public void similaritiesChainAndUndo() {
        double[] first = {3, -2, Math.toRadians(5), 1.1};
        double[] second = {-1, 4, Math.toRadians(-2), 0.95};
        double[] point = {40, 25};
        double[] twice = FrameShake.apply(second, FrameShake.apply(first, point[0], point[1])[0],
                FrameShake.apply(first, point[0], point[1])[1]);
        double[] chained = FrameShake.apply(FrameStabilizer.then(first, second), point[0],
                point[1]);
        assertArrayEquals(twice, chained, 1e-9);
        double[] back = FrameShake.apply(FrameStabilizer.inverse(first),
                FrameShake.apply(first, point[0], point[1])[0],
                FrameShake.apply(first, point[0], point[1])[1]);
        assertArrayEquals(point, back, 1e-9);
    }

    /**
     * A steady camera that stays put needs no pulling back, and one that would crop past the
     * picture is pulled back just far enough to show no edge.
     */
    @Test
    public void theCropStaysWithinThePicture() {
        double[] real = {0, 0, 0, 1};
        double[] near = {20, 10, 0, 1};
        assertSame(near, FrameStabilizer.withinBudget(real, near, ZOOM, 640, 360));

        double[] far = {200, 0, 0, 1};
        double[] kept = FrameStabilizer.withinBudget(real, far, ZOOM, 640, 360);
        assertTrue(VideoStabilizer.covers(
                FrameStabilizer.homography(real, kept, ZOOM, 640, 360), 640, 360));
        // The crop leaves 5% of 640 each side, 32 pixels, for the steady picture to move in.
        assertEquals(32, kept[0], 0.01);
        assertEquals(0, kept[1], 1e-9);
    }

    /**
     * Steadying from known motion takes out a handheld shake, in shift and in roll, and keeps
     * the camera's slow pan.
     */
    @Test
    public void knownShakeIsTakenOutAndThePanKept() {
        int frames = 90;
        double[][] path = shakyPath(frames, 1920 / 320.0);
        double[][] motions = new double[frames - 1][];
        for (int i = 0; i < motions.length; i++) {
            motions[i] = FrameStabilizer.then(FrameStabilizer.inverse(path[i]), path[i + 1]);
        }
        Steadiness steadiness = steadiness(path, FrameStabilizer.homographies(times(frames),
                motions, 0, 1920, 1080), 1920, 1080);
        assertTrue(steadiness.toString(), steadiness.shakeAfter < steadiness.shakeBefore / 8);
        assertTrue(steadiness.toString(), steadiness.rollAfter < steadiness.rollBefore / 8);
        assertEquals(steadiness.toString(), 1, steadiness.panAfter / steadiness.panBefore, 0.15);
    }

    /**
     * The whole of it, on frames: a shaky camera's frames are measured, frame to frame, and the
     * warp worked out from what was measured steadies them as known motion would.
     */
    @Test
    public void shakyFramesAreSteadiedFromWhatTheyShow() {
        int frames = 90;
        int width = 320;
        int height = 180;
        ShakyScene scene = new ShakyScene(width, height, 11);
        double[][] path = shakyPath(frames, 1);
        double[][] motions = new double[frames - 1][];
        float[] previous = scene.frame(path[0]);
        for (int i = 1; i < frames; i++) {
            float[] current = scene.frame(path[i]);
            motions[i - 1] = FrameShake.measure(previous, current, width, height);
            assertNotNull("frame " + i, motions[i - 1]);
            previous = current;
        }
        Steadiness steadiness = steadiness(path, FrameStabilizer.homographies(times(frames),
                motions, 0, width, height), width, height);
        assertTrue(steadiness.toString(), steadiness.shakeAfter < steadiness.shakeBefore / 6);
        assertTrue(steadiness.toString(), steadiness.rollAfter < steadiness.rollBefore / 6);
        assertEquals(steadiness.toString(), 1, steadiness.panAfter / steadiness.panBefore, 0.15);
    }

    /**
     * Where a handheld camera's picture is at each frame, from the first, as a similarity: a pan
     * of 15 samples a second at the working size, with shake in both directions and in roll.
     *
     * @param scale how many pixels to a sample of the working size
     */
    private static double[][] shakyPath(int frames, double scale) {
        double[][] path = new double[frames][];
        for (int i = 0; i < frames; i++) {
            double t = i * FRAME_US / 1e6;
            double x = -0.5 * i + 4 * Math.sin(2 * Math.PI * 4.3 * t)
                    + 2.5 * Math.sin(2 * Math.PI * 7.1 * t + 1);
            double y = 3 * Math.sin(2 * Math.PI * 5.2 * t + 0.5);
            double roll = Math.toRadians(0.4) * Math.sin(2 * Math.PI * 3.7 * t);
            path[i] = new double[] {x * scale, y * scale, roll, 1};
        }
        return path;
    }

    private static long[] times(int frames) {
        long[] times = new long[frames];
        for (int i = 0; i < frames; i++) {
            times[i] = i * FRAME_US;
        }
        return times;
    }

    /**
     * How steady the output is: for each frame, which point of the first frame its middle shows,
     * and the angle of a line across it. The shake is the root mean square of the second
     * differences of where the middle points, frame to frame, and the roll that of the angle;
     * the pan is how far the middle moved from the second quarter of the recording to the third.
     *
     * @param path where each frame's picture is, from the first frame's
     * @param homographies the warp of each frame
     */
    private static Steadiness steadiness(double[][] path, double[][] homographies, int width,
            int height) {
        double[][] before = shown(path, null, width, height);
        double[][] after = shown(path, homographies, width, height);
        Steadiness steadiness = new Steadiness();
        steadiness.shakeBefore = jitter(before, 0, 1);
        steadiness.shakeAfter = jitter(after, 0, 1);
        steadiness.rollBefore = jitter(before, 2, 2);
        steadiness.rollAfter = jitter(after, 2, 2);
        steadiness.panBefore = pan(before);
        steadiness.panAfter = pan(after);
        return steadiness;
    }

    /**
     * For each frame, the point of the first frame, from its middle, that the output's middle
     * shows, and the angle of the line from there to a point a quarter of the width right.
     *
     * @param homographies the warp of each frame, or null for the frames as they are
     */
    private static double[][] shown(double[][] path, double[][] homographies, int width,
            int height) {
        double[][] shown = new double[path.length][];
        for (int i = 0; i < path.length; i++) {
            double[] middle = {width / 2.0, height / 2.0};
            double[] right = {width * 3 / 4.0, height / 2.0};
            if (homographies != null) {
                middle = VideoStabilizer.apply(homographies[i], middle[0], middle[1]);
                right = VideoStabilizer.apply(homographies[i], right[0], right[1]);
                assertNotNull(middle);
                assertNotNull(right);
            }
            double[] undo = FrameStabilizer.inverse(path[i]);
            double[] a = FrameShake.apply(undo, middle[0] - width / 2.0, middle[1] - height / 2.0);
            double[] b = FrameShake.apply(undo, right[0] - width / 2.0, right[1] - height / 2.0);
            shown[i] = new double[] {a[0], a[1], Math.atan2(b[1] - a[1], b[0] - a[0])};
        }
        return shown;
    }

    /** The root mean square of the second differences of some of each row's values. */
    private static double jitter(double[][] rows, int from, int to) {
        double sum = 0;
        int count = 0;
        for (int i = 1; i < rows.length - 1; i++) {
            for (int k = from; k <= to; k++) {
                double second = rows[i + 1][k] - 2 * rows[i][k] + rows[i - 1][k];
                sum += second * second;
                count++;
            }
        }
        return Math.sqrt(sum / count);
    }

    /**
     * How far the middle moved between the means of the second quarter of the frames and of the
     * third: away from the ends, where a smoothing that cannot see past them lags the pan.
     */
    private static double pan(double[][] rows) {
        int quarter = rows.length / 4;
        double[] second = new double[2];
        double[] third = new double[2];
        for (int i = 0; i < quarter; i++) {
            for (int k = 0; k < 2; k++) {
                second[k] += rows[quarter + i][k] / quarter;
                third[k] += rows[2 * quarter + i][k] / quarter;
            }
        }
        return Math.hypot(third[0] - second[0], third[1] - second[1]);
    }

    /** How steady a recording is before and after, as {@link #steadiness} measures it. */
    private static final class Steadiness {
        /** The shake of the middle, in pixels a frame squared. */
        double shakeBefore;
        double shakeAfter;
        /** The shake in roll, in radians a frame squared. */
        double rollBefore;
        double rollAfter;
        /** How far the middle moved over the recording, in pixels. */
        double panBefore;
        double panAfter;

        @Override
        public String toString() {
            return String.format(Locale.US, "shake %.3f -> %.3f px, roll %.5f -> %.5f rad,"
                    + " pan %.1f -> %.1f px", shakeBefore, shakeAfter, rollBefore, rollAfter,
                    panBefore, panAfter);
        }
    }
}
