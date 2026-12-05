package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * The motion over one picture's exposure: the exposure first, then the readings from a little
 * before its first row to a little after its last, in the stored picture's axes.
 */
@RunWith(RobolectricTestRunner.class)
public class FrameMotionTest {
    /** A back camera whose sensor is turned a quarter, as on most phones. */
    private static final int[][] BACK_90 = MotionRecorder.axes(90, false);

    @Test
    public void theExposureComesFirst() {
        List<MediaTags.MotionSample> samples = FrameMotion.over(new ArrayList<>(),
                1_000_000_000L, 33_000_000L, 16_000_000L, BACK_90, 0);

        assertEquals(1, samples.size());
        assertEquals(MediaTags.MotionSample.TYPE_EXPOSURE, samples.get(0).getType());
        assertEquals(0, samples.get(0).getTime(TimeUnit.MICROSECONDS));
        assertArrayEquals(new double[] {33_000_000, 16_000_000}, samples.get(0).getValues(), 0);
    }

    @Test
    public void onlyTheReadingsAroundTheExposureAreKept() {
        long start = 1_000_000_000L;
        List<MotionHistory.Reading> readings = new ArrayList<>();
        // Every 5 ms, from 30 ms before the first row to 30 ms after a 20 ms exposure read out
        // over 10 ms.
        for (long t = start - 30_000_000L; t <= start + 60_000_000L; t += 5_000_000L) {
            readings.add(new MotionHistory.Reading(MediaTags.MotionSample.TYPE_GYROSCOPE, t,
                    new float[] {1, 0, 0}));
        }

        List<MediaTags.MotionSample> samples = FrameMotion.over(readings, start, 20_000_000L,
                10_000_000L, BACK_90, 0);

        // From 10 ms before the first row to 10 ms after the last row's exposure ends: -10 to
        // +40 ms, every 5 ms.
        assertEquals(1 + 11, samples.size());
        assertEquals(-10_000, samples.get(1).getTime(TimeUnit.MICROSECONDS));
        assertEquals(40_000, samples.get(samples.size() - 1).getTime(TimeUnit.MICROSECONDS));
    }

    /**
     * An exposure that falls between two readings, as a 10 ms exposure can between a gyroscope's
     * readings 10 ms apart, keeps the nearest one on each side of it, so its motion can still be
     * interpolated. Only the nearest: the ones beyond them are left out.
     */
    @Test
    public void anExposureBetweenReadingsKeepsTheNearestOnEachSide() {
        long start = 1_000_000_000L;
        List<MotionHistory.Reading> readings = new ArrayList<>();
        for (long t : new long[] {-47_000_000L, -12_000_000L, 23_000_000L, 58_000_000L}) {
            readings.add(new MotionHistory.Reading(MediaTags.MotionSample.TYPE_GYROSCOPE,
                    start + t, new float[] {1, 0, 0}));
        }

        // A 10 ms exposure, with no reading within 10 ms of it: -10 to +20 ms.
        List<MediaTags.MotionSample> samples = FrameMotion.over(readings, start, 10_000_000L, 0,
                BACK_90, 0);

        assertEquals(1 + 2, samples.size());
        assertEquals(MediaTags.MotionSample.TYPE_GYROSCOPE, samples.get(1).getType());
        assertEquals(-12_000, samples.get(1).getTime(TimeUnit.MICROSECONDS));
        assertEquals(23_000, samples.get(2).getTime(TimeUnit.MICROSECONDS));
    }

    /**
     * Each sensor is bracketed on its own: one read often enough is kept as it was, and one read
     * less often gets its nearest readings either side.
     */
    @Test
    public void eachSensorIsBracketedOnItsOwn() {
        long start = 1_000_000_000L;
        List<MotionHistory.Reading> readings = new ArrayList<>();
        readings.add(new MotionHistory.Reading(MediaTags.MotionSample.TYPE_ACCELEROMETER,
                start - 40_000_000L, new float[] {0, 9.8f, 0}));
        for (long t = start - 5_000_000L; t <= start + 15_000_000L; t += 5_000_000L) {
            readings.add(new MotionHistory.Reading(MediaTags.MotionSample.TYPE_GYROSCOPE, t,
                    new float[] {1, 0, 0}));
        }
        readings.add(new MotionHistory.Reading(MediaTags.MotionSample.TYPE_ACCELEROMETER,
                start + 60_000_000L, new float[] {0, 9.8f, 0}));

        List<MediaTags.MotionSample> samples = FrameMotion.over(readings, start, 10_000_000L, 0,
                BACK_90, 0);

        // The gyroscope from -5 to +15 ms, as read, and the accelerometer at -40 and +60 ms.
        assertEquals(1 + 5 + 2, samples.size());
        assertEquals(MediaTags.MotionSample.TYPE_ACCELEROMETER, samples.get(1).getType());
        assertEquals(-40_000, samples.get(1).getTime(TimeUnit.MICROSECONDS));
        assertEquals(MediaTags.MotionSample.TYPE_ACCELEROMETER,
                samples.get(samples.size() - 1).getType());
        assertEquals(60_000, samples.get(samples.size() - 1).getTime(TimeUnit.MICROSECONDS));
        for (int i = 2; i < samples.size() - 1; i++) {
            assertEquals(MediaTags.MotionSample.TYPE_GYROSCOPE, samples.get(i).getType());
        }
    }

    /** A sensor that stopped long before or after the exposure isn't taken for its motion. */
    @Test
    public void readingsBeyondReachAreLeftOut() {
        long start = 1_000_000_000L;
        List<MotionHistory.Reading> readings = new ArrayList<>();
        readings.add(new MotionHistory.Reading(MediaTags.MotionSample.TYPE_GYROSCOPE,
                start - FrameMotion.BRACKET_NS - 1, new float[] {1, 0, 0}));
        readings.add(new MotionHistory.Reading(MediaTags.MotionSample.TYPE_GYROSCOPE,
                start + 10_000_000L + FrameMotion.BRACKET_NS + 1, new float[] {1, 0, 0}));

        List<MediaTags.MotionSample> samples = FrameMotion.over(readings, start, 10_000_000L, 0,
                BACK_90, 0);

        assertEquals("the exposure alone", 1, samples.size());
    }

    @Test
    public void aReadingJustBeforeTheExposureStaysBeforeIt() {
        long start = 1_000_000_000L;
        List<MotionHistory.Reading> readings = new ArrayList<>();
        readings.add(new MotionHistory.Reading(MediaTags.MotionSample.TYPE_GYROSCOPE,
                start - 1, new float[] {1, 0, 0}));

        List<MediaTags.MotionSample> samples = FrameMotion.over(readings, start, 1_000_000L, 0,
                BACK_90, 0);

        assertEquals(-1, samples.get(1).getTime(TimeUnit.MICROSECONDS));
    }

    @Test
    public void readingsAreInTheStoredPicturesAxes() {
        long start = 1_000_000_000L;
        List<MotionHistory.Reading> readings = new ArrayList<>();
        // A turn about the device's x, and gravity along its y: the device held upright.
        readings.add(new MotionHistory.Reading(MediaTags.MotionSample.TYPE_GYROSCOPE, start,
                new float[] {1, 0, 0}));
        readings.add(new MotionHistory.Reading(MediaTags.MotionSample.TYPE_ACCELEROMETER, start,
                new float[] {0, 9.8f, 0}));

        List<MediaTags.MotionSample> sensor = FrameMotion.over(readings, start, 1_000_000L, 0,
                BACK_90, 0);
        List<MediaTags.MotionSample> upright = FrameMotion.over(readings, start, 1_000_000L, 0,
                BACK_90, 90);

        // The sensor's picture, a quarter turn from upright: the device's x is down it.
        assertArrayEquals(new double[] {0, -1, 0}, sensor.get(1).getValues(), 1e-9);
        assertArrayEquals(new double[] {-9.8, 0, 0}, sensor.get(2).getValues(), 1e-5);
        // Stored upright: gravity is up the picture.
        assertArrayEquals(new double[] {1, 0, 0}, upright.get(1).getValues(), 1e-9);
        assertArrayEquals(new double[] {0, -9.8, 0}, upright.get(2).getValues(), 1e-5);
    }
}
