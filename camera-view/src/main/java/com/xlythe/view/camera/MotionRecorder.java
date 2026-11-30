package com.xlythe.view.camera;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Records the gyroscope and accelerometer while a video records, and writes what they read into
 * it as a Camera Motion Metadata track when it is done, so the video can be steadied afterwards
 * the way phone makers steady theirs, from the camera's own motion.
 *
 * <p>Readings are turned from the device's axes into the camera's, as CAMM defines them: x to
 * the right of the picture the sensor captures, y down it and z out of the lens, with the
 * sensor's orientation and which way the lens faces taken into account. A mirrored front
 * camera's recording keeps the sensor's own axes, since mirrored axes would not be
 * right-handed.</p>
 *
 * <p>Each reading's time is its sensor event's, on the elapsed-realtime clock camera frames are
 * stamped with, counted from when the recording started on that clock.</p>
 */
final class MotionRecorder implements SensorEventListener {
    private static final String TAG = "MotionRecorder";

    /** How often the gyroscope is read: 200 times a second, the most without a permission. */
    @VisibleForTesting
    static final int GYROSCOPE_PERIOD_US = 5_000;

    /** How often the accelerometer is read: 50 times a second, enough for which way is down. */
    @VisibleForTesting
    static final int ACCELEROMETER_PERIOD_US = 20_000;

    /** The most readings kept: an hour of both sensors, about 64 MB of moov at most. */
    private static final int MAX_READINGS = 3600 * (1_000_000 / GYROSCOPE_PERIOD_US
            + 1_000_000 / ACCELEROMETER_PERIOD_US);

    /** One reading, already in the camera's axes. */
    @VisibleForTesting
    static final class Reading {
        /** A gyroscope's or accelerometer's type, as CAMM numbers them. */
        @MediaTags.MotionSample.Type
        final int type;

        /** When the sensor read it, on the elapsed-realtime clock, in nanoseconds. */
        final long timeNs;

        /** What it read, along the camera's x, y and z. */
        @NonNull
        final double[] values;

        Reading(@MediaTags.MotionSample.Type int type, long timeNs, @NonNull double[] values) {
            this.type = type;
            this.timeNs = timeNs;
            this.values = values;
        }
    }

    /** The sensors, or null where the device has no sensor service. */
    @Nullable
    private final SensorManager mSensorManager;

    /** Where sensor events arrive, while recording. */
    @Nullable
    private HandlerThread mThread;

    /** The camera's axes, as rows of device axes: camera x, y and z each as a device vector. */
    @NonNull
    private int[][] mAxes = axes(0, false);

    /** When the recording started, on the elapsed-realtime clock, in nanoseconds. */
    private long mStartNs;

    /** The readings so far, guarded by itself. */
    private final List<Reading> mReadings = new ArrayList<>();

    MotionRecorder(@NonNull Context context) {
        mSensorManager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
    }

    /**
     * Starts reading the sensors for a recording that starts now.
     *
     * @param sensorOrientation the camera sensor's orientation, as Camera2 gives it
     * @param front whether the camera faces the same way as the screen
     */
    @AnyThread
    synchronized void start(int sensorOrientation, boolean front) {
        stop();
        synchronized (mReadings) {
            mReadings.clear();
        }
        mAxes = axes(sensorOrientation, front);
        mStartNs = now();
        if (mSensorManager == null) {
            return;
        }
        Sensor gyroscope = mSensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        Sensor accelerometer = mSensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (gyroscope == null && accelerometer == null) {
            return;
        }
        mThread = new HandlerThread(TAG);
        mThread.start();
        Handler handler = new Handler(mThread.getLooper());
        if (gyroscope != null) {
            mSensorManager.registerListener(this, gyroscope, GYROSCOPE_PERIOD_US, handler);
        }
        if (accelerometer != null) {
            mSensorManager.registerListener(this, accelerometer, ACCELEROMETER_PERIOD_US,
                    handler);
        }
    }

    /** Stops reading the sensors, keeping what was read. */
    @AnyThread
    synchronized void stop() {
        if (mThread == null) {
            return;
        }
        if (mSensorManager != null) {
            mSensorManager.unregisterListener(this);
        }
        if (Build.VERSION.SDK_INT >= 18) {
            mThread.quitSafely();
        } else {
            mThread.quit();
        }
        mThread = null;
    }

    /** Whether the sensors are being read. */
    @AnyThread
    synchronized boolean isRecording() {
        return mThread != null;
    }

    /** Stops, and forgets what was read. */
    @AnyThread
    void discard() {
        stop();
        synchronized (mReadings) {
            mReadings.clear();
        }
    }

    /** Stops, and hands over what was read, for {@link #write} to put in the recording. */
    @AnyThread
    @NonNull
    List<Reading> takeReadings() {
        stop();
        synchronized (mReadings) {
            List<Reading> readings = new ArrayList<>(mReadings);
            mReadings.clear();
            return readings;
        }
    }

    /** When the recording started, on the elapsed-realtime clock, in nanoseconds. */
    @AnyThread
    long getStartNs() {
        return mStartNs;
    }

    /**
     * Writes readings into a recording as its motion track, as {@link #write} does, with a
     * failure logged: the recording is still whole without it.
     *
     * @return whether a track was written
     */
    @WorkerThread
    static boolean writeQuietly(@NonNull File video, @NonNull List<Reading> readings,
            long startNs) {
        try {
            return write(video, readings, startNs);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Unable to write the camera's motion into " + video, e);
            return false;
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        int type = event.sensor.getType() == Sensor.TYPE_GYROSCOPE
                ? MediaTags.MotionSample.TYPE_GYROSCOPE
                : MediaTags.MotionSample.TYPE_ACCELEROMETER;
        record(type, event.timestamp, event.values);
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    /** Keeps a reading, turned into the camera's axes. */
    @VisibleForTesting
    void record(@MediaTags.MotionSample.Type int type, long timeNs, @NonNull float[] device) {
        double[] camera = toCamera(mAxes, device);
        synchronized (mReadings) {
            if (mReadings.size() < MAX_READINGS) {
                mReadings.add(new Reading(type, timeNs, camera));
            }
        }
    }

    /**
     * Now, on the elapsed-realtime clock sensor events are stamped with, in nanoseconds. Before
     * Android 4.2 that clock has only milliseconds to give.
     */
    private static long now() {
        return Build.VERSION.SDK_INT >= 17 ? SystemClock.elapsedRealtimeNanos()
                : SystemClock.elapsedRealtime() * 1_000_000L;
    }

    /** Sets when the recording started, for tests that make up readings. */
    @VisibleForTesting
    void setStartNs(long startNs) {
        mStartNs = startNs;
    }

    /**
     * The camera's axes in the device's: each of the camera's x, y and z as a whole-number
     * vector of the device's x (right in its natural orientation), y (up) and z (out of the
     * screen).
     */
    @VisibleForTesting
    @NonNull
    static int[][] axes(int sensorOrientation, boolean front) {
        // Upright, the back camera's x is the device's x, its y down the screen and its z away
        // from the user; the front camera looks the other way, so its x and z turn round too.
        int[] x = front ? new int[] {-1, 0, 0} : new int[] {1, 0, 0};
        int[] y = {0, -1, 0};
        int[] z = front ? new int[] {0, 0, 1} : new int[] {0, 0, -1};
        // The sensor's orientation is how far its picture turns clockwise to stand upright, so
        // the picture's x is the upright x turned back by that much.
        int turns = (((sensorOrientation / 90) % 4) + 4) % 4;
        for (int i = 0; i < turns; i++) {
            int[] nextX = y;
            int[] nextY = negate(x);
            x = nextX;
            y = nextY;
        }
        return new int[][] {x, y, z};
    }

    private static int[] negate(@NonNull int[] vector) {
        return new int[] {-vector[0], -vector[1], -vector[2]};
    }

    /** A device reading along the camera's axes. */
    @VisibleForTesting
    @NonNull
    static double[] toCamera(@NonNull int[][] axes, @NonNull float[] device) {
        double[] camera = new double[3];
        for (int axis = 0; axis < 3; axis++) {
            for (int i = 0; i < 3; i++) {
                camera[axis] += axes[axis][i] * (double) device[i];
            }
        }
        return camera;
    }

    /**
     * Writes readings into a video as its CAMM track, each at its time from the start, in
     * order; those before the start are left out, and two at the same microsecond are a
     * microsecond apart.
     */
    @WorkerThread
    @VisibleForTesting
    static boolean write(@NonNull File video, @NonNull List<Reading> readings, long startNs)
            throws IOException {
        List<Reading> sorted = new ArrayList<>(readings);
        Collections.sort(sorted, new Comparator<Reading>() {
            @Override
            public int compare(Reading a, Reading b) {
                return Long.compare(a.timeNs, b.timeNs);
            }
        });
        List<byte[]> samples = new ArrayList<>();
        List<Long> times = new ArrayList<>();
        long previous = -1;
        for (Reading reading : sorted) {
            long timeUs = (reading.timeNs - startNs) / 1000;
            if (timeUs < 0) {
                continue;
            }
            timeUs = Math.max(timeUs, previous + 1);
            previous = timeUs;
            samples.add(CameraMotionTrack.encode(reading.type, reading.values));
            times.add(timeUs);
        }
        if (samples.isEmpty()) {
            return false;
        }
        long[] timesUs = new long[times.size()];
        for (int i = 0; i < timesUs.length; i++) {
            timesUs[i] = times.get(i);
        }
        return Mp4Container.addCameraMotion(video, samples, timesUs);
    }
}
