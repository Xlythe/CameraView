package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.hardware.Sensor;
import android.hardware.SensorManager;

import androidx.test.core.app.ApplicationProvider;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.SensorBuilder;
import org.robolectric.shadows.ShadowSensorManager;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Motion at the sensors' full rate for an app that holds HIGH_SAMPLING_RATE_SENSORS, today's
 * rates for one that does not, and the readings kept within their cap at any rate.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class HighRateMotionTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    /** The rates without the permission, in microseconds between readings. */
    private static final int GYROSCOPE_PERIOD_US = 5_000;
    private static final int ACCELEROMETER_PERIOD_US = 20_000;

    private Context context;

    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        ShadowSensorManager.reset();
    }

    @Test
    @Config(sdk = 37)
    public void fromAndroid12TheFullRateNeedsThePermission() {
        assertFalse(MotionRecorder.mayReadAtFullRate(context));

        shadowOf((Application) context).grantPermissions(
                MotionRecorder.HIGH_SAMPLING_RATE_SENSORS);

        assertTrue(MotionRecorder.mayReadAtFullRate(context));
    }

    @Test
    @Config(sdk = 29)
    public void beforeAndroid12TheManifestAskingForItIsEnough() {
        assertFalse("the test manifest does not ask for it",
                MotionRecorder.mayReadAtFullRate(context));

        PackageInfo info = shadowOf(context.getPackageManager())
                .getInternalMutablePackageInfo(context.getPackageName());
        info.requestedPermissions = new String[] {
                "android.permission.CAMERA", MotionRecorder.HIGH_SAMPLING_RATE_SENSORS};

        assertTrue(MotionRecorder.mayReadAtFullRate(context));
    }

    @Test
    public void eachSensorIsReadAsFastAsItGoesOnlyWithThePermission() {
        Sensor gyroscope = sensor(Sensor.TYPE_GYROSCOPE, 1_250);
        Sensor accelerometer = sensor(Sensor.TYPE_ACCELEROMETER, 2_500);

        assertEquals(1_250, MotionRecorder.periodUs(gyroscope, GYROSCOPE_PERIOD_US, true));
        assertEquals(2_500,
                MotionRecorder.periodUs(accelerometer, ACCELEROMETER_PERIOD_US, true));
        assertEquals("without it, the rates stay as they are", GYROSCOPE_PERIOD_US,
                MotionRecorder.periodUs(gyroscope, GYROSCOPE_PERIOD_US, false));
        assertEquals(ACCELEROMETER_PERIOD_US,
                MotionRecorder.periodUs(accelerometer, ACCELEROMETER_PERIOD_US, false));
    }

    @Test
    public void aSensorThatDoesNotSayHowFastItGoesKeepsTheUsualRate() {
        assertEquals(GYROSCOPE_PERIOD_US, MotionRecorder.periodUs(
                sensor(Sensor.TYPE_GYROSCOPE, 0), GYROSCOPE_PERIOD_US, true));
        assertEquals(GYROSCOPE_PERIOD_US, MotionRecorder.periodUs(
                sensor(Sensor.TYPE_GYROSCOPE, 0), GYROSCOPE_PERIOD_US, false));
    }

    /**
     * A Galaxy Tab S11's gyroscope goes no faster than every 8 ms, and gives no readings at all
     * when asked for one every 5, so a sensor is never asked to go faster than it says it can.
     */
    @Test
    public void aSensorIsNeverAskedToGoFasterThanItCan() {
        Sensor slow = sensor(Sensor.TYPE_GYROSCOPE, 8_000);

        assertEquals(8_000, MotionRecorder.periodUs(slow, GYROSCOPE_PERIOD_US, false));
        assertEquals(8_000, MotionRecorder.periodUs(slow, GYROSCOPE_PERIOD_US, true));
        assertEquals("slower than it goes is fine", ACCELEROMETER_PERIOD_US,
                MotionRecorder.periodUs(sensor(Sensor.TYPE_ACCELEROMETER, 8_000),
                        ACCELEROMETER_PERIOD_US, false));
    }

    @Test
    @Config(sdk = 37)
    public void aRecordingStartsTheSensorsEitherWay() {
        SensorManager sensors = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        shadowOf(sensors).addSensor(sensor(Sensor.TYPE_GYROSCOPE, 1_250));
        shadowOf(sensors).addSensor(sensor(Sensor.TYPE_ACCELEROMETER, 2_500));
        shadowOf((Application) context).grantPermissions(
                MotionRecorder.HIGH_SAMPLING_RATE_SENSORS);
        MotionRecorder recorder = new MotionRecorder(context);

        recorder.start(90, false, 1, 90);

        assertTrue(recorder.isRecording());
        assertTrue(shadowOf(sensors).hasListener(recorder));
        recorder.discard();
        assertFalse(shadowOf(sensors).hasListener(recorder));
    }

    @Test
    public void readingsPastTheCapAreMergedInPairsAndStillCoverTheRecording() {
        MotionRecorder recorder = new MotionRecorder(context);
        recorder.start(0, false, 1, 0);
        // A second of the gyroscope at 1,000 a second and the accelerometer at 500, against a
        // cap of 600 readings: 1,500 readings, merged once to 750, then again.
        int cap = 600;
        for (int i = 0; i < 1_000; i++) {
            long timeNs = 1_000_000_000L + i * 1_000_000L;
            recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, timeNs,
                    new float[] {2, 0, 0}, cap);
            if (i % 2 == 0) {
                recorder.record(MediaTags.MotionSample.TYPE_ACCELEROMETER, timeNs + 500_000L,
                        new float[] {0, 9.8f, 0}, cap);
            }
        }

        List<MotionRecorder.Reading> readings = recorder.takeReadings();

        assertTrue("within the cap: " + readings.size(), readings.size() <= cap + 2);
        List<MotionRecorder.Reading> gyroscope = ofType(readings,
                MediaTags.MotionSample.TYPE_GYROSCOPE);
        List<MotionRecorder.Reading> accelerometer = ofType(readings,
                MediaTags.MotionSample.TYPE_ACCELEROMETER);
        assertTrue(gyroscope.size() > 200 && accelerometer.size() > 100);
        // The whole second, start to end.
        assertTrue(first(gyroscope) < 1_010_000_000L);
        assertTrue(last(gyroscope) > 1_990_000_000L);
        assertTrue(last(accelerometer) > 1_990_000_000L);
        for (MotionRecorder.Reading reading : gyroscope) {
            // The back lens of an unturned sensor: the device's x is the camera's x.
            assertEquals(2, reading.values[0], 1e-9);
        }
        for (MotionRecorder.Reading reading : accelerometer) {
            assertArrayEquals(new double[] {0, -9.8, 0}, reading.values, 1e-5);
        }
        // Times still rise, a sensor at a time.
        assertRising(gyroscope);
        assertRising(accelerometer);
    }

    @Test
    public void aMergedReadingIsAtTheMomentBetweenThoseItHolds() {
        MotionRecorder recorder = new MotionRecorder(context);
        recorder.start(0, false, 1, 0);
        for (int i = 0; i < 4; i++) {
            recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, 1_000L * (i + 1),
                    new float[] {i, 0, 0}, 2);
        }

        List<MotionRecorder.Reading> readings = recorder.takeReadings();

        // The first two merged when the third arrived, which went in as it was; the fourth,
        // held for a pair that never came, goes in alone.
        assertEquals(3, readings.size());
        assertEquals(1_500, readings.get(0).timeNs);
        assertEquals(0.5, readings.get(0).values[0], 1e-9);
        assertEquals(3_000, readings.get(1).timeNs);
        assertEquals(2, readings.get(1).values[0], 1e-9);
        assertEquals(4_000, readings.get(2).timeNs);
        assertEquals(3, readings.get(2).values[0], 1e-9);
    }

    @Test
    public void theNextRecordingStartsAtTheFullRateAgain() {
        MotionRecorder recorder = new MotionRecorder(context);
        recorder.start(0, false, 1, 0);
        for (int i = 0; i < 10; i++) {
            recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, 1_000L * i,
                    new float[] {1, 0, 0}, 4);
        }
        recorder.discard();

        recorder.start(0, false, 1, 0);
        for (int i = 0; i < 3; i++) {
            recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, 1_000L * i,
                    new float[] {1, 0, 0}, 4);
        }

        assertEquals("one kept for each read", 3, recorder.takeReadings().size());
    }

    @Test
    public void aMergedTrackIsWrittenAndReadBack() throws IOException {
        MotionRecorder recorder = new MotionRecorder(context);
        recorder.start(0, false, 1, 0);
        long start = 1_000_000_000L;
        recorder.setStartNs(start);
        for (int i = 0; i < 400; i++) {
            recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, start + i * 1_250_000L,
                    new float[] {0.5f, 0, 0}, 100);
        }
        File video = copy("androidx_h265_bframes.mp4");

        assertTrue(MotionRecorder.writeQuietly(video, recorder.takeReadings(), start));

        List<MediaTags.MotionSample> samples = MediaTags.open(video).getMotionSamples();
        assertTrue(samples.size() <= 102);
        assertTrue(samples.size() >= 50);
        for (MediaTags.MotionSample sample : samples) {
            assertEquals(0.5, sample.getValues()[0], 1e-6);
        }
    }

    private static Sensor sensor(int type, int minDelayUs) {
        return SensorBuilder.newBuilder().setType(type).setMinDelay(minDelayUs).build();
    }

    private static List<MotionRecorder.Reading> ofType(List<MotionRecorder.Reading> readings,
            int type) {
        List<MotionRecorder.Reading> kept = new ArrayList<>();
        for (MotionRecorder.Reading reading : readings) {
            if (reading.type == type) {
                kept.add(reading);
            }
        }
        return kept;
    }

    private static long first(List<MotionRecorder.Reading> readings) {
        long first = Long.MAX_VALUE;
        for (MotionRecorder.Reading reading : readings) {
            first = Math.min(first, reading.timeNs);
        }
        return first;
    }

    private static long last(List<MotionRecorder.Reading> readings) {
        long last = Long.MIN_VALUE;
        for (MotionRecorder.Reading reading : readings) {
            last = Math.max(last, reading.timeNs);
        }
        return last;
    }

    private static void assertRising(List<MotionRecorder.Reading> readings) {
        for (int i = 1; i < readings.size(); i++) {
            assertTrue(readings.get(i).timeNs > readings.get(i - 1).timeNs);
        }
    }

    private File copy(String name) throws IOException {
        File file = folder.newFile(name);
        try (InputStream in = HighRateMotionTest.class.getResourceAsStream("/media/" + name)) {
            Files.copy(in, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        return file;
    }
}
