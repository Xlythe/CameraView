package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.hardware.Camera;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.os.SystemClock;

import androidx.test.core.app.ApplicationProvider;

import com.xlythe.view.camera.legacy.LegacyCameraModule;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.SensorBuilder;
import org.robolectric.shadows.SensorEventBuilder;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowSensorManager;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The live motion stream: each reading turned into the axes of the frames as delivered and moved
 * onto the clock the camera stamps them with, the lens's shifts in focal lengths, and the
 * sensors held only while a stream runs.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class MotionStreamTest {
    private Context context;
    private ShadowSensorManager sensors;
    private Sensor gyroscope;
    private ICameraModule module;
    private final List<MotionStream.Sample> heard = new CopyOnWriteArrayList<>();

    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        ShadowSensorManager.reset();
        sensors = shadowOf((SensorManager) context.getSystemService(Context.SENSOR_SERVICE));
        gyroscope = SensorBuilder.newBuilder().setType(Sensor.TYPE_GYROSCOPE).build();
        sensors.addSensor(gyroscope);
        Camera.CameraInfo back = new Camera.CameraInfo();
        back.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        back.orientation = 90;
        ShadowCamera.addCameraInfo(0, back);
        module = new LegacyCameraModule(new CameraView(context));
    }

    @After
    public void tearDown() {
        ShadowCamera.clearCameraInfo();
    }

    @Test
    public void aReadingIsTurnedIntoTheFramesAxes() {
        // A back camera whose sensor is turned a quarter: the device's x is the frame's -y.
        MotionStream.Sample back = MotionStream.sample(reading(
                MediaTags.MotionSample.TYPE_GYROSCOPE, 1_000, new float[] {1, 0, 0}),
                MotionRecorder.axes(90, false), true, 0, 0);
        assertEquals(MotionStream.Sample.TYPE_GYROSCOPE, back.getType());
        assertArrayEquals(new float[] {0, -1, 0}, back.getValues(), 0);
        // A front camera turned three quarters looks the other way: x is the device's y, y its
        // -x and z out of the screen.
        MotionStream.Sample front = MotionStream.sample(reading(
                MediaTags.MotionSample.TYPE_ACCELEROMETER, 1_000, new float[] {1, 2, 3}),
                MotionRecorder.axes(270, true), true, 0, 0);
        assertEquals(MotionStream.Sample.TYPE_ACCELEROMETER, front.getType());
        assertArrayEquals(new float[] {2, -1, 3}, front.getValues(), 0);

        float[] values = front.getValues();
        values[0] = 99;
        assertArrayEquals("handed out as a copy", new float[] {2, -1, 3}, front.getValues(), 0);
    }

    @Test
    public void theTimestampIsOnTheCamerasClock() {
        MotionHistory.Reading reading = reading(MediaTags.MotionSample.TYPE_GYROSCOPE,
                25_000_000_000L, new float[] {0, 0, 0});
        // The device slept for five seconds, which the monotonic clock did not count.
        long elapsedNow = 25_001_000_000L;
        long monotonicNow = 20_001_000_000L;

        MotionStream.Sample realtime = MotionStream.sample(reading,
                MotionRecorder.axes(90, false), true, elapsedNow, monotonicNow);
        MotionStream.Sample monotonic = MotionStream.sample(reading,
                MotionRecorder.axes(90, false), false, elapsedNow, monotonicNow);

        assertEquals(25_000_000_000L, realtime.getTimestamp(TimeUnit.NANOSECONDS));
        assertEquals(20_000_000_000L, monotonic.getTimestamp(TimeUnit.NANOSECONDS));
        assertEquals(20_000_000L, monotonic.getTimestamp(TimeUnit.MICROSECONDS));
        assertEquals(20_000L, monotonic.getTimestamp(TimeUnit.MILLISECONDS));
    }

    @Test
    public void theStreamHoldsTheSensorsAndHandsOutEachReading() {
        MotionStream stream = MotionAccess.startMotionStream(module, heard::add);
        assertTrue(module.motionHistory().isHeld());
        assertTrue(module.isMotionStreaming());
        assertTrue(sensors.hasListener(module.motionHistory()));

        long offset = SystemClock.elapsedRealtimeNanos() - System.nanoTime();
        long time = SystemClock.elapsedRealtimeNanos() - 1_000_000L;
        sensors.sendSensorEventToListeners(SensorEventBuilder.newBuilder().setSensor(gyroscope)
                .setTimestamp(time).setValues(new float[] {0.5f, 0, 0}).build());

        assertEquals(1, heard.size());
        MotionStream.Sample sample = heard.get(0);
        assertEquals(MotionStream.Sample.TYPE_GYROSCOPE, sample.getType());
        double[] expected = MotionRecorder.toCamera(MotionRecorder.axes(
                module.getSensorOrientation(), module.isUsingFrontFacingCamera()),
                new float[] {0.5f, 0, 0});
        assertArrayEquals(new float[] {(float) expected[0], (float) expected[1],
                (float) expected[2]}, sample.getValues(), 0);
        // The old API's frames are stamped on the monotonic clock.
        assertEquals(time - offset, sample.getTimestamp(TimeUnit.NANOSECONDS),
                TimeUnit.SECONDS.toNanos(1));

        stream.close();
        assertFalse(module.motionHistory().isHeld());
        assertFalse(module.isMotionStreaming());
        sensors.sendSensorEventToListeners(SensorEventBuilder.newBuilder().setSensor(gyroscope)
                .setTimestamp(time + 5_000_000L).setValues(new float[] {1, 0, 0}).build());
        assertEquals("nothing after the stream stops", 1, heard.size());
    }

    @Test
    public void aListenerThatThrowsKeepsTheStream() {
        MotionStream stream = MotionAccess.startMotionStream(module, sample -> {
            heard.add(sample);
            throw new IllegalStateException("A listener that fails");
        });
        long time = SystemClock.elapsedRealtimeNanos();
        for (int i = 0; i < 2; i++) {
            sensors.sendSensorEventToListeners(SensorEventBuilder.newBuilder()
                    .setSensor(gyroscope).setTimestamp(time + i).setValues(new float[] {1, 0, 0})
                    .build());
        }
        assertEquals(2, heard.size());
        stream.close();
    }

    @Test
    public void theLensShiftsAreInFocalLengths() throws InterruptedException {
        MotionStream stream = MotionAccess.startMotionStream(module, heard::add);

        stream.onLensShifts(new long[] {5_000, 6_000}, new float[] {30, -6},
                new float[] {-15, 3}, 3000, 1500);

        // Handed out on the sensors' own thread, as every sample is.
        awaitHeard(2);
        assertEquals(2, heard.size());
        assertEquals(MotionStream.Sample.TYPE_LENS_SHIFT, heard.get(0).getType());
        assertEquals("on the camera's clock already", 5_000,
                heard.get(0).getTimestamp(TimeUnit.NANOSECONDS));
        assertArrayEquals(new float[] {0.01f, -0.01f}, heard.get(0).getValues(), 1e-7f);
        assertArrayEquals(new float[] {-0.002f, 0.002f}, heard.get(1).getValues(), 1e-7f);

        stream.onLensShifts(new long[] {7_000}, new float[] {1}, new float[] {1}, 0, 1500);
        awaitSensorThread();
        assertEquals("not without a focal length", 2, heard.size());
        stream.close();
        stream.onLensShifts(new long[] {8_000}, new float[] {1}, new float[] {1}, 3000, 1500);
        assertEquals("not once stopped", 2, heard.size());
    }

    @Test
    public void aClosedCameraHasNoMotionStream() {
        CameraView view = new CameraView(context);
        try {
            view.startMotionStream(heard::add);
            fail("expected a closed camera to refuse");
        } catch (IllegalStateException expected) {
            // Expected.
        }
        assertTrue(heard.isEmpty());
        assertTrue("a device with a gyroscope has a sensor to stream",
                MotionHistory.hasSensors(context));
    }

    /** Waits up to two seconds for the listener to have heard a number of samples. */
    private void awaitHeard(int count) throws InterruptedException {
        for (int i = 0; i < 200 && heard.size() < count; i++) {
            Thread.sleep(10);
        }
    }

    /** Waits for what was posted to the sensors' thread so far to have run. */
    private void awaitSensorThread() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        module.motionHistory().post(done::countDown);
        assertTrue(done.await(2, TimeUnit.SECONDS));
    }

    private static MotionHistory.Reading reading(int type, long timeNs, float[] values) {
        return new MotionHistory.Reading(type, timeNs, values);
    }
}
