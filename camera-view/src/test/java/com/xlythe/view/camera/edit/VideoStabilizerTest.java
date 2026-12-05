package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.xlythe.view.camera.RecordedMotion;

import org.junit.Test;

/**
 * The maths of steadying a recording from its gyroscope: integrating the readings into the
 * camera's path, smoothing it, keeping it within the crop, and the homography that warps each
 * frame.
 */
public class VideoStabilizerTest {
    /** A 1920 by 1080 picture's focal length at 27 mm in 35 mm terms, in pixels. */
    private static final double FOCAL = VideoStabilizer.focalLengthPixels(27, 1920, 1080);

    /** The zoom the crop margin gives. */
    private static final double ZOOM = 1 / (1 - 2 * VideoStabilizer.MARGIN);

    private static final double[] IDENTITY = {1, 0, 0, 0};

    // ---------- Integration ----------

    @Test
    public void aSteadyTurnIntegratesToItsAngle() {
        // Half a radian a second about y for a second, at 200 readings a second.
        long[] times = new long[201];
        double[][] rates = new double[201][];
        for (int i = 0; i < times.length; i++) {
            times[i] = i * 5_000L;
            rates[i] = new double[] {0, 0.5, 0};
        }
        double[][] path = VideoStabilizer.integrate(times, rates, 1);
        assertArrayEquals(IDENTITY, path[0], 0);
        assertArrayEquals(new double[] {0, 0.5, 0}, VideoStabilizer.log(path[200]), 1e-9);
        assertArrayEquals(new double[] {0, 0.25, 0}, VideoStabilizer.log(path[100]), 1e-9);

        // Slow motion at eight times spreads the same readings over eight seconds of movie.
        long[] stretched = new long[times.length];
        for (int i = 0; i < times.length; i++) {
            stretched[i] = times[i] * 8;
        }
        assertArrayEquals(new double[] {0, 0.5, 0},
                VideoStabilizer.log(VideoStabilizer.integrate(stretched, rates, 8)[200]), 1e-9);
    }

    @Test
    public void turnsComposeAboutTheCamerasOwnAxes() {
        // A quarter turn about z, then a quarter turn about the camera's new x.
        long[] times = {0, 1_000_000, 1_000_001, 2_000_001};
        double[][] rates = {
                {0, 0, Math.PI / 2}, {0, 0, Math.PI / 2},
                {Math.PI / 2, 0, 0}, {Math.PI / 2, 0, 0}};
        double[] end = VideoStabilizer.integrate(times, rates, 1)[3];
        double[] matrix = VideoStabilizer.matrix(end);
        // The camera's x first turned to where y was, then stayed, as the turn was about it.
        assertArrayEquals(new double[] {0, 1, 0}, column(matrix, 0), 1e-5);
        // Its z, out of the lens, turned about that x from z to where -y had gone, which is x.
        assertArrayEquals(new double[] {1, 0, 0}, column(matrix, 2), 1e-5);
    }

    @Test
    public void anOrientationBetweenReadingsIsInterpolated() {
        long[] times = {0, 10_000};
        double[][] path = {IDENTITY, VideoStabilizer.exp(new double[] {0, 0, 0.2})};
        double[][] at = VideoStabilizer.orientationsAt(times, path,
                new long[] {-5_000, 2_500, 10_000, 20_000});
        assertArrayEquals(IDENTITY, at[0], 1e-12);
        assertArrayEquals(new double[] {0, 0, 0.05}, VideoStabilizer.log(at[1]), 1e-9);
        assertArrayEquals(new double[] {0, 0, 0.2}, VideoStabilizer.log(at[2]), 1e-9);
        assertArrayEquals(new double[] {0, 0, 0.2}, VideoStabilizer.log(at[3]), 1e-9);
    }

    @Test
    public void aFrameIsTakenHalfAnIntervalAfterItsExposureStarts() {
        // 30 frames a second with one dropped: the usual interval stands.
        long[] frames = {0, 33_333, 66_667, 133_333, 166_667};
        assertArrayEquals(new long[] {16_667, 50_000, 83_334, 150_000, 183_334},
                VideoStabilizer.exposureTimesUs(frames));
        assertArrayEquals(new long[] {5}, VideoStabilizer.exposureTimesUs(new long[] {5}));
    }

    // ---------- Smoothing ----------

    @Test
    public void smoothingTakesOutTheShakeAndKeepsThePan() {
        // Ten seconds at 30 frames a second: a pan of 0.1 radians a second about y, and an
        // 8 Hz shake of 0.02 radians about x and y.
        int frames = 300;
        long[] times = new long[frames];
        double[][] path = new double[frames][];
        for (int i = 0; i < frames; i++) {
            times[i] = i * 33_333L;
            double seconds = times[i] / 1e6;
            double shake = 0.02 * Math.sin(2 * Math.PI * 8 * seconds);
            path[i] = VideoStabilizer.exp(new double[] {shake, 0.1 * seconds + shake, 0});
        }
        double[][] smoothed = VideoStabilizer.smooth(times, path, 1, 0.4);
        // Away from the ends, the steady camera follows the pan within a thousandth of a radian.
        for (int i = 60; i < frames - 60; i++) {
            double[] turn = VideoStabilizer.log(smoothed[i]);
            assertEquals(0.1 * times[i] / 1e6, turn[1], 1e-3);
            assertEquals(0, turn[0], 1e-3);
        }
        assertTrue(meanStep(smoothed, 60, frames - 60) < 0.2 * meanStep(path, 60, frames - 60));
        // A camera that holds still stays still.
        double[][] still = new double[frames][];
        for (int i = 0; i < frames; i++) {
            still[i] = VideoStabilizer.exp(new double[] {0.1, 0, 0});
        }
        for (double[] orientation : VideoStabilizer.smooth(times, still, 1, 0.4)) {
            assertArrayEquals(new double[] {0.1, 0, 0}, VideoStabilizer.log(orientation), 1e-9);
        }
    }

    // ---------- The warp ----------

    @Test
    public void aSteadyCameraOnTheRealOneOnlyZoomsIntoTheCrop() {
        double[] h = VideoStabilizer.homography(IDENTITY, IDENTITY, FOCAL, ZOOM, 1920, 1080);
        assertArrayEquals(new double[] {960, 540}, VideoStabilizer.apply(h, 960, 540), 1e-9);
        // The corner of the output is the corner of the 90% crop.
        assertArrayEquals(new double[] {96, 54}, VideoStabilizer.apply(h, 0, 0), 1e-9);
        assertArrayEquals(new double[] {1824, 1026}, VideoStabilizer.apply(h, 1920, 1080), 1e-9);
        assertTrue(VideoStabilizer.covers(h, 1920, 1080));
    }

    @Test
    public void aCameraThatTurnedRightIsReadFromTheLeft() {
        // The real camera turned 1 degree to the right, about y; the scene moved left in its
        // picture, so the steady picture's centre is found left of the real one's.
        double angle = Math.toRadians(1);
        double[] real = VideoStabilizer.exp(new double[] {0, angle, 0});
        double[] h = VideoStabilizer.homography(real, IDENTITY, FOCAL, ZOOM, 1920, 1080);
        double[] centre = VideoStabilizer.apply(h, 960, 540);
        assertEquals(960 - FOCAL * Math.tan(angle), centre[0], 1e-6);
        assertEquals(540, centre[1], 1e-6);
        // Turned down, about x, it is read from above.
        real = VideoStabilizer.exp(new double[] {-angle, 0, 0});
        centre = VideoStabilizer.apply(
                VideoStabilizer.homography(real, IDENTITY, FOCAL, ZOOM, 1920, 1080), 960, 540);
        assertEquals(960, centre[0], 1e-6);
        assertEquals(540 - FOCAL * Math.tan(angle), centre[1], 1e-6);
        // Rolled clockwise about z, out of the lens, the scene turned the other way in the
        // picture, so a point right of centre is read from above the real picture's right.
        real = VideoStabilizer.exp(new double[] {0, 0, angle});
        double[] right = VideoStabilizer.apply(
                VideoStabilizer.homography(real, IDENTITY, FOCAL, 1, 1920, 1080), 1460, 540);
        assertEquals(960 + 500 * Math.cos(angle), right[0], 1e-6);
        assertEquals(540 - 500 * Math.sin(angle), right[1], 1e-6);
    }

    @Test
    public void aCorrectionPastTheCropIsPulledBackJustInside() {
        // Half a degree fits in a 5% margin; ten degrees does not.
        double[] small = VideoStabilizer.exp(new double[] {0, Math.toRadians(0.5), 0});
        assertSame(small, VideoStabilizer.withinBudget(IDENTITY, small, FOCAL, ZOOM, 1920, 1080));

        double[] large = VideoStabilizer.exp(new double[] {0, Math.toRadians(10), 0});
        assertFalse(VideoStabilizer.covers(
                VideoStabilizer.homography(IDENTITY, large, FOCAL, ZOOM, 1920, 1080), 1920, 1080));
        double[] within = VideoStabilizer.withinBudget(IDENTITY, large, FOCAL, ZOOM, 1920, 1080);
        assertNotSame(large, within);
        assertTrue(VideoStabilizer.covers(
                VideoStabilizer.homography(IDENTITY, within, FOCAL, ZOOM, 1920, 1080), 1920, 1080));
        // Pulled back along the same turn, to where the crop's edge meets the picture's: turned
        // right, the steady picture's right edge reaches the real one's.
        double[] turn = VideoStabilizer.log(within);
        assertEquals(0, turn[0], 1e-9);
        assertEquals(0, turn[2], 1e-9);
        assertTrue(turn[1] > 0 && turn[1] < Math.toRadians(10));
        double[] edge = VideoStabilizer.apply(
                VideoStabilizer.homography(IDENTITY, within, FOCAL, ZOOM, 1920, 1080), 1920, 540);
        assertEquals(1920, edge[0], 0.5);
    }

    @Test
    public void aSteadyPathNeverShowsAnEdge() {
        // A hand shaking 2 degrees at 3 Hz about every axis, past what a 5% crop can take out.
        int frames = 150;
        long[] times = new long[frames];
        double[][] real = new double[frames][];
        for (int i = 0; i < frames; i++) {
            times[i] = i * 33_333L;
            double shake = Math.toRadians(2) * Math.sin(2 * Math.PI * 3 * times[i] / 1e6);
            real[i] = VideoStabilizer.exp(new double[] {shake, shake, shake / 2});
        }
        double[][] steady = VideoStabilizer.steadyPath(times, real, 1, FOCAL, ZOOM, 1920, 1080);
        for (int i = 0; i < frames; i++) {
            assertTrue("frame " + i, VideoStabilizer.covers(VideoStabilizer.homography(
                    real[i], steady[i], FOCAL, ZOOM, 1920, 1080), 1920, 1080));
        }
        // What the crop leaves room for is still taken out.
        assertTrue(meanStep(steady, 0, frames) < 0.5 * meanStep(real, 0, frames));
    }

    @Test
    public void aMirroredPictureTurnsTheOtherWayAboutYAndZ() {
        // A mirrored picture's homography is the unmirrored one's, mirrored across the width.
        double[] stored = {0.3, -0.2, 0.4};
        double[] real = VideoStabilizer.exp(stored);
        double[] mirroredReal = VideoStabilizer.exp(VideoStabilizer.arrivalRates(stored, 0, true));
        double[] h = VideoStabilizer.homography(real, IDENTITY, 1000, 1, 1920, 1080);
        double[] mirrored = VideoStabilizer.homography(mirroredReal, IDENTITY, 1000, 1, 1920,
                1080);
        for (double[] point : new double[][] {{100, 200}, {1500, 900}, {960, 10}}) {
            double[] unmirrored = VideoStabilizer.apply(h, 1920 - point[0], point[1]);
            double[] expected = {1920 - unmirrored[0], unmirrored[1]};
            assertArrayEquals(expected, VideoStabilizer.apply(mirrored, point[0], point[1]),
                    1e-6);
        }
        // A picture that arrives a quarter turn clockwise has the stored y as its -x.
        assertArrayEquals(new double[] {-2, 1, 3},
                VideoStabilizer.arrivalRates(new double[] {1, 2, 3}, 90, false), 0);
        assertArrayEquals(new double[] {1, 2, 3},
                VideoStabilizer.arrivalRates(new double[] {1, 2, 3}, 360, false), 0);
    }

    @Test
    public void theTextureHomographyIsThePixelOneWithYUp() {
        // Shifting the picture 10 pixels right and 20 down reads 10/1920 right, 20/1080 lower.
        double[] shift = {1, 0, 10, 0, 1, 20, 0, 0, 1};
        float[] texture = VideoStabilizer.textureHomography(shift, 1920, 1080);
        // Column by column: the last column is the translation.
        assertEquals(10 / 1920f, texture[6], 1e-6);
        assertEquals(-20 / 1080f, texture[7], 1e-6);
        assertEquals(1, texture[0], 1e-6);
        assertEquals(1, texture[4], 1e-6);
        assertEquals(1, texture[8], 1e-6);
        assertArrayEquals(new float[] {1, 0, 0, 0, 1, 0, 0, 0, 1},
                VideoStabilizer.textureHomography(new double[] {1, 0, 0, 0, 1, 0, 0, 0, 1},
                        640, 480), 1e-6f);
    }

    @Test
    public void theFocalLengthInPixelsScalesWithTheDiagonal() {
        assertEquals(27 * Math.hypot(1920, 1080) / Math.hypot(36, 24), FOCAL, 1e-9);
        assertEquals(2 * FOCAL, VideoStabilizer.focalLengthPixels(54, 1920, 1080), 1e-9);
    }

    @Test
    public void aRecordingsFramesEachGetAHomography() {
        // Two seconds of a hand shaking about y at 6 Hz, at 200 readings and 30 frames a second.
        long[] gyroTimes = new long[400];
        double[][] gyro = new double[400][];
        for (int i = 0; i < gyroTimes.length; i++) {
            gyroTimes[i] = i * 5_000L;
            gyro[i] = new double[] {0, 0.3 * Math.cos(2 * Math.PI * 6 * gyroTimes[i] / 1e6), 0};
        }
        long[] frameTimes = new long[60];
        for (int i = 0; i < frameTimes.length; i++) {
            frameTimes[i] = 10_000L + i * 33_333L;
        }
        RecordedMotion motion = RecordedMotion.of(gyroTimes, gyro, frameTimes, 1, 1280, 720, 90,
                27, false, false);
        double[][] homographies = VideoStabilizer.homographies(motion, 90, 720, 1280, 0, 1);
        assertEquals(60, homographies.length);
        double shift = 0;
        for (double[] h : homographies) {
            assertNotNull(h);
            assertTrue(VideoStabilizer.covers(h, 720, 1280));
            // Turned a quarter, the stored picture's turn about y moves the arriving one's centre
            // up and down.
            double[] centre = VideoStabilizer.apply(h, 360, 640);
            assertEquals(360, centre[0], 1e-6);
            shift = Math.max(shift, Math.abs(centre[1] - 640));
        }
        assertTrue(shift > 1);
    }

    @Test
    public void eachRowIsTurnedAsTheSensorReadItOut() {
        // A steady turn to the right at half a radian a second, with 30 ms to read a frame out.
        long[] gyroTimes = new long[400];
        double[][] gyro = new double[400][];
        for (int i = 0; i < gyroTimes.length; i++) {
            gyroTimes[i] = i * 5_000L;
            gyro[i] = new double[] {0, 0.5, 0};
        }
        long[] frameTimes = new long[30];
        for (int i = 0; i < frameTimes.length; i++) {
            frameTimes[i] = 500_000L + i * 33_333L;
        }
        RecordedMotion motion = RecordedMotion.of(gyroTimes, gyro, frameTimes, 1, 1920, 1080, 0,
                27, false, false, 30_000, 0);
        double[][][] rows = VideoStabilizer.rowHomographies(motion, 0, 1920, 1080, 0, 1);
        assertEquals(30, rows.length);
        for (double[][] frame : rows) {
            assertTrue(VideoStabilizer.covers(frame[0], 1920, 1080));
            assertTrue(VideoStabilizer.covers(frame[1], 1920, 1080));
            // Read 30 ms later, the last row saw the camera turned further right, so the scene
            // it shows sits further left: f tan(0.015) to the left of where the first row has it.
            double first = VideoStabilizer.apply(frame[0], 960, 540)[0];
            double last = VideoStabilizer.apply(frame[1], 960, 540)[0];
            assertEquals(-FOCAL * Math.tan(0.015), last - first, 0.05);
        }
        // Without a readout, every row is the frame's.
        RecordedMotion global = RecordedMotion.of(gyroTimes, gyro, frameTimes, 1, 1920, 1080, 0,
                27, false, false);
        for (double[][] frame : VideoStabilizer.rowHomographies(global, 0, 1920, 1080, 0, 1)) {
            assertArrayEquals(frame[0], frame[1], 0);
        }
    }

    @Test
    public void theReadoutRunsDownTheSensorsOwnPicture() {
        // Stored as the sensor gives it and arriving so: down the picture, against texture v.
        assertArrayEquals(new float[] {0, -1, 1}, VideoStabilizer.readoutAxis(0, false, 0), 0);
        // Stored turned a half turn: up it.
        assertArrayEquals(new float[] {0, 1, 0}, VideoStabilizer.readoutAxis(180, false, 0), 0);
        // Stored as the sensor gives it, a quarter turn from upright, which media3 stands
        // upright on the way in: the sensor's top is now on the right, so right to left.
        assertArrayEquals(new float[] {-1, 0, 1}, VideoStabilizer.readoutAxis(0, false, 90), 0);
        // Stored upright by the recorder, a quarter turn from the sensor's: the same.
        assertArrayEquals(new float[] {-1, 0, 1}, VideoStabilizer.readoutAxis(90, false, 0), 0);
        // Mirrored across its width, a picture turned that way reads left to right.
        assertArrayEquals(new float[] {1, 0, 0}, VideoStabilizer.readoutAxis(90, true, 0), 0);
        // Mirroring leaves a readout down the picture as it is.
        assertArrayEquals(new float[] {0, -1, 1}, VideoStabilizer.readoutAxis(0, true, 0), 0);
    }

    // ---------- Optical stabilisation ----------

    @Test
    public void aMovedOpticalCentreMovesTheRealPicture() {
        double[] h = VideoStabilizer.homography(IDENTITY, IDENTITY, FOCAL, 1, 1920, 1080,
                new double[] {12, -7});
        assertArrayEquals(new double[] {972, 533}, VideoStabilizer.apply(h, 960, 540), 1e-9);
        assertArrayEquals(new double[] {12, -7}, VideoStabilizer.apply(h, 0, 0), 1e-9);
        // No shift is the homography as it was.
        assertArrayEquals(VideoStabilizer.homography(IDENTITY, IDENTITY, FOCAL, ZOOM, 1920, 1080),
                VideoStabilizer.homography(IDENTITY, IDENTITY, FOCAL, ZOOM, 1920, 1080,
                        new double[] {0, 0}), 0);
    }

    @Test
    public void theLensShiftsAreInterpolatedTurnedAndScaledToThePictureAsItArrives() {
        RecordedMotion motion = RecordedMotion.of(new long[] {0, 1_000_000},
                new double[][] {{0, 0, 0}, {0, 0, 0}}, new long[] {1_000, 1_100},
                new double[][] {{4, 2}, {8, 6}}, new long[] {0, 33_333}, 1, 1920, 1080, 90, 27,
                false, false, 0, 0);
        // As stored: held before the first and after the last, and between them a blend.
        double[][] stored = VideoStabilizer.lensShiftsAt(motion,
                new long[] {0, 1_000, 1_050, 1_100, 5_000}, 0, 1920, 1080);
        assertArrayEquals(new double[] {4, 2}, stored[0], 1e-9);
        assertArrayEquals(new double[] {4, 2}, stored[1], 1e-9);
        assertArrayEquals(new double[] {6, 4}, stored[2], 1e-9);
        assertArrayEquals(new double[] {8, 6}, stored[3], 1e-9);
        assertArrayEquals(new double[] {8, 6}, stored[4], 1e-9);
        // Stood upright on the way in, a quarter turn clockwise, at half the size: what was to
        // the right is down, and what was down is to the left.
        double[][] arriving = VideoStabilizer.lensShiftsAt(motion, new long[] {1_050}, 90, 540,
                960);
        assertArrayEquals(new double[] {-2, 3}, arriving[0], 1e-9);
        // A recording that says nothing of its lens is not moved.
        RecordedMotion none = RecordedMotion.of(new long[] {0, 1_000_000},
                new double[][] {{0, 0, 0}, {0, 0, 0}}, new long[] {0, 33_333}, 1, 1920, 1080, 0,
                27, false, false);
        assertArrayEquals(new double[] {0, 0},
                VideoStabilizer.lensShiftsAt(none, new long[] {1_050}, 0, 1920, 1080)[0], 0);
    }

    @Test
    public void eachRowTakesOffWhatTheLensSteadied() {
        // A still camera whose lens moved its optical centre 10 pixels right, then 30.
        long[] gyroTimes = new long[400];
        double[][] gyro = new double[400][];
        for (int i = 0; i < gyroTimes.length; i++) {
            gyroTimes[i] = i * 5_000L;
            gyro[i] = new double[] {0, 0, 0};
        }
        long[] frameTimes = new long[30];
        for (int i = 0; i < frameTimes.length; i++) {
            frameTimes[i] = 500_000L + i * 33_333L;
        }
        long[] shiftTimes = {0, 2_000_000};
        double[][] shifts = {{10, 0}, {30, 0}};
        RecordedMotion motion = RecordedMotion.of(gyroTimes, gyro, shiftTimes, shifts,
                frameTimes, 1, 1920, 1080, 0, 27, false, false, 30_000, 0);
        // The gyroscope's offset from the frames leaves the lens, stamped on the frames' clock,
        // where it was.
        double[][][] rows = VideoStabilizer.rowHomographies(motion, 0, 1920, 1080, 20_000, 1);
        for (int i = 0; i < rows.length; i++) {
            // Each row's exposure, as the stabiliser takes it: half a frame interval in, less
            // and plus half the readout.
            long exposure = VideoStabilizer.exposureTimesUs(frameTimes)[i];
            double first = 10 + 20 * (exposure - 15_000) / 2e6;
            double last = 10 + 20 * (exposure + 15_000) / 2e6;
            assertEquals(960 + first, VideoStabilizer.apply(rows[i][0], 960, 540)[0], 1e-6);
            assertEquals(960 + last, VideoStabilizer.apply(rows[i][1], 960, 540)[0], 1e-6);
            assertEquals(540, VideoStabilizer.apply(rows[i][0], 960, 540)[1], 1e-6);
            assertTrue(VideoStabilizer.covers(rows[i][0], 1920, 1080));
            assertTrue(VideoStabilizer.covers(rows[i][1], 1920, 1080));
        }
        // Without the lens's shifts, a still camera is left where it is.
        RecordedMotion still = RecordedMotion.of(gyroTimes, gyro, frameTimes, 1, 1920, 1080, 0,
                27, false, false, 30_000, 0);
        for (double[][] frame : VideoStabilizer.rowHomographies(still, 0, 1920, 1080, 20_000,
                1)) {
            assertArrayEquals(new double[] {960, 540}, VideoStabilizer.apply(frame[0], 960, 540),
                    1e-6);
        }
        // The whole-frame warp moves the same way.
        double[][] whole = VideoStabilizer.homographies(motion, 0, 1920, 1080, 0, 1);
        long exposure = VideoStabilizer.exposureTimesUs(frameTimes)[0];
        assertEquals(960 + 10 + 20 * exposure / 2e6, VideoStabilizer.apply(whole[0], 960, 540)[0],
                1e-6);
    }

    /** The mean turn from each orientation to the next, in radians. */
    private static double meanStep(double[][] path, int from, int to) {
        double sum = 0;
        for (int i = from + 1; i < to; i++) {
            double[] turn = VideoStabilizer.log(VideoStabilizer.multiply(
                    VideoStabilizer.conjugate(path[i - 1]), path[i]));
            sum += Math.sqrt(turn[0] * turn[0] + turn[1] * turn[1] + turn[2] * turn[2]);
        }
        return sum / (to - from - 1);
    }

    /** A column of a row-by-row 3 by 3 matrix. */
    private static double[] column(double[] matrix, int column) {
        return new double[] {matrix[column], matrix[3 + column], matrix[6 + column]};
    }
}
