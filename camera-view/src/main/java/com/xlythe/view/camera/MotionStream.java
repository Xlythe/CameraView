package com.xlythe.view.camera;

import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.IntDef;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/**
 * The camera's motion, live, on the same clock and in the same axes as the frames
 * {@link FrameStream} hands out, for apps that fuse the camera with the gyroscope and
 * accelerometer themselves: visual-inertial odometry, 3D scanning, their own steadying.
 *
 * <p>Each sample arrives as the sensor reads it, on a thread of its own, at the rate a
 * recording reads the sensors: as fast as they go for an app that holds
 * {@code HIGH_SAMPLING_RATE_SENSORS}, and 200 and 50 times a second otherwise. Each frame's
 * {@link FrameStream.Frame#getLensCalibration lens calibration} says where its rays land.</p>
 *
 * <p>Start one with {@link CameraView#startMotionStream}.</p>
 */
public final class MotionStream {
    private static final String TAG = "MotionStream";

    /** How often the camera's axes and clock are asked again, for a lens that switched. */
    private static final long CAMERA_REFRESH_NS = 250_000_000L;

    /** Hears each sample as it arrives. */
    public interface Listener {
        /** Called on the sensors' own thread for each sample, which should not be held up. */
        @WorkerThread
        void onMotion(@NonNull Sample sample);
    }

    /** One reading of the camera's motion. */
    public static final class Sample {
        /** What a sample holds. */
        @IntDef({TYPE_GYROSCOPE, TYPE_ACCELEROMETER, TYPE_LENS_SHIFT})
        @Retention(RetentionPolicy.SOURCE)
        public @interface Type {}

        /**
         * The gyroscope: radians a second around x, y and z, counterclockwise. Numbered as
         * {@link MediaTags.MotionSample#TYPE_GYROSCOPE} is.
         */
        public static final int TYPE_GYROSCOPE = MediaTags.MotionSample.TYPE_GYROSCOPE;

        /**
         * The accelerometer: metres a second squared along x, y and z, gravity included.
         * Numbered as {@link MediaTags.MotionSample#TYPE_ACCELEROMETER} is.
         */
        public static final int TYPE_ACCELEROMETER = MediaTags.MotionSample.TYPE_ACCELEROMETER;

        /**
         * How far optical stabilisation had moved the lens's optical centre along x and y, in
         * focal lengths: times a frame's {@link LensCalibration#getIntrinsics() fx and fy}, in
         * that frame's pixels. Only from a camera that reports it. Numbered past every type
         * Camera Motion Metadata defines.
         */
        public static final int TYPE_LENS_SHIFT = 100;

        /** What the sample holds. */
        @Type private final int mType;

        /** When it was read, on the clock the camera stamps its frames with, in ns. */
        private final long mTimestampNs;

        /** Its values, along x, y and, but for a lens shift, z. */
        @NonNull private final float[] mValues;

        Sample(@Type int type, long timestampNs, @NonNull float[] values) {
            mType = type;
            mTimestampNs = timestampNs;
            mValues = values;
        }

        /** What the sample holds. */
        @Type
        public int getType() {
            return mType;
        }

        /**
         * When it was read, in the given unit, on the clock the camera stamps its frames with:
         * {@code FrameStream.Frame.getImage().getTimestamp()} of a frame exposed at the same
         * moment is the same.
         */
        public long getTimestamp(@NonNull TimeUnit unit) {
            return unit.convert(mTimestampNs, TimeUnit.NANOSECONDS);
        }

        /**
         * Its values, in the axes of the frames as delivered, before any turn
         * {@link FrameStream.Frame#getRotationDegrees} gives them: x to the right, y down and z
         * out of the lens. Three for the gyroscope and accelerometer, two for a lens shift.
         */
        @NonNull
        public float[] getValues() {
            return mValues.clone();
        }

        @NonNull
        @Override
        public String toString() {
            return "Sample{type=" + mType + ", timestampNs=" + mTimestampNs + ", values="
                    + Arrays.toString(mValues) + "}";
        }
    }

    /** The camera whose axes and clock the samples are put in. */
    @NonNull private final ICameraModule mModule;

    /** Hears the samples. */
    @NonNull private final Listener mListener;

    /** The sensors, held while the stream runs. */
    @NonNull private final MotionHistory mHistory;

    /** Hears each reading as the sensors read it. */
    @NonNull private final MotionHistory.Listener mReadings = this::onReading;

    /** The camera's axes, as rows of device axes, as last asked. Guarded by this. */
    @NonNull private int[][] mAxes = MotionRecorder.axes(0, false);

    /** Whether the camera stamps its frames on the elapsed-realtime clock. Guarded by this. */
    private boolean mCameraRealtime;

    /** When the camera's axes and clock were last asked, or a long time ago. Guarded by this. */
    private long mRefreshedNs = Long.MIN_VALUE / 2;

    /** Whether samples are being handed out. */
    private volatile boolean mRunning;

    @MainThread
    MotionStream(@NonNull ICameraModule module, @NonNull Listener listener) {
        mModule = module;
        mListener = listener;
        mHistory = module.motionHistory();
    }

    /** Starts handing out samples. */
    @MainThread
    void start() {
        if (mRunning) {
            return;
        }
        mRunning = true;
        mHistory.addListener(mReadings);
        mHistory.hold();
        mModule.setMotionStream(this);
    }

    /** Stops handing out samples, and lets the sensors go. */
    @MainThread
    void close() {
        if (!mRunning) {
            return;
        }
        mRunning = false;
        mModule.setMotionStream(null);
        mHistory.removeListener(mReadings);
        mHistory.release();
    }

    /** Whether samples are being handed out. */
    @AnyThread
    boolean isRunning() {
        return mRunning;
    }

    /** Hands a reading out, in the camera's axes and on its clock. */
    @WorkerThread
    private void onReading(@NonNull MotionHistory.Reading reading) {
        long elapsedNow = elapsedRealtimeNanos();
        int[][] axes;
        boolean realtime;
        synchronized (this) {
            refresh(elapsedNow);
            axes = mAxes;
            realtime = mCameraRealtime;
        }
        deliver(sample(reading, axes, realtime, elapsedNow, System.nanoTime()));
    }

    /** Asks the camera again for its axes and clock, if it has been a while. */
    @WorkerThread
    private void refresh(long elapsedNow) {
        if (elapsedNow - mRefreshedNs < CAMERA_REFRESH_NS) {
            return;
        }
        mRefreshedNs = elapsedNow;
        mAxes = MotionRecorder.axes(mModule.getSensorOrientation(),
                mModule.isUsingFrontFacingCamera());
        mCameraRealtime = mModule.isCameraClockRealtime();
    }

    /**
     * A reading as a sample: turned from the device's axes into the camera's, and moved to the
     * monotonic clock where the camera stamps its frames on that.
     */
    @VisibleForTesting
    @NonNull
    static Sample sample(@NonNull MotionHistory.Reading reading, @NonNull int[][] axes,
            boolean cameraRealtime, long elapsedNowNs, long monotonicNowNs) {
        double[] camera = MotionRecorder.toCamera(axes, reading.values);
        return new Sample(reading.type == MediaTags.MotionSample.TYPE_GYROSCOPE
                ? Sample.TYPE_GYROSCOPE : Sample.TYPE_ACCELEROMETER,
                MotionHistory.toCameraClock(reading.timeNs, cameraRealtime, elapsedNowNs,
                        monotonicNowNs),
                new float[] {(float) camera[0], (float) camera[1], (float) camera[2]});
    }

    /**
     * Hands out how far optical stabilisation moved the lens's optical centre, as the camera
     * measured it with a frame: each shift in the lens's pixels, along the frame's x and y, at
     * its moment on the camera's clock, which the frames are stamped on too. They are handed out
     * on the sensors' own thread, as every sample is, whichever thread the camera reports on.
     *
     * @param focalX the lens's focal length along x, in its pixels
     * @param focalY its focal length along y
     */
    @AnyThread
    void onLensShifts(@NonNull long[] timestampsNs, @NonNull float[] xShifts,
            @NonNull float[] yShifts, float focalX, float focalY) {
        if (!mRunning || !(focalX > 0) || !(focalY > 0)) {
            return;
        }
        int count = Math.min(timestampsNs.length, Math.min(xShifts.length, yShifts.length));
        Sample[] samples = new Sample[count];
        for (int i = 0; i < count; i++) {
            samples[i] = new Sample(Sample.TYPE_LENS_SHIFT, timestampsNs[i],
                    new float[] {xShifts[i] / focalX, yShifts[i] / focalY});
        }
        mHistory.post(new Delivery(samples));
    }

    /** Hands samples out on the sensors' own thread. */
    private final class Delivery implements Runnable {
        /** The samples, in the order the camera measured them. */
        @NonNull private final Sample[] mSamples;

        Delivery(@NonNull Sample[] samples) {
            mSamples = samples;
        }

        @WorkerThread
        @Override
        public void run() {
            for (Sample sample : mSamples) {
                deliver(sample);
            }
        }
    }

    /** Hands a sample to the listener, which may throw without ending the stream. */
    @WorkerThread
    private void deliver(@NonNull Sample sample) {
        if (!mRunning) {
            return;
        }
        try {
            mListener.onMotion(sample);
        } catch (RuntimeException e) {
            Log.w(TAG, "The motion stream's listener failed", e);
        }
    }

    /** Now, on the elapsed-realtime clock sensor events are stamped with, in nanoseconds. */
    private static long elapsedRealtimeNanos() {
        return Build.VERSION.SDK_INT >= 17 ? SystemClock.elapsedRealtimeNanos()
                : SystemClock.elapsedRealtime() * 1_000_000L;
    }
}
