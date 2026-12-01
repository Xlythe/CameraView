package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Random;

/**
 * Matching a recording's gyroscope against the motion in its frames: the offset and lens are
 * found from synthetic shakes, a weak or out-of-reach match is not trusted, and the motion in
 * the frames is measured by phase correlation.
 */
public class MotionSyncTest {
    /** The focal length assumed, in pixels. */
    private static final double FOCAL = 1000;

    /** Ten seconds of a hand shaking at 2 to 8 Hz, read 200 times a second. */
    private static final long[] GYRO_TIMES = new long[2000];
    private static final double[][] RATES = new double[2000][];

    static {
        Random random = new Random(125);
        double[][] phases = new double[3][4];
        for (double[] axis : phases) {
            for (int k = 0; k < axis.length; k++) {
                axis[k] = random.nextDouble() * 2 * Math.PI;
            }
        }
        double[] hertz = {2.1, 3.7, 5.3, 7.9};
        for (int i = 0; i < GYRO_TIMES.length; i++) {
            GYRO_TIMES[i] = i * 5_000L;
            double seconds = GYRO_TIMES[i] / 1e6;
            RATES[i] = new double[3];
            for (int axis = 0; axis < 3; axis++) {
                for (int k = 0; k < hertz.length; k++) {
                    RATES[i][axis] += 0.15 * Math.sin(2 * Math.PI * hertz[k] * seconds
                            + phases[axis][k]);
                }
            }
        }
    }

    /** Frames 30 times a second through the middle of those ten seconds, as exposed. */
    private static long[] frames() {
        long[] frames = new long[240];
        for (int i = 0; i < frames.length; i++) {
            frames[i] = 1_000_000L + i * 33_333L + 16_667L;
        }
        return frames;
    }

    /** The motion a picture with a focal length shows, out of step by an offset, with noise. */
    private static double[][] shifts(double[][] path, long[] frames, long offsetUs, double focal,
            double noise) {
        double[] predicted = MotionSync.predict(GYRO_TIMES, path, frames, frames.length - 1,
                offsetUs, focal);
        Random random = new Random(159);
        double[][] shifts = new double[frames.length - 1][];
        for (int i = 0; i < shifts.length; i++) {
            shifts[i] = new double[] {predicted[2 * i] + noise * random.nextGaussian(),
                    predicted[2 * i + 1] + noise * random.nextGaussian()};
        }
        return shifts;
    }

    @Test
    public void theOffsetAndTheLensAreFoundFromTheFrames() {
        double[][] path = VideoStabilizer.integrate(GYRO_TIMES, RATES, 1);
        long[] frames = frames();
        // The track is 23 ms out, and the picture's lens is half as long again as assumed.
        MotionSync.Result result = MotionSync.match(GYRO_TIMES, path, frames,
                shifts(path, frames, 23_000, 1.5 * FOCAL, 0.5), FOCAL);
        assertTrue(result.toString(), result.trusted);
        assertNull(result.reason);
        assertEquals(23_000, result.offsetUs, 1_000);
        assertTrue(result.confidence > 0.95);
        assertEquals(1.5, result.lensRatio, 0.05);
        // Either way.
        result = MotionSync.match(GYRO_TIMES, path, frames,
                shifts(path, frames, -41_000, FOCAL, 0.5), FOCAL);
        assertTrue(result.trusted);
        assertEquals(-41_000, result.offsetUs, 1_000);
        assertEquals(1, result.lensRatio, 0.05);
    }

    @Test
    public void aWeakMatchIsNotTrusted() {
        double[][] path = VideoStabilizer.integrate(GYRO_TIMES, RATES, 1);
        long[] frames = frames();
        // Frames whose motion has nothing to do with the gyroscope.
        Random random = new Random(1);
        double[][] noise = new double[frames.length - 1][];
        for (int i = 0; i < noise.length; i++) {
            noise[i] = new double[] {5 * random.nextGaussian(), 5 * random.nextGaussian()};
        }
        MotionSync.Result result = MotionSync.match(GYRO_TIMES, path, frames, noise, FOCAL);
        assertFalse(result.trusted);
        assertNotNull(result.reason);
        assertTrue(result.confidence < MotionSync.MIN_CORRELATION);

        // A track further out than the reach.
        result = MotionSync.match(GYRO_TIMES, path, frames,
                shifts(path, frames, 300_000, FOCAL, 0.5), FOCAL);
        assertFalse(result.toString(), result.trusted);

        // A camera that hardly moved.
        double[][] still = new double[GYRO_TIMES.length][];
        for (int i = 0; i < still.length; i++) {
            still[i] = new double[] {0, 0, 0};
        }
        double[][] stillPath = VideoStabilizer.integrate(GYRO_TIMES, still, 1);
        result = MotionSync.match(GYRO_TIMES, stillPath, frames, shifts(stillPath, frames, 0,
                FOCAL, 0.5), FOCAL);
        assertFalse(result.trusted);

        // Too few frames to say.
        result = MotionSync.match(GYRO_TIMES, path, new long[] {0, 33_333},
                new double[][] {{1, 1}}, FOCAL);
        assertFalse(result.trusted);
    }

    @Test
    public void aLensFarFromTheOneNamedIsNotTaken() {
        double[][] path = VideoStabilizer.integrate(GYRO_TIMES, RATES, 1);
        long[] frames = frames();
        MotionSync.Result result = MotionSync.match(GYRO_TIMES, path, frames,
                shifts(path, frames, 0, 3 * FOCAL, 0.5), FOCAL);
        assertTrue(result.trusted);
        assertEquals(1, result.lensRatio, 0);
    }

    @Test
    public void aCorrelationIsAboutTheMeans() {
        assertEquals(1, MotionSync.correlation(new double[] {1, 2, 3}, new double[] {11, 12, 13}),
                1e-12);
        assertEquals(-1, MotionSync.correlation(new double[] {1, 2, 3}, new double[] {3, 2, 1}),
                1e-12);
        assertEquals(0, MotionSync.correlation(new double[] {1, 1, 1}, new double[] {1, 2, 3}),
                0);
    }

    // ---------- Phase correlation ----------

    @Test
    public void phaseCorrelationFindsAShiftBetweenPixels() {
        PhaseCorrelation correlation = new PhaseCorrelation(64);
        assertNull(correlation.next(texture(64, 0, 0)));
        double[] shift = correlation.next(texture(64, 2.4, -1.6));
        assertNotNull(shift);
        assertEquals(2.4, shift[0], 0.25);
        assertEquals(-1.6, shift[1], 0.25);
        // Whole pixels the other way.
        shift = correlation.next(texture(64, -0.6, 1.4));
        assertEquals(-3, shift[0], 0.25);
        assertEquals(3, shift[1], 0.25);
        correlation.reset();
        assertNull(correlation.next(texture(64, 0, 0)));
    }

    @Test
    public void theFftIsTheDiscreteFourierTransform() {
        double[] real = {1, 2, 0, -1, 3, 0.5, 2, -2};
        double[] imaginary = {0, 1, 0, 0, -1, 0, 2, 0};
        double[] expectedReal = new double[8];
        double[] expectedImaginary = new double[8];
        for (int k = 0; k < 8; k++) {
            for (int n = 0; n < 8; n++) {
                double angle = -2 * Math.PI * k * n / 8;
                expectedReal[k] += real[n] * Math.cos(angle) - imaginary[n] * Math.sin(angle);
                expectedImaginary[k] += real[n] * Math.sin(angle) + imaginary[n] * Math.cos(angle);
            }
        }
        double[] outReal = real.clone();
        double[] outImaginary = imaginary.clone();
        PhaseCorrelation.fft(outReal, outImaginary, false);
        assertArrayEquals(expectedReal, outReal, 1e-9);
        assertArrayEquals(expectedImaginary, outImaginary, 1e-9);
        // Back again, eight times as large, as it is left unscaled.
        PhaseCorrelation.fft(outReal, outImaginary, true);
        for (int i = 0; i < 8; i++) {
            assertEquals(8 * real[i], outReal[i], 1e-9);
            assertEquals(8 * imaginary[i], outImaginary[i], 1e-9);
        }
    }

    // ---------- Which stretch is measured ----------

    @Test
    public void theStretchMeasuredIsWhereTheCameraMovedMost() {
        // Twenty seconds, still but for a shake from 12 to 13 s.
        long[] times = new long[4000];
        double[][] rates = new double[4000][];
        for (int i = 0; i < times.length; i++) {
            times[i] = i * 5_000L;
            boolean shaking = times[i] >= 12_000_000L && times[i] < 13_000_000L;
            rates[i] = new double[] {shaking ? 1 : 0, 0, 0};
        }
        long[] frames = new long[600];
        for (int i = 0; i < frames.length; i++) {
            frames[i] = i * 33_333L;
        }
        long start = FrameMotion.windowStartUs(times, rates, frames, 0);
        assertTrue(start <= 12_000_000L && start + FrameMotion.WINDOW_US >= 12_995_000L);
        // Never before the clip starts.
        assertTrue(FrameMotion.windowStartUs(times, rates, frames, 15_000_000L) >= 15_000_000L);
    }

    /**
     * A picture of a texture with detail at every scale, as a scene has, shifted by a fraction
     * of a pixel: x to the right and y down, as its content moves.
     */
    private static float[] texture(int size, double dx, double dy) {
        float[] picture = new float[size * size];
        Random random = new Random(7);
        double[][] waves = new double[300][];
        for (int i = 0; i < waves.length; i++) {
            double u = random.nextDouble() * 2 - 1;
            double v = random.nextDouble() * 2 - 1;
            waves[i] = new double[] {u, v, random.nextDouble() * 2 * Math.PI,
                    4 / (1 + 4 * Math.hypot(u, v))};
        }
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                double value = 128;
                for (double[] wave : waves) {
                    value += wave[3] * Math.sin(wave[0] * (x - dx) + wave[1] * (y - dy)
                            + wave[2]);
                }
                picture[y * size + x] = (float) value;
            }
        }
        return picture;
    }
}
