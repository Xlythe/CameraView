package com.xlythe.view.camera;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;

import androidx.annotation.AnyThread;
import androidx.annotation.GuardedBy;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * Reads the gyroscope and accelerometer for as long as anything holds it, and keeps the last few
 * seconds of what they read, in the device's axes and on the elapsed-realtime clock their events
 * are stamped with.
 *
 * <p>A picture taken in a burst asks it for the readings over its own exposure, which come in
 * after the picture is taken, so the readings are kept a while rather than handed out as they
 * arrive. Each holder starts the sensors if none was holding them, and the last to let go stops
 * them, so nothing is read while nothing wants it.</p>
 *
 * <p>It reads at the rate a recording does: as fast as the sensors go for an app that holds
 * {@code HIGH_SAMPLING_RATE_SENSORS}, and 200 and 50 times a second otherwise.</p>
 */
final class MotionHistory implements SensorEventListener {
    private static final String TAG = "MotionHistory";

    /** How long readings are kept: long enough for the slowest picture to come back for them. */
    @VisibleForTesting
    static final long KEPT_NS = 4_000_000_000L;

    /** How often the gyroscope is read without the permission: 200 times a second. */
    private static final int GYROSCOPE_PERIOD_US = 5_000;

    /** How often the accelerometer is read without it: 50 times a second. */
    private static final int ACCELEROMETER_PERIOD_US = 20_000;

    /**
     * How many readings fit: four seconds of both sensors at a thousand times a second, which
     * no phone's sensors outrun.
     */
    private static final int CAPACITY = 8_000;

    /** One reading, in the device's axes. */
    static final class Reading {
        /** A gyroscope's or accelerometer's type, as CAMM numbers them. */
        @MediaTags.MotionSample.Type
        final int type;

        /** When the sensor read it, on the elapsed-realtime clock, in nanoseconds. */
        final long timeNs;

        /** What it read, along the device's x, y and z. */
        @NonNull
        final float[] values;

        Reading(@MediaTags.MotionSample.Type int type, long timeNs, @NonNull float[] values) {
            this.type = type;
            this.timeNs = timeNs;
            this.values = values;
        }
    }

    /** Hears each reading as it arrives, on the sensors' own thread. */
    interface Listener {
        /** A reading, in the device's axes, on the elapsed-realtime clock. */
        @WorkerThread
        void onReading(@NonNull Reading reading);
    }

    /** Whoever hears each reading as it arrives. */
    private final List<Listener> mListeners = new CopyOnWriteArrayList<>();

    /** The sensors, or null where the device has no sensor service. */
    @Nullable
    private final SensorManager mSensorManager;

    /** The app, which says whether it may read the sensors at their full rate. */
    @NonNull
    private final Context mContext;

    /** Where sensor events arrive, while held. Guarded by this. */
    @Nullable
    private HandlerThread mThread;

    /** Runs work on {@link #mThread}, while held. Guarded by this. */
    @Nullable
    private Handler mHandler;

    /** How many hold the sensors. Guarded by this. */
    private int mHolders;

    /** The readings' types, a ring of {@link #CAPACITY}. Guarded by this. */
    private final int[] mTypes = new int[CAPACITY];

    /** The readings' times. Guarded by this. */
    private final long[] mTimes = new long[CAPACITY];

    /** The readings' values, three to a reading. Guarded by this. */
    private final float[] mValues = new float[CAPACITY * 3];

    /** Where the next reading goes in the ring. Guarded by this. */
    private int mNext;

    /** How many readings the ring holds. Guarded by this. */
    private int mCount;

    /** When the latest reading kept was read, in nanoseconds. Guarded by this. */
    private long mLatestNs = Long.MIN_VALUE;

    /** Whether the gyroscope is reading, so a wait for readings waits for its. Guarded by this. */
    private boolean mGyroscopeRegistered;

    /** When the latest gyroscope reading kept was read, in nanoseconds. Guarded by this. */
    private long mLatestGyroNs = Long.MIN_VALUE;

    MotionHistory(@NonNull Context context) {
        Context application = context.getApplicationContext();
        mContext = application == null ? context : application;
        mSensorManager = (SensorManager) mContext.getSystemService(Context.SENSOR_SERVICE);
    }

    /** Starts the sensors, unless something already holds them. */
    @AnyThread
    synchronized void hold() {
        if (mHolders++ > 0 || mSensorManager == null) {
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
        mHandler = handler;
        boolean fullRate = MotionRecorder.mayReadAtFullRate(mContext);
        if (gyroscope != null) {
            mGyroscopeRegistered = mSensorManager.registerListener(this, gyroscope,
                    MotionRecorder.periodUs(gyroscope, GYROSCOPE_PERIOD_US, fullRate), handler);
        }
        if (accelerometer != null) {
            mSensorManager.registerListener(this, accelerometer,
                    MotionRecorder.periodUs(accelerometer, ACCELEROMETER_PERIOD_US, fullRate),
                    handler);
        }
    }

    /**
     * Lets go of the sensors, which stops them and forgets what they read if nothing else holds
     * them.
     */
    @AnyThread
    synchronized void release() {
        if (mHolders == 0 || --mHolders > 0) {
            return;
        }
        if (mSensorManager != null) {
            mSensorManager.unregisterListener(this);
        }
        if (mThread != null) {
            if (Build.VERSION.SDK_INT >= 18) {
                mThread.quitSafely();
            } else {
                mThread.quit();
            }
            mThread = null;
            mHandler = null;
        }
        mNext = 0;
        mCount = 0;
        mLatestNs = Long.MIN_VALUE;
        mLatestGyroNs = Long.MIN_VALUE;
        mGyroscopeRegistered = false;
        // Nothing more will be read for anyone waiting.
        notifyAll();
    }

    /** Hears each reading from now on, as it arrives, until removed. */
    @AnyThread
    void addListener(@NonNull Listener listener) {
        mListeners.add(listener);
    }

    /** Stops telling a listener of readings. */
    @AnyThread
    void removeListener(@NonNull Listener listener) {
        mListeners.remove(listener);
    }

    /**
     * A moment on the elapsed-realtime clock sensor events are stamped with, on a camera's clock:
     * the same where the camera stamps its frames on it, and otherwise on the monotonic clock,
     * which stops while the device sleeps.
     *
     * @param cameraRealtime whether the camera stamps its frames on the elapsed-realtime clock
     */
    @AnyThread
    static long toCameraClock(long elapsedNs, boolean cameraRealtime, long elapsedNowNs,
            long monotonicNowNs) {
        return cameraRealtime ? elapsedNs : elapsedNs - (elapsedNowNs - monotonicNowNs);
    }

    /**
     * Runs work on the sensors' own thread, after the readings already there, while anything
     * holds the sensors; otherwise drops it.
     */
    @AnyThread
    synchronized void post(@NonNull Runnable work) {
        if (mHandler != null) {
            mHandler.post(work);
        }
    }

    /** Whether the device has a gyroscope or an accelerometer to read. */
    @AnyThread
    static boolean hasSensors(@NonNull Context context) {
        SensorManager sensors = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        return sensors != null && (sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null
                || sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null);
    }

    /** Whether anything holds the sensors. */
    @AnyThread
    synchronized boolean isHeld() {
        return mHolders > 0;
    }

    /**
     * Whether readings are kept or may still come: a sensor that is reading can deliver its first
     * reading after a burst's first picture is written.
     */
    @AnyThread
    synchronized boolean canRead() {
        return mCount > 0 || mHandler != null;
    }

    /**
     * When the readings a wait is for run to: the gyroscope's, while it reads. The accelerometer
     * delivers in batches that can arrive ahead of the gyroscope's readings over the same moment,
     * and the motion over a picture is mostly its turn.
     */
    @GuardedBy("this")
    private long throughNs() {
        return mGyroscopeRegistered ? mLatestGyroNs : mLatestNs;
    }

    /** Whether any readings are kept. */
    @AnyThread
    synchronized boolean hasReadings() {
        return mCount > 0;
    }

    /**
     * Waits until a reading at or after a moment on the elapsed-realtime clock has come in, by
     * which time the readings up to it have too: sensor events arrive a little after they are
     * read, and a picture can come back before the end of its exposure has been read.
     *
     * @param deadlineNanos when to give up, on {@link System#nanoTime()}'s clock
     * @return whether such a reading came; false at once while nothing holds the sensors
     */
    @WorkerThread
    synchronized boolean awaitReadingSince(long timeNs, long deadlineNanos) {
        while (mHolders > 0 && throughNs() < timeNs) {
            long left = deadlineNanos - System.nanoTime();
            if (left <= 0) {
                return false;
            }
            try {
                TimeUnit.NANOSECONDS.timedWait(this, left);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return throughNs() >= timeNs;
    }

    /**
     * The readings kept from one moment to another, inclusive, on the elapsed-realtime clock, in
     * the order they were read.
     */
    @AnyThread
    @NonNull
    synchronized List<Reading> between(long fromNs, long toNs) {
        List<Reading> readings = new ArrayList<>();
        int first = (mNext - mCount + CAPACITY) % CAPACITY;
        for (int i = 0; i < mCount; i++) {
            int at = (first + i) % CAPACITY;
            long timeNs = mTimes[at];
            if (timeNs >= fromNs && timeNs <= toNs) {
                readings.add(new Reading(mTypes[at], timeNs, new float[] {
                        mValues[at * 3], mValues[at * 3 + 1], mValues[at * 3 + 2]}));
            }
        }
        return readings;
    }

    @Override
    public void onSensorChanged(@NonNull SensorEvent event) {
        int type = event.sensor.getType() == Sensor.TYPE_GYROSCOPE
                ? MediaTags.MotionSample.TYPE_GYROSCOPE
                : MediaTags.MotionSample.TYPE_ACCELEROMETER;
        record(type, event.timestamp, event.values);
        if (!mListeners.isEmpty() && event.values.length >= 3) {
            Reading reading = new Reading(type, event.timestamp, new float[] {
                    event.values[0], event.values[1], event.values[2]});
            for (Listener listener : mListeners) {
                listener.onReading(reading);
            }
        }
    }

    @Override
    public void onAccuracyChanged(@NonNull Sensor sensor, int accuracy) {}

    /**
     * Keeps a reading, and forgets those older than {@link #KEPT_NS} before it, or the oldest when
     * the ring is full.
     */
    @VisibleForTesting
    synchronized void record(@MediaTags.MotionSample.Type int type, long timeNs,
            @NonNull float[] values) {
        if (values.length < 3) {
            return;
        }
        while (mCount > 0 && mTimes[(mNext - mCount + CAPACITY) % CAPACITY] < timeNs - KEPT_NS) {
            mCount--;
        }
        mTypes[mNext] = type;
        mTimes[mNext] = timeNs;
        mValues[mNext * 3] = values[0];
        mValues[mNext * 3 + 1] = values[1];
        mValues[mNext * 3 + 2] = values[2];
        mNext = (mNext + 1) % CAPACITY;
        mCount = Math.min(mCount + 1, CAPACITY);
        mLatestNs = Math.max(mLatestNs, timeNs);
        if (type == MediaTags.MotionSample.TYPE_GYROSCOPE) {
            mLatestGyroNs = Math.max(mLatestGyroNs, timeNs);
        }
        notifyAll();
    }
}
