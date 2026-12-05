package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorManager;

import androidx.test.core.app.ApplicationProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.SensorBuilder;
import org.robolectric.shadows.SensorEventBuilder;
import org.robolectric.shadows.ShadowSensorManager;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The last few seconds of motion, kept while anything holds the sensors, for pictures that come
 * back for the readings over their exposure.
 */
@RunWith(RobolectricTestRunner.class)
public class MotionHistoryTest {
    private Context context;
    private SensorManager sensors;
    private MotionHistory history;

    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        ShadowSensorManager.reset();
        sensors = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        shadowOf(sensors).addSensor(SensorBuilder.newBuilder()
                .setType(Sensor.TYPE_GYROSCOPE).setMinDelay(1_250).build());
        shadowOf(sensors).addSensor(SensorBuilder.newBuilder()
                .setType(Sensor.TYPE_ACCELEROMETER).setMinDelay(2_500).build());
        history = new MotionHistory(context);
    }

    @After
    public void tearDown() {
        while (history.isHeld()) {
            history.release();
        }
    }

    @Test
    public void theSensorsRunWhileAnythingHoldsThem() {
        assertFalse(shadowOf(sensors).hasListener(history));

        history.hold();
        history.hold();
        assertTrue(shadowOf(sensors).hasListener(history));

        history.release();
        assertTrue("one still holds them", shadowOf(sensors).hasListener(history));

        history.release();
        assertFalse(shadowOf(sensors).hasListener(history));
        assertFalse(history.isHeld());
        history.release();
        assertFalse("letting go once too often changes nothing", history.isHeld());
    }

    @Test
    public void readingsAreHandedOutBetweenTwoMoments() {
        history.hold();
        for (int i = 0; i < 10; i++) {
            history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, 1_000_000L * i,
                    new float[] {i, -i, 0.5f});
        }
        history.record(MediaTags.MotionSample.TYPE_ACCELEROMETER, 4_500_000L,
                new float[] {0, 9.8f, 0});

        List<MotionHistory.Reading> readings = history.between(3_000_000L, 5_000_000L);

        // In the order they were read, which is each sensor's own order.
        assertEquals(4, readings.size());
        assertEquals(3_000_000L, readings.get(0).timeNs);
        assertArrayEquals(new float[] {5, -5, 0.5f}, readings.get(2).values, 0);
        assertEquals(MediaTags.MotionSample.TYPE_ACCELEROMETER, readings.get(3).type);
        assertArrayEquals(new float[] {0, 9.8f, 0}, readings.get(3).values, 0);
    }

    @Test
    public void readingsOlderThanTheKeptSpanAreForgotten() {
        history.hold();
        history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, 0, new float[] {1, 1, 1});
        history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, 1_000_000_000L,
                new float[] {2, 2, 2});

        history.record(MediaTags.MotionSample.TYPE_GYROSCOPE,
                MotionHistory.KEPT_NS + 500_000_000L, new float[] {3, 3, 3});

        List<MotionHistory.Reading> readings = history.between(0, Long.MAX_VALUE);
        assertEquals(2, readings.size());
        assertEquals(1_000_000_000L, readings.get(0).timeNs);
    }

    @Test
    public void aFullRingKeepsTheNewest() {
        history.hold();
        // A sensor far faster than any phone's: 20,000 readings within a second.
        for (int i = 0; i < 20_000; i++) {
            history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, 50_000L * i,
                    new float[] {i, 0, 0});
        }

        List<MotionHistory.Reading> readings = history.between(0, Long.MAX_VALUE);

        assertEquals(8_000, readings.size());
        assertEquals(19_999, readings.get(readings.size() - 1).values[0], 0);
        assertEquals(12_000, readings.get(0).values[0], 0);
    }

    @Test
    public void lettingGoForgetsWhatWasRead() {
        history.hold();
        history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, 1, new float[] {1, 1, 1});
        history.release();

        history.hold();
        assertTrue(history.between(0, Long.MAX_VALUE).isEmpty());
    }

    @Test
    public void aDeviceWithoutTheSensorsIsHeldButReadsNothing() {
        ShadowSensorManager.reset();
        MotionHistory bare = new MotionHistory(context);

        bare.hold();

        assertTrue(bare.isHeld());
        assertFalse(shadowOf(sensors).hasListener(bare));
        bare.release();
    }
    @Test
    public void aListenerHearsEachReadingAsItArrives() {
        Sensor gyroscope = sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        List<MotionHistory.Reading> heard = new ArrayList<>();
        MotionHistory.Listener listener = heard::add;
        history.hold();
        history.addListener(listener);

        shadowOf(sensors).sendSensorEventToListeners(SensorEventBuilder.newBuilder()
                .setSensor(gyroscope).setValues(new float[] {1, 2, 3}).setTimestamp(42).build());
        history.removeListener(listener);
        shadowOf(sensors).sendSensorEventToListeners(SensorEventBuilder.newBuilder()
                .setSensor(gyroscope).setValues(new float[] {4, 5, 6}).setTimestamp(43).build());

        assertEquals(1, heard.size());
        assertEquals(MediaTags.MotionSample.TYPE_GYROSCOPE, heard.get(0).type);
        assertEquals(42, heard.get(0).timeNs);
        assertArrayEquals(new float[] {1, 2, 3}, heard.get(0).values, 0);
        assertEquals("both were kept", 2, history.between(0, Long.MAX_VALUE).size());
    }

    @Test
    public void aReadingMovesToACameraOnTheMonotonicClock() {
        // The device slept for five seconds, which the monotonic clock did not count.
        long elapsedNow = 25_000_000_000L;
        long monotonicNow = 20_000_000_000L;

        assertEquals(19_000_000_000L, MotionHistory.toCameraClock(24_000_000_000L, false,
                elapsedNow, monotonicNow));
        assertEquals("a camera on the sensors' own clock", 24_000_000_000L,
                MotionHistory.toCameraClock(24_000_000_000L, true, elapsedNow, monotonicNow));
    }

    /** A wait for the readings up to a moment ends with the first reading at or after it. */
    @Test
    public void aWaitForAMomentEndsWithTheFirstReadingAtOrAfterIt() throws Exception {
        history.hold();
        history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, 1_000_000L, new float[] {1, 0, 0});
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        AtomicBoolean came = new AtomicBoolean();
        Thread waiting = new Thread(
                () -> came.set(history.awaitReadingSince(3_000_000L, deadline)));
        waiting.start();

        history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, 2_000_000L, new float[] {1, 0, 0});
        waiting.join(100);
        assertTrue("still before the moment", waiting.isAlive());
        history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, 3_000_000L, new float[] {1, 0, 0});
        waiting.join(TimeUnit.SECONDS.toMillis(5));

        assertFalse(waiting.isAlive());
        assertTrue(came.get());
    }

    /** A wait gives up at its deadline, and at once while nothing holds the sensors. */
    @Test
    public void aWaitGivesUpAtItsDeadlineOrWhenNothingHoldsTheSensors() {
        long started = System.nanoTime();
        assertFalse(history.awaitReadingSince(1L, started + TimeUnit.SECONDS.toNanos(5)));
        assertTrue("nothing holds them, so nothing will be read",
                System.nanoTime() - started < TimeUnit.SECONDS.toNanos(1));

        history.hold();
        started = System.nanoTime();
        assertFalse(history.awaitReadingSince(1L, started + TimeUnit.MILLISECONDS.toNanos(100)));
        assertTrue(System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(100));
    }
}
