package com.xlythe.view.camera;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Records the gyroscope and accelerometer while a video records, and writes what they read into
 * it as a Camera Motion Metadata track when it is done, so the video can be steadied afterwards
 * the way phone makers steady theirs, from the camera's own motion.
 *
 * <p>Readings are turned from the device's axes into the camera's, as CAMM defines them: x to
 * the right of the picture the video stores, y down it and z out of the lens, with the sensor's
 * orientation and which way the lens faces taken into account. A recorder stores either the
 * sensor's own picture, tagged with the turn that stands it upright, or the picture already
 * turned, so which one it stored is read from the file's turn once it is written. A picture
 * stored mirrored, as a front camera's preview is, is taken flipped back, since mirrored axes
 * would not be right-handed.</p>
 *
 * <p>Each reading's time is its sensor event's, on the elapsed-realtime clock, counted from the
 * capture of the video's first frame, and put where that frame is on the movie's clock, so the
 * readings line up with the frames that show the motion. A reading from before that frame is
 * left out, since a track has no time before the movie's start.</p>
 *
 * <p>Which frame is the video's first is not something a recorder says. It drops frames while
 * its encoder starts, a tenth of a second or more after it is asked to record, and the old
 * camera API's recorder takes none until the camera has reconfigured its streams for it, most
 * of a second later. Its last frame is better defined: the platform's recorders keep every frame
 * captured before they are told to stop, and none after. So each backend says when its recorder
 * started and stopped, and when the camera captured each frame, and the first frame's capture
 * is counted back from the last frame captured before the stop, by how far apart the movie's
 * own first and last frames are. The movie keeps the camera's timestamps, so that span is the
 * camera's, whatever frames were dropped in between. Where the stop is not known, as when the
 * recorder ends on its own at a limit, the first frame captured once the recorder started
 * stands in.</p>
 *
 * <p>CameraX's recorder takes the frames captured from its own start, and says it started only
 * afterwards, on the main thread, which can be busy then: by the time it is heard, the movie's
 * first frames can have been captured. So its frames are heard of from the moment it is asked to
 * start, and those captured before it said so are matched against the movie's with the rest,
 * though the first frame that stands in is still the first captured once it said so.</p>
 *
 * <p>An encoder that falls behind can drop the last frames as well as the first, which leaves
 * that count short. Where every frame was heard of as the camera captured it, the movie's own
 * frame times are matched against the frames heard of, near the count's answer: a camera that
 * captures frames unevenly leaves a pattern only one start fits, and one that captures them
 * evenly fits every frame equally, so the count stands, on the nearest frame.</p>
 *
 * <p>The old camera API's module hears of a frame only as the preview shows it: a frame or more
 * after its capture, and not at all while the main thread waits on the recorder's stop. So there
 * the frames captured between the last one heard of and the stop are counted along the movie's
 * own frame interval.</p>
 *
 * <p>A slow-motion movie shows each moment for longer than it took, by its capture rate over the
 * rate it plays at, and its readings are spread out by as much, so they still line up with its
 * frames. Their values stay as the sensors read them, per second of capture.</p>
 *
 * <p>An app that holds {@code HIGH_SAMPLING_RATE_SENSORS} has both sensors read as fast as they
 * go, typically 400 to 1,000 times a second, which gives a rolling shutter's rows ten readings or
 * more a frame. Without it, Android caps them at 200 a second, and the rates stay as they are.
 * The readings kept are capped either way: once a recording reaches the cap, each sensor's
 * readings so far are merged in pairs, and from then on each pair as it arrives, so the track
 * still covers the whole recording, at half the rate, and keeps what the readings integrate
 * to.</p>
 *
 * <p>A paused recorder keeps no frame captured during the pause, and stamps the frames after it
 * earlier by the time it left out, so the movie plays straight through. Each backend says when
 * its recorder paused and resumed, and how much of the pause the recorder keeps, and every time
 * here, of a reading or a frame, is put on that same clock before anything is timed from it: a
 * reading from during a pause is left out, and one after it is moved back as its frames are.
 * The recorder times its pauses by its own clock, a few milliseconds from the one here, so only
 * the movie's frames from before the first pause are matched against those heard of.</p>
 */
final class MotionRecorder implements SensorEventListener {
    private static final String TAG = "MotionRecorder";

    /** How often the gyroscope is read: 200 times a second, the most without a permission. */
    private static final int GYROSCOPE_PERIOD_US = 5_000;

    /** How often the accelerometer is read: 50 times a second, enough for which way is down. */
    private static final int ACCELEROMETER_PERIOD_US = 20_000;

    /**
     * The permission that lifts Android 12's cap of 200 readings a second on motion sensors. A
     * normal permission: an app that declares it in its manifest holds it.
     */
    static final String HIGH_SAMPLING_RATE_SENSORS =
            "android.permission.HIGH_SAMPLING_RATE_SENSORS";

    /** How many sample types CAMM numbers, which index the readings being merged. */
    private static final int TYPE_COUNT = 8;

    /**
     * The longest the frames heard of as the preview showed them may stop short of the
     * recorder's stop and still be counted on to it: half a second. Longer, and the camera
     * itself paused, rather than the preview.
     */
    private static final long MAX_UNSEEN_NS = 500_000_000L;

    /**
     * How long before the old API's recorder is told to stop a frame must have been captured to
     * reach it in time: 20 ms. Its frames reach it some time after their capture, and it stops
     * taking them when told; on the emulator, one captured 29 ms before the stop was kept and one
     * captured 10 ms before it was not.
     */
    private static final long STOP_DELIVERY_NS = 20_000_000L;

    /** How many of a movie's last frame intervals give its frame interval near its end. */
    private static final int END_INTERVALS = 15;

    /**
     * How far before the counted start the movie's frames are matched, and after it where the
     * recorder's stop isn't known: a second.
     */
    private static final long MATCH_REACH_NS = 1_000_000_000L;

    /**
     * How many of the movie's frame intervals a start may lie past the one that has its last
     * frame land on the recorder's stop. The recorder keeps no frame captured after its stop, so
     * a start any later has the movie outrun it; the frames allow for a frame captured as the
     * stop was noted. The stop bounds it rather than the last frame heard of, since frames
     * captured before the stop can go unheard: up to a quarter of a second of them on an API 28
     * emulator.
     */
    private static final int MATCH_LATE_FRAMES = 2;

    /** How close a movie frame must land to a frame heard of to match it: 2 ms. */
    private static final long MATCH_TOLERANCE_NS = 2_000_000L;

    /**
     * How close, finest first, a movie frame may land to a frame heard of for a clear match. A
     * movie keeps each frame's capture time to the microsecond, so the right start lands most of
     * its frames within 30 us, where Camera2's frames on an emulator come so evenly that within
     * {@link #MATCH_TOLERANCE_NS} every start a whole frame off lands all of them too.
     */
    private static final long[] CLEAR_TOLERANCES_NS = {30_000L, 300_000L};

    /** The fewest of a movie's frames a clear match lands. */
    private static final int MIN_CLEAR_FRAMES = 6;

    /**
     * How many of the movie's first frames each try every frame heard of near the count as
     * theirs, for a clear match. Camera2's recorder on API 28 stamps the movie's first frame
     * up to 16 ms from when it was captured, though it keeps the rest to their capture times.
     */
    private static final int MATCH_SEEDS = 8;

    /** The most of a movie's frames matched against those heard of, evenly picked. */
    private static final int MATCH_FRAMES = 2_000;

    /** The most frames heard of that are kept: an hour at 120 frames a second. */
    private static final int MAX_FRAMES = 3600 * 120;

    /** The most readings kept: an hour of both sensors, about 64 MB of moov at most. */
    private static final int MAX_READINGS = 3600 * (1_000_000 / GYROSCOPE_PERIOD_US
            + 1_000_000 / ACCELEROMETER_PERIOD_US);

    /** One reading, already in the camera's axes. */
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

    /** When the sensors started, on the elapsed-realtime clock, in nanoseconds. */
    private long mStartNs;

    /**
     * How much longer the movie shows a moment than it took: its capture rate over the rate it
     * plays at for slow motion, and 1 otherwise. Guarded by this recorder.
     */
    private double mTimeScale = 1;

    /**
     * How far the sensor's picture turns clockwise to stand upright, unmirrored, as the
     * recording starts: the turn a recorder that stores the sensor's picture tags its file with.
     * Guarded by this recorder.
     */
    private int mUprightTurn;

    /** Whether the recording's camera faces the same way as the screen. Guarded by this. */
    private boolean mFront;

    /**
     * Whether the frames heard of are those the preview showed, which come late and skip some,
     * rather than every frame the camera captured. Guarded by this recorder.
     */
    private boolean mFramesShown;

    /**
     * When the recorder started taking frames, on the elapsed-realtime clock, in nanoseconds, or
     * -1 until it has. Guarded by this recorder.
     */
    private long mRecorderStartNs = -1;

    /**
     * When the frames heard of start being kept, on the elapsed-realtime clock, in nanoseconds:
     * when the recorder was asked to start, for one that says only later that it has, or else
     * when it started; -1 until either. Guarded by this recorder.
     */
    private long mHeardFromNs = -1;

    /**
     * Whether the recorder pauses and resumes on its own thread, a moment after it is told to,
     * as one that says only later that it started does. Where it left each pause out is then
     * found from its frames. Guarded by this recorder.
     */
    private boolean mPausesOnItsOwn;

    /**
     * When the camera captured the video's first frame, the first it captured once the recorder
     * started, on the elapsed-realtime clock, in nanoseconds, or -1 until it has. Guarded by
     * this recorder.
     */
    private long mFirstFrameNs = -1;

    /**
     * When the recorder was told to stop, on the elapsed-realtime clock, in nanoseconds, or -1
     * until it has been, or when it ended on its own. Guarded by this recorder.
     */
    private long mRecorderStopNs = -1;

    /**
     * Whether the recorder ended on its own, at a duration or size limit, before it was told to
     * stop, so the stop says nothing about its last frame. Guarded by this recorder.
     */
    private boolean mRecorderStoppedItself;

    /**
     * The last frame the camera captured by the time the recorder was told to stop, which is the
     * video's last, on the elapsed-realtime clock, in nanoseconds, or -1 until there is one.
     * Guarded by this recorder.
     */
    private long mLastFrameNs = -1;

    /**
     * When each frame heard of since {@link #mHeardFromNs} was captured, on the elapsed-realtime
     * clock, in nanoseconds, the first {@link #mFrameCount} in use. Guarded by this recorder.
     */
    @NonNull
    private long[] mFrames = new long[0];

    /** How many of {@link #mFrames} are in use. Guarded by this recorder. */
    private int mFrameCount;

    /**
     * How long the sensor took to read out the last frame heard of, in nanoseconds, or 0 until
     * a backend says. Guarded by this recorder.
     */
    private long mReadoutNs;

    /** The readings so far, guarded by itself. */
    private final List<Reading> mReadings = new ArrayList<>();

    /**
     * How many of each sensor's readings make one that is kept: 1, doubled each time the
     * readings reach their cap and are merged in pairs. Guarded by {@link #mReadings}.
     */
    private int mStride = 1;

    /**
     * The readings each sensor gave since its last kept one, by CAMM type, summed: how many, and
     * their times and values, merged into one when there are {@link #mStride} of them. Guarded
     * by {@link #mReadings}.
     */
    private final int[] mHeldCounts = new int[TYPE_COUNT];

    /** See {@link #mHeldCounts}. */
    private final long[] mHeldTimes = new long[TYPE_COUNT];

    /** See {@link #mHeldCounts}, three values to a type. */
    private final double[] mHeldValues = new double[TYPE_COUNT * 3];

    /** The app, which says whether it may read the sensors at their full rate. */
    @NonNull
    private final Context mContext;

    /**
     * Whether the app may read the sensors faster than 200 times a second, or null until first
     * asked. Neither its manifest nor a normal permission changes while it runs. Guarded by this.
     */
    @Nullable
    private Boolean mFullRate;

    /**
     * Each time the recorder paused since it started, in order, the last one still open while it
     * is paused. Guarded by this recorder.
     */
    private final List<Pause> mPauses = new ArrayList<>();

    /** Where {@link #recordedNs} puts a moment inside a pause, which the recording leaves out. */
    @VisibleForTesting
    static final long PAUSED = Long.MIN_VALUE;

    /** A time the recorder paused, as it leaves the pause out of its file. */
    static final class Pause {
        /** When the recorder was told to pause, on the elapsed-realtime clock, in nanoseconds. */
        final long startNs;

        /**
         * When it was told to resume, on the elapsed-realtime clock, in nanoseconds, or
         * {@link Long#MAX_VALUE} while it is still paused.
         */
        final long endNs;

        /**
         * How much of the pause the recorder keeps between the last frame before it and the
         * first after it, in nanoseconds. It moves the frames after the pause back by the rest.
         */
        final long keptNs;

        Pause(long startNs, long endNs, long keptNs) {
            this.startNs = startNs;
            this.endNs = endNs;
            this.keptNs = keptNs;
        }

        /** Whether the recorder is still paused. */
        boolean isOpen() {
            return endNs == Long.MAX_VALUE;
        }
    }

    /**
     * The most lens shifts kept: an hour of a camera that measures its lens a thousand times a
     * second, which is more than any reports.
     */
    private static final int MAX_LENS_SHIFTS = 3600 * 1000;

    /** How far optical stabilisation moved the lens's optical centre at one moment. */
    static final class LensShift {
        /** When it was measured, on the elapsed-realtime clock, in nanoseconds. */
        final long timeNs;

        /** How far, in pixels of the sensor's active array, along its rows. */
        final float x;

        /** How far, in pixels of the sensor's active array, down its columns. */
        final float y;

        /**
         * The width of the part of the active array the frame's picture was cut from, in its
         * pixels, which says how many of them each of the video's pixels spans.
         */
        final float regionWidth;

        /** The height of the part of the active array the frame's picture was cut from. */
        final float regionHeight;

        LensShift(long timeNs, float x, float y, float regionWidth, float regionHeight) {
            this.timeNs = timeNs;
            this.x = x;
            this.y = y;
            this.regionWidth = regionWidth;
            this.regionHeight = regionHeight;
        }
    }

    /** The lens shifts so far, in the order the camera reported them, guarded by itself. */
    private final List<LensShift> mLensShifts = new ArrayList<>();

    /** Where a recording's motion is timed from, as it stood when the recording ended. */
    static final class Anchors {
        /**
         * The first frame captured once the recorder started, on the elapsed-realtime clock, or
         * the best stand-in for it; see {@link #getStartNs}.
         */
        final long firstFrameNs;

        /**
         * The last frame heard of that was captured before the recorder was told to stop, on the
         * elapsed-realtime clock, or -1 when that is not known.
         */
        final long lastFrameNs;

        /**
         * When the recorder was told to stop, on the elapsed-realtime clock, or -1 when that is
         * not known.
         */
        final long stopNs;

        /**
         * Whether the frames were heard of as the preview showed them, so the last captured
         * before the stop may be a later one than {@link #lastFrameNs}.
         */
        final boolean framesShown;

        /** When the sensors started, before which no frame can be the video's. */
        final long earliestNs;

        /**
         * How much longer the movie shows a moment than it took: its capture rate over the rate
         * it plays at for slow motion, and 1 otherwise.
         */
        final double timeScale;

        /**
         * How far the sensor's picture turned clockwise to stand upright, unmirrored, as the
         * recording started.
         */
        final int uprightTurn;

        /** Whether the recorder stored the picture mirrored, as a front camera's preview is. */
        final boolean mirrored;

        /**
         * When each frame heard of since the recorder started, or since it was asked to start
         * for one that says only later that it has, was captured, rising, on the
         * elapsed-realtime clock.
         */
        @NonNull
        final long[] frames;

        /** How long the sensor took to read a frame out, in nanoseconds, or 0 if not said. */
        final long readoutNs;

        /**
         * Where the recorder first paused, on the recording's own clock, or
         * {@link Long#MAX_VALUE} if it never did.
         */
        final long pausedNs;

        /**
         * Where a recorder that pauses on its own thread was told to pause, after its first
         * frame and before it was told to stop, each on the recording's own clock, rising. Empty
         * for any other recorder, whose pauses are left out as they were noted.
         */
        @NonNull
        final long[] pausesNs;

        /** How much of each of {@link #pausesNs} was noted as left out, in nanoseconds. */
        @NonNull
        final long[] leftOutNs;

        Anchors(long firstFrameNs, long lastFrameNs, long stopNs, boolean framesShown,
                long earliestNs, double timeScale, int uprightTurn, boolean mirrored,
                @NonNull long[] frames) {
            this(firstFrameNs, lastFrameNs, stopNs, framesShown, earliestNs, timeScale,
                    uprightTurn, mirrored, frames, 0);
        }

        Anchors(long firstFrameNs, long lastFrameNs, long stopNs, boolean framesShown,
                long earliestNs, double timeScale, int uprightTurn, boolean mirrored,
                @NonNull long[] frames, long readoutNs) {
            this(firstFrameNs, lastFrameNs, stopNs, framesShown, earliestNs, timeScale,
                    uprightTurn, mirrored, frames, readoutNs, Long.MAX_VALUE);
        }

        Anchors(long firstFrameNs, long lastFrameNs, long stopNs, boolean framesShown,
                long earliestNs, double timeScale, int uprightTurn, boolean mirrored,
                @NonNull long[] frames, long readoutNs, long pausedNs) {
            this(firstFrameNs, lastFrameNs, stopNs, framesShown, earliestNs, timeScale,
                    uprightTurn, mirrored, frames, readoutNs, pausedNs, new long[0], new long[0]);
        }

        Anchors(long firstFrameNs, long lastFrameNs, long stopNs, boolean framesShown,
                long earliestNs, double timeScale, int uprightTurn, boolean mirrored,
                @NonNull long[] frames, long readoutNs, long pausedNs, @NonNull long[] pausesNs,
                @NonNull long[] leftOutNs) {
            this.pausedNs = pausedNs;
            this.pausesNs = pausesNs;
            this.leftOutNs = leftOutNs;
            this.firstFrameNs = firstFrameNs;
            this.lastFrameNs = lastFrameNs;
            this.stopNs = stopNs;
            this.framesShown = framesShown;
            this.earliestNs = earliestNs;
            this.timeScale = timeScale;
            this.uprightTurn = uprightTurn;
            this.mirrored = mirrored;
            this.frames = frames;
            this.readoutNs = readoutNs;
        }
    }

    MotionRecorder(@NonNull Context context) {
        Context application = context.getApplicationContext();
        mContext = application == null ? context : application;
        mSensorManager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
    }

    /**
     * Whether the app may read motion sensors at their full rate: from Android 12, whether it
     * holds {@code HIGH_SAMPLING_RATE_SENSORS}; before, when nothing capped the rate, whether
     * its manifest asks for it, which is how an app asks for the full rate.
     */
    @AnyThread
    static boolean mayReadAtFullRate(@NonNull Context context) {
        if (Build.VERSION.SDK_INT >= 31) {
            return context.checkSelfPermission(HIGH_SAMPLING_RATE_SENSORS)
                    == PackageManager.PERMISSION_GRANTED;
        }
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(
                    context.getPackageName(), PackageManager.GET_PERMISSIONS);
            if (info.requestedPermissions != null) {
                for (String permission : info.requestedPermissions) {
                    if (HIGH_SAMPLING_RATE_SENSORS.equals(permission)) {
                        return true;
                    }
                }
            }
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            Log.w(TAG, "Unable to read the app's permissions", e);
        }
        return false;
    }

    /**
     * How often to read a sensor, in microseconds: as fast as it goes when the app may read it at
     * its full rate, and otherwise as often as it is read without the permission, within what
     * the sensor can do, as {@link #periodUs(Sensor, int)} has it.
     *
     * @param cappedUs how often it is read without the permission
     */
    @AnyThread
    static int periodUs(@NonNull Sensor sensor, int cappedUs, boolean fullRate) {
        int fastestUs = sensor.getMinDelay();
        return fullRate && fastestUs > 0 ? fastestUs : periodUs(sensor, cappedUs);
    }

    /** Whether the app may read the sensors at their full rate, asked once. */
    @AnyThread
    private synchronized boolean fullRate() {
        if (mFullRate == null) {
            mFullRate = mayReadAtFullRate(mContext);
        }
        return mFullRate;
    }

    /**
     * Starts reading the sensors for a recording that starts now.
     *
     * @param sensorOrientation the camera sensor's orientation, as Camera2 gives it
     * @param front whether the camera faces the same way as the screen
     * @param timeScale how much longer the movie shows a moment than it took: the capture rate
     *     over the rate it plays at for slow motion, one over the speed for a time-lapse, and 1
     *     otherwise
     * @param uprightTurn how far the sensor's picture turns clockwise to stand upright,
     *     unmirrored, as the recording starts
     */
    @AnyThread
    synchronized void start(int sensorOrientation, boolean front, double timeScale,
            int uprightTurn) {
        stop();
        clearReadings();
        clearLensShifts();
        mAxes = axes(sensorOrientation, front);
        mTimeScale = timeScale > 0 ? timeScale : 1;
        mUprightTurn = uprightTurn;
        mFront = front;
        mFramesShown = false;
        mStartNs = now();
        mRecorderStartNs = -1;
        mHeardFromNs = -1;
        mPausesOnItsOwn = false;
        mFirstFrameNs = -1;
        mRecorderStopNs = -1;
        mRecorderStoppedItself = false;
        mLastFrameNs = -1;
        mFrameCount = 0;
        mReadoutNs = 0;
        mPauses.clear();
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
        boolean fullRate = fullRate();
        if (gyroscope != null) {
            int periodUs = periodUs(gyroscope, GYROSCOPE_PERIOD_US, fullRate);
            mSensorManager.registerListener(this, gyroscope, periodUs, handler);
            if (periodUs != GYROSCOPE_PERIOD_US) {
                Log.d(TAG, "Reading the gyroscope every " + periodUs + " us");
            }
        }
        if (accelerometer != null) {
            int periodUs = periodUs(accelerometer, ACCELEROMETER_PERIOD_US, fullRate);
            mSensorManager.registerListener(this, accelerometer, periodUs, handler);
            if (periodUs != ACCELEROMETER_PERIOD_US) {
                Log.d(TAG, "Reading the accelerometer every " + periodUs + " us");
            }
        }
    }

    /**
     * How often to read a sensor, in microseconds: as often as asked, but never faster than the
     * sensor says it goes. A Galaxy Tab S11's gyroscope, which goes no faster than every 8 ms,
     * gives no readings at all when asked for one every 5, rather than its fastest. A sensor that
     * does not say how fast it goes is read as often as asked.
     */
    @AnyThread
    static int periodUs(@NonNull Sensor sensor, int askedUs) {
        int fastestUs = sensor.getMinDelay();
        return fastestUs > 0 ? Math.max(askedUs, fastestUs) : askedUs;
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
        clearReadings();
        clearLensShifts();
    }

    /**
     * Forgets the readings, and those held to be merged. The lens shifts are handed over apart,
     * after the readings, so they stay.
     */
    @AnyThread
    private void clearReadings() {
        synchronized (mReadings) {
            mReadings.clear();
            mStride = 1;
            Arrays.fill(mHeldCounts, 0);
            Arrays.fill(mHeldTimes, 0);
            Arrays.fill(mHeldValues, 0);
        }
    }

    /** Forgets the lens shifts. */
    @AnyThread
    private void clearLensShifts() {
        synchronized (mLensShifts) {
            mLensShifts.clear();
        }
    }

    /**
     * Notes how far optical stabilisation moved the lens's optical centre during a frame, as
     * the camera measured it while recording, each shift at its moment on the camera's clock.
     *
     * @param regionWidth the width of the part of the active array the frame's picture was cut
     *     from
     * @param regionHeight that part's height
     */
    @AnyThread
    void onLensShifts(@NonNull long[] timestampsNs, @NonNull float[] xShifts,
            @NonNull float[] yShifts, float regionWidth, float regionHeight) {
        onLensShifts(timestampsNs, xShifts, yShifts, regionWidth, regionHeight, monotonicNow(),
                now());
    }

    /** Notes lens shifts, with both clocks read as they arrived. */
    @VisibleForTesting
    void onLensShifts(@NonNull long[] timestampsNs, @NonNull float[] xShifts,
            @NonNull float[] yShifts, float regionWidth, float regionHeight,
            long monotonicNowNs, long elapsedNowNs) {
        if (!isRecording() || !(regionWidth > 0) || !(regionHeight > 0)) {
            return;
        }
        int count = Math.min(timestampsNs.length, Math.min(xShifts.length, yShifts.length));
        synchronized (mLensShifts) {
            for (int i = 0; i < count && mLensShifts.size() < MAX_LENS_SHIFTS; i++) {
                mLensShifts.add(new LensShift(toElapsedRealtime(timestampsNs[i], monotonicNowNs,
                        elapsedNowNs), xShifts[i], yShifts[i], regionWidth, regionHeight));
            }
        }
    }

    /**
     * Hands over the lens shifts measured, and forgets them: on the recording's own clock, as
     * {@link #takeReadings} hands over the readings, with those measured while the recorder was
     * paused left out.
     */
    @AnyThread
    @NonNull
    List<LensShift> takeLensShifts() {
        List<Pause> pauses;
        synchronized (this) {
            pauses = new ArrayList<>(mPauses);
        }
        List<LensShift> shifts;
        synchronized (mLensShifts) {
            shifts = new ArrayList<>(mLensShifts);
            mLensShifts.clear();
        }
        if (pauses.isEmpty()) {
            return shifts;
        }
        List<LensShift> recorded = new ArrayList<>(shifts.size());
        for (LensShift shift : shifts) {
            long timeNs = recordedNs(pauses, shift.timeNs);
            if (timeNs != PAUSED) {
                recorded.add(timeNs == shift.timeNs ? shift : new LensShift(timeNs, shift.x,
                        shift.y, shift.regionWidth, shift.regionHeight));
            }
        }
        return recorded;
    }

    /**
     * Stops, and hands over what was read, for {@link #write} to put in the recording: on the
     * recording's own clock, with what was read while the recorder was paused left out.
     */
    @AnyThread
    @NonNull
    List<Reading> takeReadings() {
        stop();
        List<Pause> pauses;
        synchronized (this) {
            pauses = new ArrayList<>(mPauses);
        }
        List<Reading> readings;
        synchronized (mReadings) {
            readings = new ArrayList<>(mReadings);
            // A sensor's last few readings, short of a whole merge, go in as one.
            for (int type = 0; type < TYPE_COUNT; type++) {
                if (mHeldCounts[type] > 0) {
                    readings.add(heldReading(type));
                }
            }
            clearReadings();
        }
        if (pauses.isEmpty()) {
            return readings;
        }
        List<Reading> recorded = new ArrayList<>(readings.size());
        for (Reading reading : readings) {
            long timeNs = recordedNs(pauses, reading.timeNs);
            if (timeNs != PAUSED) {
                recorded.add(timeNs == reading.timeNs ? reading
                        : new Reading(reading.type, timeNs, reading.values));
            }
        }
        return recorded;
    }

    /**
     * Notes that the recorder is asked to start now, for a recorder that says only later that it
     * has: the frames the camera captures from now on are kept, to be matched against the
     * movie's, since the recorder can take some of them before it says it started.
     */
    @AnyThread
    synchronized void onRecorderStarting() {
        onRecorderStarting(now());
    }

    /** Notes when the recorder was asked to start, on the elapsed-realtime clock. */
    @VisibleForTesting
    synchronized void onRecorderStarting(long elapsedNs) {
        mHeardFromNs = elapsedNs;
        mPausesOnItsOwn = true;
        mFramesShown = false;
        mFrameCount = 0;
    }

    /**
     * Notes that the recorder starts taking frames now: the first frame the camera captures
     * from now on is the video's first.
     */
    @AnyThread
    synchronized void onRecorderStarted() {
        onRecorderStarted(now());
    }

    /**
     * Notes when the recorder started taking frames, on the elapsed-realtime clock. Paused before
     * then, it starts paused, as a recorder told to pause before it started does. The frames
     * heard of since it was asked to start are kept, unless it starts paused, when it keeps none
     * of them.
     */
    @VisibleForTesting
    synchronized void onRecorderStarted(long elapsedNs) {
        boolean paused = isPausedLocked();
        boolean asked = mHeardFromNs >= 0 && mHeardFromNs <= elapsedNs && mRecorderStartNs < 0;
        mRecorderStartNs = elapsedNs;
        mFirstFrameNs = -1;
        mRecorderStopNs = -1;
        mRecorderStoppedItself = false;
        mLastFrameNs = -1;
        mReadoutNs = 0;
        if (!asked || paused) {
            mHeardFromNs = elapsedNs;
            mFramesShown = false;
            mFrameCount = 0;
        }
        mPauses.clear();
        if (paused) {
            mPauses.add(new Pause(elapsedNs, Long.MAX_VALUE, 0));
        }
    }

    /**
     * Notes that the recorder was told to pause, at a moment on the elapsed-realtime clock: it
     * keeps nothing captured from then until it resumes. Does nothing while it is paused.
     */
    @AnyThread
    synchronized void onRecorderPaused(long elapsedNs) {
        if (!isPausedLocked()) {
            mPauses.add(new Pause(elapsedNs, Long.MAX_VALUE, 0));
        }
    }

    /**
     * Notes that the recorder was told to resume, at a moment on the elapsed-realtime clock. Does
     * nothing unless it is paused.
     *
     * @param keptNs how much of the pause the recorder keeps in its file, in nanoseconds: it
     *     stamps what it captures from now on earlier by the rest of the pause
     */
    @AnyThread
    synchronized void onRecorderResumed(long elapsedNs, long keptNs) {
        if (!isPausedLocked()) {
            return;
        }
        Pause pause = mPauses.remove(mPauses.size() - 1);
        mPauses.add(new Pause(pause.startNs, Math.max(elapsedNs, pause.startNs), keptNs));
    }

    /** Whether the recorder is paused. */
    private boolean isPausedLocked() {
        return !mPauses.isEmpty() && mPauses.get(mPauses.size() - 1).isOpen();
    }

    /**
     * A moment on the elapsed-realtime clock, on the recording's own clock: earlier by what each
     * pause before it left out, or {@link #PAUSED} for a moment inside a pause, which the
     * recorder keeps nothing from. A pause begins at its start and ends at its end, from which
     * the recorder takes frames again.
     *
     * @param pauses the recorder's pauses, in order
     */
    @VisibleForTesting
    static long recordedNs(@NonNull List<Pause> pauses, long elapsedNs) {
        return recordedNs(pauses, elapsedNs, false);
    }

    /**
     * A moment on the elapsed-realtime clock, on the recording's own clock, as
     * {@link #recordedNs(List, long)} puts it.
     *
     * @param anchor whether a moment inside a pause is put where the pause began, as an anchor
     *     such as the stop is: one made while paused stands where the recorder last took frames
     */
    private static long recordedNs(@NonNull List<Pause> pauses, long elapsedNs, boolean anchor) {
        long leftOutNs = 0;
        for (Pause pause : pauses) {
            if (elapsedNs < pause.startNs) {
                break;
            }
            if (elapsedNs < pause.endNs) {
                return anchor ? pause.startNs - leftOutNs : PAUSED;
            }
            leftOutNs += pause.endNs - pause.startNs - pause.keptNs;
        }
        return elapsedNs - leftOutNs;
    }

    /**
     * Notes that the recorder is told to stop now: the last frame the camera captured by now is
     * the video's last.
     */
    @AnyThread
    synchronized void onRecorderStopping() {
        onRecorderStopping(now());
    }

    /** Notes when the recorder was told to stop, on the elapsed-realtime clock. */
    @VisibleForTesting
    synchronized void onRecorderStopping(long elapsedNs) {
        if (mRecorderStopNs < 0 && !mRecorderStoppedItself) {
            mRecorderStopNs = elapsedNs;
        }
    }

    /**
     * Notes that the recorder ended on its own, at a limit, before anything told it to stop: the
     * stop that follows comes after its last frame.
     */
    @AnyThread
    synchronized void onRecorderStoppedItself() {
        if (mRecorderStopNs < 0) {
            mRecorderStoppedItself = true;
        }
    }

    /**
     * Notes a frame the camera captured, by its timestamp, which is on the elapsed-realtime
     * clock or the monotonic one as the camera chooses: the first captured once the recorder
     * started stands in for the video's first, and the last captured before it was told to stop
     * is the video's last.
     */
    @AnyThread
    void onFrame(long timestampNs) {
        onFrame(timestampNs, monotonicNow(), now(), false);
    }

    /**
     * Notes a frame the preview has just shown, by its timestamp, as {@link #onFrame(long)}
     * does. The preview shows a frame some time after its capture and skips frames while the
     * main thread is busy, so the frames captured after the last one heard of and before the
     * recorder's stop are counted along the frame interval.
     */
    @AnyThread
    void onShownFrame(long timestampNs) {
        onFrame(timestampNs, monotonicNow(), now(), true);
    }

    /**
     * Notes a frame, with both clocks read as it arrived.
     *
     * @param shown whether it is a frame the preview showed, rather than one heard of as the
     *     camera captured it
     */
    @VisibleForTesting
    synchronized void onFrame(long timestampNs, long monotonicNowNs, long elapsedNowNs,
            boolean shown) {
        if (mHeardFromNs < 0) {
            return;
        }
        mFramesShown |= shown;
        long elapsedNs = toElapsedRealtime(timestampNs, monotonicNowNs, elapsedNowNs);
        if (elapsedNs < mHeardFromNs) {
            return;
        }
        // One captured before the recorder said it started is only matched: the first frame
        // that stands in is one it certainly took.
        if (mRecorderStartNs >= 0 && elapsedNs >= mRecorderStartNs) {
            if (mFirstFrameNs < 0) {
                mFirstFrameNs = elapsedNs;
            }
            if ((mRecorderStopNs < 0 || elapsedNs <= mRecorderStopNs)
                    && elapsedNs > mLastFrameNs) {
                mLastFrameNs = elapsedNs;
            }
        }
        if (mFrameCount < MAX_FRAMES) {
            if (mFrameCount == mFrames.length) {
                mFrames = Arrays.copyOf(mFrames, Math.max(64, mFrames.length * 2));
            }
            mFrames[mFrameCount++] = elapsedNs;
        }
    }

    /**
     * Where the recording's motion is timed from, and how its picture was stored, as it stands
     * now. Read once every frame captured before the stop has been heard.
     *
     * <p>Every time in it is on the recording's own clock, which leaves out what the recorder
     * left out of each pause, and the frames heard of during a pause are left out, as the
     * recorder left them out. A stop made while paused stands where the pause began.</p>
     *
     * @param frontMirrored whether the recorder stores a front camera's picture mirrored
     */
    @AnyThread
    @NonNull
    synchronized Anchors getAnchors(boolean frontMirrored) {
        boolean stopKnown = mRecorderStopNs >= 0 && !mRecorderStoppedItself;
        long[] frames = Arrays.copyOf(mFrames, mFrameCount);
        Arrays.sort(frames);
        long firstFrameNs = getStartNs();
        long lastFrameNs = stopKnown ? mLastFrameNs : -1;
        long stopNs = stopKnown ? mRecorderStopNs : -1;
        long earliestNs = mStartNs;
        long pausedNs = Long.MAX_VALUE;
        long[] pausesNs = new long[0];
        long[] leftOutNs = new long[0];
        if (!mPauses.isEmpty()) {
            long[] recorded = recordedFrames(mPauses, frames);
            // Paused as it started, the recorder's first frame is the first after the pause.
            long resumedFrameNs = mFirstFrameNs >= 0
                    && recordedNs(mPauses, mFirstFrameNs) == PAUSED
                    ? firstRecordedFrame(mPauses, frames, mRecorderStartNs) : -1;
            firstFrameNs = resumedFrameNs >= 0 ? recordedNs(mPauses, resumedFrameNs)
                    : recordedNs(mPauses, firstFrameNs, true);
            if (lastFrameNs >= 0 && recordedNs(mPauses, lastFrameNs) == PAUSED) {
                // Stopped while paused, or before a frame came after the pause: the recorder's
                // last frame is the last before it.
                lastFrameNs = lastRecordedFrame(mPauses, frames, mRecorderStopNs);
            }
            lastFrameNs = lastFrameNs < 0 ? -1 : recordedNs(mPauses, lastFrameNs);
            stopNs = stopNs < 0 ? -1 : recordedNs(mPauses, stopNs, true);
            earliestNs = recordedNs(mPauses, mStartNs, true);
            // A pause before the first frame, as one the recorder started in, moves every frame
            // alike, so the first pause the frames are timed through is the first after it.
            for (Pause pause : mPauses) {
                long startNs = recordedNs(mPauses, pause.startNs, true);
                if (startNs > firstFrameNs) {
                    pausedNs = startNs;
                    break;
                }
            }
            StringBuilder pauses = new StringBuilder();
            for (Pause pause : mPauses) {
                pauses.append(' ').append(pause.startNs).append('-')
                        .append(pause.isOpen() ? "stop" : Long.toString(pause.endNs))
                        .append(" (").append(pause.keptNs).append(" ns kept)");
            }
            Log.d(TAG, "Leaving the recorder's pauses out of the camera's motion:" + pauses);
            frames = recorded;
            if (mPausesOnItsOwn) {
                int count = 0;
                pausesNs = new long[mPauses.size()];
                leftOutNs = new long[mPauses.size()];
                for (Pause pause : mPauses) {
                    long startNs = recordedNs(mPauses, pause.startNs, true);
                    // A pause still open at the stop has no frames after it to place.
                    if (startNs > firstFrameNs && !pause.isOpen()
                            && (stopNs < 0 || startNs < stopNs)) {
                        pausesNs[count] = startNs;
                        leftOutNs[count] = pause.endNs - pause.startNs - pause.keptNs;
                        count++;
                    }
                }
                pausesNs = Arrays.copyOf(pausesNs, count);
                leftOutNs = Arrays.copyOf(leftOutNs, count);
            }
        }
        return new Anchors(firstFrameNs, lastFrameNs, stopNs, mFramesShown, earliestNs,
                mTimeScale, mUprightTurn, mFront && frontMirrored, frames, mReadoutNs, pausedNs,
                pausesNs, leftOutNs);
    }

    /**
     * The frames heard of that the recorder kept, those captured outside its pauses, on the
     * recording's own clock.
     *
     * @param heardNs when each frame heard of was captured, rising, on the elapsed-realtime clock
     */
    @NonNull
    private static long[] recordedFrames(@NonNull List<Pause> pauses, @NonNull long[] heardNs) {
        long[] recorded = new long[heardNs.length];
        int count = 0;
        for (long frameNs : heardNs) {
            long recordedNs = recordedNs(pauses, frameNs);
            if (recordedNs != PAUSED) {
                recorded[count++] = recordedNs;
            }
        }
        return Arrays.copyOf(recorded, count);
    }

    /**
     * The first frame heard of that the recorder kept from a moment on, on the elapsed-realtime
     * clock, or -1 if none.
     *
     * @param heardNs when each frame heard of was captured, rising, on the elapsed-realtime clock
     */
    private static long firstRecordedFrame(@NonNull List<Pause> pauses, @NonNull long[] heardNs,
            long fromNs) {
        for (long frameNs : heardNs) {
            if (frameNs >= fromNs && recordedNs(pauses, frameNs) != PAUSED) {
                return frameNs;
            }
        }
        return -1;
    }

    /**
     * The last frame heard of that the recorder kept by a moment, on the elapsed-realtime clock,
     * or -1 if none.
     *
     * @param heardNs when each frame heard of was captured, rising, on the elapsed-realtime clock
     */
    private static long lastRecordedFrame(@NonNull List<Pause> pauses, @NonNull long[] heardNs,
            long byNs) {
        for (int i = heardNs.length - 1; i >= 0; i--) {
            if (heardNs[i] <= byNs && recordedNs(pauses, heardNs[i]) != PAUSED) {
                return heardNs[i];
            }
        }
        return -1;
    }

    /**
     * Notes how long the sensor took to read a frame out, from its first row to its last, as
     * the camera reports it for each frame while recording.
     */
    @AnyThread
    synchronized void onReadout(long readoutNs) {
        if (mRecorderStartNs >= 0 && readoutNs > 0) {
            mReadoutNs = readoutNs;
        }
    }

    /**
     * When the readings are counted from, on the elapsed-realtime clock, in nanoseconds: the
     * video's first frame, or, when no backend said when it was captured, the recorder's start,
     * or the sensors' when it did not say that either.
     */
    @AnyThread
    synchronized long getStartNs() {
        if (mFirstFrameNs >= 0) {
            return mFirstFrameNs;
        }
        return mRecorderStartNs >= 0 ? mRecorderStartNs : mStartNs;
    }

    /**
     * A camera timestamp on the elapsed-realtime clock. A camera stamps frames on that clock or
     * on the monotonic one, which stops while the device sleeps: a frame is a moment old, so the
     * clock whose now it is nearer is the one it was stamped on.
     */
    @VisibleForTesting
    static long toElapsedRealtime(long timestampNs, long monotonicNowNs, long elapsedNowNs) {
        long sinceElapsed = Math.abs(elapsedNowNs - timestampNs);
        long sinceMonotonic = Math.abs(monotonicNowNs - timestampNs);
        return sinceMonotonic < sinceElapsed
                ? timestampNs + (elapsedNowNs - monotonicNowNs) : timestampNs;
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
        return writeQuietly(video, readings,
                new Anchors(startNs, -1, -1, false, startNs, 1, 0, false, new long[0]));
    }

    /**
     * Writes readings into a recording as its motion track, timed from its first frame as
     * {@link #firstFrameNs} finds it, with a failure logged: the recording is still whole
     * without it.
     *
     * @return whether a track was written
     */
    @WorkerThread
    static boolean writeQuietly(@NonNull File video, @NonNull List<Reading> readings,
            @NonNull Anchors anchors) {
        return writeQuietly(video, readings, Collections.<LensShift>emptyList(), anchors);
    }

    /**
     * Writes readings into a recording as its motion track, and the lens shifts measured with it
     * as its lens-shift track, both timed from its first frame as {@link #firstFrameNs} finds it,
     * with a failure logged: the recording is still whole without them.
     *
     * @return whether a motion track was written
     */
    @WorkerThread
    static boolean writeQuietly(@NonNull File video, @NonNull List<Reading> readings,
            @NonNull List<LensShift> shifts, @NonNull Anchors anchors) {
        try {
            long[] frameTimesUs = Mp4Container.videoFrameTimesUs(video);
            long spanUs = spanUs(frameTimesUs);
            long frameUs = endFrameIntervalUs(frameTimesUs);
            long countedNs = firstFrameNs(anchors, spanUs, frameUs);
            long firstFrameNs = firstFrameNs(anchors, frameTimesUs);
            long[] pauseShiftsNs = anchors.framesShown || frameTimesUs == null ? new long[0]
                    : pauseShiftsNs(anchors, frameTimesUs, firstFrameNs);
            List<Reading> placed = alongThePauses(readings, anchors, pauseShiftsNs);
            List<LensShift> placedShifts = lensShiftsAlongThePauses(shifts, anchors,
                    pauseShiftsNs);
            int fileTurn = MediaTags.open(video).getRotation();
            int pictureTurn = pictureTurn(anchors.uprightTurn, fileTurn, anchors.mirrored);
            Log.d(TAG, "The stored picture is the sensor's turned " + pictureTurn
                    + " degrees: upright at " + anchors.uprightTurn + ", the file turned "
                    + fileTurn + (anchors.mirrored ? ", mirrored" : ""));
            Log.d(TAG, "Timing the camera's motion from " + firstFrameNs + " ns, matched from "
                    + countedNs + " ns: the last frame "
                    + lastCapturedNs(anchors, frameUs) + " ns (heard of " + anchors.lastFrameNs
                    + " ns, stop " + anchors.stopNs + " ns" + (anchors.framesShown
                    ? ", frames as shown" : "") + ") less the movie's " + spanUs + " us at "
                    + anchors.timeScale + "x, or the first frame after the recorder started, "
                    + anchors.firstFrameNs + " ns");
            boolean written = !placed.isEmpty()
                    && write(video, placed, firstFrameNs, anchors.timeScale, pictureTurn);
            if (written) {
                describeReadout(video, anchors.readoutNs, pictureTurn);
            }
            if (!placedShifts.isEmpty() && !writeLensShifts(video, placedShifts, firstFrameNs,
                    anchors.timeScale, pictureTurn, anchors.mirrored)) {
                Log.d(TAG, "Wrote none of the " + shifts.size() + " lens shifts into " + video);
            }
            return written;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Unable to write the camera's motion into " + video, e);
            return false;
        }
    }

    /**
     * When a finished recording's first frame was captured, on the elapsed-realtime clock: the
     * frame counted back from the last one before the stop, matched against the frames the
     * camera was heard to capture, as the motion track is timed. Anything else written into the
     * movie by the time it was captured, such as sound recorded apart from it, is lined up by
     * this.
     */
    @WorkerThread
    static long firstFrameNs(@NonNull File video, @NonNull Anchors anchors) throws IOException {
        return firstFrameNs(anchors, Mp4Container.videoFrameTimesUs(video));
    }

    /** {@link #firstFrameNs(File, Anchors)}, for the movie's frame times already read. */
    @VisibleForTesting
    static long firstFrameNs(@NonNull Anchors anchors, @Nullable long[] frameTimesUs) {
        long spanUs = spanUs(frameTimesUs);
        long frameUs = endFrameIntervalUs(frameTimesUs);
        long countedNs = firstFrameNs(anchors, spanUs, frameUs);
        if (frameTimesUs == null) {
            return countedNs;
        }
        // Only the frames before the first pause are matched: the recorder times the rest by its
        // own clock.
        long latestNs = latestStartNs(anchors, countedNs, spanUs, frameUs);
        long[] beforePause = framesBeforePause(frameTimesUs, countedNs, anchors.pausedNs,
                anchors.timeScale);
        if (anchors.framesShown) {
            // Frames heard of as the preview showed them leave gaps where it skipped some, so
            // only a clear match moves the count.
            long clear = clearMatch(countedNs, latestNs, anchors.frames, beforePause,
                    anchors.timeScale);
            return clear != NO_MATCH ? clear : countedNs;
        }
        return matchFrames(countedNs, latestNs, anchors.frames, beforePause, anchors.timeScale);
    }

    /**
     * The latest the movie's first frame can have been captured, on the elapsed-realtime clock:
     * where its last frame lands on the recorder's stop, plus {@link #MATCH_LATE_FRAMES} of its
     * frame intervals. Where the stop isn't known, the count is the first frame captured once
     * the recorder started, which the recorder's real first frame can follow by several frames
     * while its encoder starts, so the bound is {@link #MATCH_REACH_NS} past it.
     *
     * @param countedNs where counting put the first frame, on the elapsed-realtime clock
     * @param spanUs how far apart the movie shows its first and last frames, or -1
     * @param frameUs the movie's frame interval near its end, or -1
     */
    @VisibleForTesting
    static long latestStartNs(@NonNull Anchors anchors, long countedNs, long spanUs,
            long frameUs) {
        if (anchors.stopNs < 0 || spanUs < 0 || frameUs <= 0) {
            return countedNs + MATCH_REACH_NS;
        }
        long latestNs = anchors.stopNs - captureNs(spanUs, anchors.timeScale)
                + MATCH_LATE_FRAMES * captureNs(frameUs, anchors.timeScale);
        return Math.max(countedNs, latestNs);
    }

    /**
     * Writes lens shifts into a video as its lens-shift track, each at its time on the movie's
     * clock, as {@link #write} times readings, and in pixels of the picture as the video stores
     * it, along its x and y.
     *
     * @param firstFrameNs when the video's first frame was captured, on the elapsed-realtime
     *     clock
     * @param timeScale how much longer the movie shows a moment than it took
     * @param pictureTurn how far the stored picture, flipped back if it is mirrored, is turned
     *     clockwise from the sensor's
     * @param mirrored whether the video stores the picture mirrored
     */
    @WorkerThread
    @VisibleForTesting
    static boolean writeLensShifts(@NonNull File video, @NonNull List<LensShift> shifts,
            long firstFrameNs, double timeScale, int pictureTurn, boolean mirrored)
            throws IOException {
        MediaTags tags = MediaTags.open(video);
        int[] upright = tags.getVideoSize();
        if (upright == null) {
            return false;
        }
        boolean sideways = tags.getRotation() % 180 != 0;
        int storedWidth = sideways ? upright[1] : upright[0];
        int storedHeight = sideways ? upright[0] : upright[1];
        List<LensShift> sorted = new ArrayList<>(shifts);
        Collections.sort(sorted, new Comparator<LensShift>() {
            @Override
            public int compare(LensShift a, LensShift b) {
                return Long.compare(a.timeNs, b.timeNs);
            }
        });
        long[] timesNs = new long[sorted.size()];
        for (int i = 0; i < timesNs.length; i++) {
            timesNs[i] = sorted.get(i).timeNs;
        }
        long[] timesUs = timesUs(timesNs, firstFrameNs, Mp4Container.firstVideoFrameUs(video),
                timeScale);
        List<byte[]> samples = new ArrayList<>();
        List<Long> times = new ArrayList<>();
        for (int i = 0; i < sorted.size(); i++) {
            if (timesUs[i] >= 0) {
                double[] stored = storedShift(sorted.get(i), storedWidth, storedHeight,
                        pictureTurn, mirrored);
                samples.add(LensShiftTrack.encode((float) stored[0], (float) stored[1]));
                times.add(timesUs[i]);
            }
        }
        if (samples.isEmpty()) {
            return false;
        }
        long[] kept = new long[times.size()];
        for (int i = 0; i < kept.length; i++) {
            kept[i] = times.get(i);
        }
        return Mp4Container.addLensShifts(video, samples, kept);
    }

    /**
     * A lens shift in pixels of the picture as the video stores it, along its x and y. The
     * stored picture is taken as the frame's region of the sensor, cropped about its centre to
     * the picture's shape and scaled to its size, so one of the picture's pixels spans as many
     * of the sensor's as the dimension that fills it says. Turned with the picture, and for a
     * mirrored picture, mirrored with it.
     *
     * @param storedWidth the width of the picture as the video stores it
     * @param storedHeight its height
     * @param pictureTurn how far the stored picture, flipped back if it is mirrored, is turned
     *     clockwise from the sensor's
     * @param mirrored whether the video stores the picture mirrored
     */
    @VisibleForTesting
    @NonNull
    static double[] storedShift(@NonNull LensShift shift, int storedWidth, int storedHeight,
            int pictureTurn, boolean mirrored) {
        boolean sideways = (Math.round(pictureTurn / 90f) % 2) != 0;
        double sensorWidth = sideways ? storedHeight : storedWidth;
        double sensorHeight = sideways ? storedWidth : storedHeight;
        double scale = Math.max(sensorWidth / shift.regionWidth,
                sensorHeight / shift.regionHeight);
        double[] stored = turned(new double[] {shift.x * scale, shift.y * scale},
                ((Math.round(pictureTurn / 90f) % 4) + 4) % 4 * 90);
        if (mirrored) {
            stored[0] = -stored[0];
        }
        return stored;
    }

    /**
     * Writes beside the track how the sensor read each frame out: how long it took, and which
     * way across the stored picture, which the stored picture's turn from the sensor's says.
     */
    @WorkerThread
    private static void describeReadout(@NonNull File video, long readoutNs, int pictureTurn) {
        VideoMetadata.Builder readout = new VideoMetadata.Builder()
                .setLibraryKey(VideoMetadata.KEY_PICTURE_TURN, pictureTurn);
        long readoutUs = Math.round(readoutNs / 1000.0);
        if (readoutUs > 0) {
            readout.set(VideoMetadata.Tag.CAMERA_FRAME_READOUT_TIME, Long.toString(readoutUs));
        }
        VideoMetadata.write(video, readout);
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

    /**
     * Keeps a reading, turned into the camera's axes, or, once the readings have been merged, adds
     * it to those its sensor gave since the last kept one.
     */
    @VisibleForTesting
    void record(@MediaTags.MotionSample.Type int type, long timeNs, @NonNull float[] device) {
        record(type, timeNs, device, MAX_READINGS);
    }

    /**
     * Keeps a reading as {@link #record(int, long, float[])} does, with the readings capped at
     * the most given.
     */
    @VisibleForTesting
    void record(@MediaTags.MotionSample.Type int type, long timeNs, @NonNull float[] device,
            int maxReadings) {
        double[] camera = toCamera(mAxes, device);
        synchronized (mReadings) {
            Reading reading;
            if (mStride > 1) {
                hold(type, timeNs, camera);
                if (mHeldCounts[type] < mStride) {
                    return;
                }
                reading = heldReading(type);
                release(type);
            } else {
                reading = new Reading(type, timeNs, camera);
            }
            if (mReadings.size() >= maxReadings) {
                halveReadings();
            }
            mReadings.add(reading);
        }
    }

    /**
     * Merges each sensor's readings so far in pairs, in the order they came, and doubles how
     * many make one from now on, so the readings stay within their cap and still cover the
     * whole recording. Called holding {@link #mReadings}.
     */
    private void halveReadings() {
        List<Reading> merged = new ArrayList<>(mReadings.size() / 2 + TYPE_COUNT);
        Reading[] unpaired = new Reading[TYPE_COUNT];
        for (Reading reading : mReadings) {
            Reading first = unpaired[reading.type];
            if (first == null) {
                unpaired[reading.type] = reading;
            } else {
                merged.add(mean(first, reading));
                unpaired[reading.type] = null;
            }
        }
        for (Reading reading : unpaired) {
            if (reading != null) {
                merged.add(reading);
            }
        }
        mReadings.clear();
        mReadings.addAll(merged);
        mStride *= 2;
        Log.d(TAG, "Merged the readings in pairs to keep within the cap: one in " + mStride
                + " is kept now");
    }

    /** Two readings of a sensor as one, at the moment between them, reading their mean. */
    @NonNull
    private static Reading mean(@NonNull Reading first, @NonNull Reading second) {
        double[] values = new double[first.values.length];
        for (int i = 0; i < values.length; i++) {
            values[i] = (first.values[i] + second.values[i]) / 2;
        }
        return new Reading(first.type, first.timeNs + (second.timeNs - first.timeNs) / 2,
                values);
    }

    /** Adds a reading to those its sensor gave since its last kept one. Holding the readings. */
    private void hold(int type, long timeNs, @NonNull double[] camera) {
        mHeldCounts[type]++;
        mHeldTimes[type] += timeNs;
        for (int i = 0; i < 3; i++) {
            mHeldValues[type * 3 + i] += camera[i];
        }
    }

    /** The readings a sensor gave since its last kept one, as one. Holding the readings. */
    @NonNull
    private Reading heldReading(int type) {
        int count = mHeldCounts[type];
        double[] values = new double[3];
        for (int i = 0; i < 3; i++) {
            values[i] = mHeldValues[type * 3 + i] / count;
        }
        return new Reading(type, mHeldTimes[type] / count, values);
    }

    /** Forgets the readings a sensor gave since its last kept one. Holding the readings. */
    private void release(int type) {
        mHeldCounts[type] = 0;
        mHeldTimes[type] = 0;
        for (int i = 0; i < 3; i++) {
            mHeldValues[type * 3 + i] = 0;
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

    /** Now, on the monotonic clock, in nanoseconds. */
    private static long monotonicNow() {
        return System.nanoTime();
    }

    /** Sets when the sensors started, for tests that make up readings. */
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

    /**
     * How far the picture a recorder stored is turned clockwise from the sensor's picture, a
     * whole number of quarter turns. A recorder that stores the sensor's picture tags the file
     * with the turn that stands it upright, and one that turns the picture itself tags it with
     * what is left, so the turn it made is the difference. A mirrored picture is mirrored across
     * the upright picture, so flipped back across its own width it is turned by the sum.
     *
     * @param uprightTurn how far the sensor's picture turns clockwise to stand upright,
     *     unmirrored
     * @param fileTurn how far the file says to turn its picture clockwise to show it
     * @param mirrored whether the stored picture is mirrored
     */
    @VisibleForTesting
    static int pictureTurn(int uprightTurn, int fileTurn, boolean mirrored) {
        int turn = mirrored ? uprightTurn + fileTurn : uprightTurn - fileTurn;
        int quarters = Math.round(turn / 90f);
        return ((quarters % 4) + 4) % 4 * 90;
    }

    /**
     * Values along the sensor picture's axes, along the axes of that picture turned clockwise:
     * each quarter turn makes the old y the new -x and the old x the new y, about the same z.
     */
    @VisibleForTesting
    @NonNull
    static double[] turned(@NonNull double[] values, int turn) {
        double[] out = values.clone();
        for (int i = 0; i < turn / 90 % 4; i++) {
            double x = out[0];
            out[0] = -out[1];
            out[1] = x;
        }
        return out;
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
     * When the video's first frame was captured, on the elapsed-realtime clock: its last frame's
     * capture, less how far apart the movie shows its first and last frames, which the movie
     * keeps from the camera's own timestamps. The first frame captured once the recorder started
     * stands in where the last frame is not known, the movie's span cannot be read, or counting
     * back lands before the recording began.
     *
     * @param spanUs how far apart the movie shows its first and last video frames, in
     *     microseconds, or -1 if that cannot be read
     */
    @VisibleForTesting
    static long firstFrameNs(@NonNull Anchors anchors, long spanUs, long frameUs) {
        long lastNs = lastCapturedNs(anchors, frameUs);
        if (lastNs < 0 || spanUs < 0) {
            return anchors.firstFrameNs;
        }
        long countedBackNs = lastNs - captureNs(spanUs, anchors.timeScale);
        return countedBackNs >= anchors.earliestNs ? countedBackNs : anchors.firstFrameNs;
    }

    /**
     * When the last frame captured before the recorder was told to stop was captured, on the
     * elapsed-realtime clock, or -1 when that is not known. Where frames were heard of as the
     * preview showed them, those captured after the last one heard of and up to
     * {@link #STOP_DELIVERY_NS} before the stop are counted along the frame interval, unless
     * more than {@link #MAX_UNSEEN_NS} went unheard.
     *
     * @param frameUs the movie's frame interval near its end, in microseconds on its clock, or
     *     -1 if that cannot be read
     */
    @VisibleForTesting
    static long lastCapturedNs(@NonNull Anchors anchors, long frameUs) {
        long lastNs = anchors.lastFrameNs;
        if (!anchors.framesShown || lastNs < 0 || anchors.stopNs < lastNs || frameUs <= 0
                || anchors.stopNs - lastNs > MAX_UNSEEN_NS) {
            return lastNs;
        }
        long frameNs = captureNs(frameUs, anchors.timeScale);
        long reachNs = anchors.stopNs - STOP_DELIVERY_NS - lastNs;
        return frameNs <= 0 || reachNs <= 0 ? lastNs : lastNs + reachNs / frameNs * frameNs;
    }

    /**
     * When the movie's first frame was captured, by matching its frames against those heard of
     * near where counting put it, from {@link #MATCH_REACH_NS} before the count to the latest
     * start. The finest of {@link #CLEAR_TOLERANCES_NS} at which one start clearly lands the most
     * of them decides, as {@link #clearMatch} finds it. Otherwise it is the frame heard of from
     * which the most of the movie's frames land within {@link #MATCH_TOLERANCE_NS} on frames
     * heard of, the nearest to the count where several do. The count stands where no frame heard
     * of is near it.
     *
     * @param countedNs where counting put the first frame, on the elapsed-realtime clock
     * @param latestNs the latest the first frame can have been captured, as
     *     {@link #latestStartNs} finds it
     * @param heardNs when each frame heard of was captured, rising
     * @param frameTimesUs where the movie shows each frame, rising, from its first
     * @param timeScale how much longer the movie shows a moment than it took
     */
    @VisibleForTesting
    static long matchFrames(long countedNs, long latestNs, @NonNull long[] heardNs,
            @NonNull long[] frameTimesUs, double timeScale) {
        if (heardNs.length == 0 || frameTimesUs.length == 0) {
            return countedNs;
        }
        long[] offsetsNs = offsetsNs(frameTimesUs, timeScale);
        long clear = clearMatch(countedNs, latestNs, heardNs, offsetsNs);
        if (clear != NO_MATCH) {
            return clear;
        }
        long best = countedNs;
        int bestScore = -1;
        int from = lowerBound(heardNs, countedNs - MATCH_REACH_NS);
        for (int j = from; j < heardNs.length && heardNs[j] <= latestNs + MATCH_TOLERANCE_NS;
                j++) {
            int score = 0;
            for (long offsetNs : offsetsNs) {
                if (isHeard(heardNs, heardNs[j] + offsetNs)) {
                    score++;
                }
            }
            if (score > bestScore || (score == bestScore
                    && Math.abs(heardNs[j] - countedNs) < Math.abs(best - countedNs))) {
                best = heardNs[j];
                bestScore = score;
            }
        }
        return best;
    }

    /** What {@link #clearMatch} says when no start stands out. */
    private static final long NO_MATCH = Long.MIN_VALUE;

    /**
     * {@link #clearMatch(long, long, long[], long[], long)} at the finest of
     * {@link #CLEAR_TOLERANCES_NS} where a start stands out, for the movie's frame times.
     *
     * @param frameTimesUs where the movie shows each frame, rising, from its first
     * @param timeScale how much longer the movie shows a moment than it took
     */
    @VisibleForTesting
    static long clearMatch(long countedNs, long latestNs, @NonNull long[] heardNs,
            @NonNull long[] frameTimesUs, double timeScale) {
        if (heardNs.length == 0 || frameTimesUs.length == 0) {
            return NO_MATCH;
        }
        return clearMatch(countedNs, latestNs, heardNs, offsetsNs(frameTimesUs, timeScale));
    }

    /** {@link #clearMatch(long, long, long[], long[], long)} at the finest tolerance it can. */
    private static long clearMatch(long countedNs, long latestNs, @NonNull long[] heardNs,
            @NonNull long[] offsetsNs) {
        for (long toleranceNs : CLEAR_TOLERANCES_NS) {
            long clear = clearMatch(countedNs, latestNs, heardNs, offsetsNs, toleranceNs);
            if (clear != NO_MATCH) {
                return clear;
            }
        }
        return NO_MATCH;
    }

    /**
     * How long after the movie's first frame each of up to {@link #MATCH_FRAMES} of its frames,
     * evenly picked, was captured.
     */
    @NonNull
    private static long[] offsetsNs(@NonNull long[] frameTimesUs, double timeScale) {
        int count = Math.min(frameTimesUs.length, MATCH_FRAMES);
        long[] offsetsNs = new long[count];
        for (int i = 0; i < count; i++) {
            int at = count == 1 ? 0
                    : (int) ((long) i * (frameTimesUs.length - 1) / (count - 1));
            offsetsNs[i] = captureNs(frameTimesUs[at] - frameTimesUs[0], timeScale);
        }
        return offsetsNs;
    }

    /**
     * Where the movie's first frame stands on the clock if one start lands the most of its frames
     * within a tolerance of frames heard of: at least a third of them, and
     * {@link #MIN_CLEAR_FRAMES}, and twice as many as any other start no later than the latest.
     * Each of the movie's first {@link #MATCH_SEEDS} frames tries every frame heard of within
     * {@link #MATCH_REACH_NS} of where counting puts it. Where the first frame lands on a frame
     * heard of, that is when it
     * was captured; where its time was stamped off its capture, the start the others put it at,
     * moved by how far, in the middle, they miss the frames heard of. {@link #NO_MATCH} where no
     * start stands out.
     *
     * @param latestNs the latest the first frame can have been captured, as
     *     {@link #latestStartNs} finds it
     * @param offsetsNs how long after the movie's first frame each of its frames was captured
     */
    private static long clearMatch(long countedNs, long latestNs, @NonNull long[] heardNs,
            @NonNull long[] offsetsNs, long toleranceNs) {
        long best = NO_MATCH;
        int bestScore = 0;
        int nextScore = 0;
        for (int seed = 0; seed < Math.min(offsetsNs.length, MATCH_SEEDS); seed++) {
            long seedNs = countedNs + offsetsNs[seed];
            int from = lowerBound(heardNs, seedNs - MATCH_REACH_NS);
            for (int j = from; j < heardNs.length && heardNs[j] <= seedNs + MATCH_REACH_NS;
                    j++) {
                long startNs = heardNs[j] - offsetsNs[seed];
                if (startNs > latestNs + toleranceNs) {
                    break;
                }
                int score = 0;
                for (long offsetNs : offsetsNs) {
                    if (isHeard(heardNs, startNs + offsetNs, toleranceNs)) {
                        score++;
                    }
                }
                boolean nearBest = best != NO_MATCH
                        && Math.abs(startNs - best) <= 2 * toleranceNs;
                if (score > bestScore) {
                    if (!nearBest) {
                        nextScore = bestScore;
                    }
                    bestScore = score;
                    best = startNs;
                } else if (!nearBest && score > nextScore) {
                    nextScore = score;
                }
            }
        }
        if (bestScore < MIN_CLEAR_FRAMES || 3 * bestScore < offsetsNs.length
                || 2 * nextScore > bestScore) {
            return NO_MATCH;
        }
        int first = lowerBound(heardNs, best - toleranceNs);
        if (first < heardNs.length && heardNs[first] <= best + toleranceNs) {
            return heardNs[first];
        }
        long[] missesNs = new long[bestScore];
        int misses = 0;
        for (long offsetNs : offsetsNs) {
            long timeNs = best + offsetNs;
            int at = lowerBound(heardNs, timeNs - toleranceNs);
            if (misses < missesNs.length && at < heardNs.length
                    && heardNs[at] <= timeNs + toleranceNs) {
                missesNs[misses++] = heardNs[at] - timeNs;
            }
        }
        Arrays.sort(missesNs, 0, misses);
        return best + missesNs[misses / 2];
    }

    /**
     * The movie's frames from before the recorder first paused, as counting places them, for
     * {@link #matchFrames}. A recorder times the frames after a pause by its own clock, a few
     * milliseconds from the one here, so they land that far from the frames heard of. Matched
     * with the others, a long stretch after a pause can fit a start a whole number of frames off
     * better than the stretch before it fits the right one. The first frame is always kept.
     *
     * @param frameTimesUs where the movie shows each frame, rising, from its first
     * @param countedNs where counting put the first frame, on the recording's own clock
     * @param pausedNs where the recorder first paused, on the recording's own clock, or
     *     {@link Long#MAX_VALUE} if it never did
     * @param timeScale how much longer the movie shows a moment than it took
     */
    @VisibleForTesting
    @NonNull
    static long[] framesBeforePause(@NonNull long[] frameTimesUs, long countedNs, long pausedNs,
            double timeScale) {
        if (pausedNs == Long.MAX_VALUE || frameTimesUs.length == 0) {
            return frameTimesUs;
        }
        int count = 1;
        while (count < frameTimesUs.length && countedNs
                + captureNs(frameTimesUs[count] - frameTimesUs[0], timeScale) < pausedNs) {
            count++;
        }
        return count == frameTimesUs.length ? frameTimesUs : Arrays.copyOf(frameTimesUs, count);
    }

    /**
     * How much more a recorder that pauses on its own thread left out by each of its pauses than
     * was noted, in nanoseconds, by where the movie shows its frames: one for each of
     * {@link Anchors#pausesNs}, and none for any other recorder. Such a recorder, as CameraX's
     * is, leaves out of each pause the time between when it handled the pause and when it
     * handled the resume, not the time noted here, and leaves none of it out where no frame came
     * while it was paused. The movie's frames after each pause are placed among the frames heard
     * of by {@link #pauseShiftNs}; a pause whose frames can't be placed clearly is taken as the
     * pause before it was, or as noted for the first.
     *
     * @param frameTimesUs where the movie shows each frame, rising, from its first
     * @param firstFrameNs when the movie's first frame was captured, on the recording's clock
     */
    @VisibleForTesting
    @NonNull
    static long[] pauseShiftsNs(@NonNull Anchors anchors, @NonNull long[] frameTimesUs,
            long firstFrameNs) {
        int pauses = anchors.pausesNs.length;
        long[] shiftsNs = new long[frameTimesUs.length == 0 ? 0 : pauses];
        long leftOutNs = 0;
        for (int i = 0; i < shiftsNs.length; i++) {
            leftOutNs += anchors.leftOutNs[i];
            long endNs = i + 1 < pauses ? anchors.pausesNs[i + 1] : Long.MAX_VALUE;
            long shiftNs = pauseShiftNs(anchors.frames, frameTimesUs, firstFrameNs,
                    anchors.pausesNs[i], endNs, leftOutNs, anchors.timeScale);
            shiftsNs[i] = shiftNs != NO_SHIFT ? shiftNs : i > 0 ? shiftsNs[i - 1] : 0;
            if (shiftsNs[i] != 0) {
                Log.d(TAG, "The recorder left " + shiftsNs[i] + " ns more out by its pause at "
                        + anchors.pausesNs[i] + " ns than was noted, by where its frames land");
            }
        }
        return shiftsNs;
    }

    /**
     * The readings, with those after each of a recorder's pauses moved to where the movie shows
     * the frames captured with them, as {@link #pauseShiftsNs} places the pauses.
     */
    @VisibleForTesting
    @NonNull
    static List<Reading> alongThePauses(@NonNull List<Reading> readings, @NonNull Anchors anchors,
            @NonNull long[] frameTimesUs, long firstFrameNs) {
        return alongThePauses(readings, anchors,
                pauseShiftsNs(anchors, frameTimesUs, firstFrameNs));
    }

    /** The readings, with those after each pause moved by its shift; see {@link #placedNs}. */
    @NonNull
    private static List<Reading> alongThePauses(@NonNull List<Reading> readings,
            @NonNull Anchors anchors, @NonNull long[] shiftsNs) {
        if (shiftsNs.length == 0) {
            return readings;
        }
        List<Reading> placed = new ArrayList<>(readings.size());
        for (Reading reading : readings) {
            long timeNs = placedNs(reading.timeNs, anchors, shiftsNs);
            if (timeNs == reading.timeNs) {
                placed.add(reading);
            } else if (timeNs != PAUSED) {
                placed.add(new Reading(reading.type, timeNs, reading.values));
            }
        }
        return placed;
    }

    /**
     * The lens shifts, with those after each of a recorder's pauses moved to where the movie
     * shows the frames measured with them, as {@link #pauseShiftsNs} places the pauses.
     */
    @VisibleForTesting
    @NonNull
    static List<LensShift> lensShiftsAlongThePauses(@NonNull List<LensShift> shifts,
            @NonNull Anchors anchors, @NonNull long[] frameTimesUs, long firstFrameNs) {
        return lensShiftsAlongThePauses(shifts, anchors,
                pauseShiftsNs(anchors, frameTimesUs, firstFrameNs));
    }

    /** The lens shifts, with those after each pause moved by its shift; see {@link #placedNs}. */
    @NonNull
    private static List<LensShift> lensShiftsAlongThePauses(@NonNull List<LensShift> shifts,
            @NonNull Anchors anchors, @NonNull long[] shiftsNs) {
        if (shiftsNs.length == 0) {
            return shifts;
        }
        List<LensShift> placed = new ArrayList<>(shifts.size());
        for (LensShift shift : shifts) {
            long timeNs = placedNs(shift.timeNs, anchors, shiftsNs);
            if (timeNs == shift.timeNs) {
                placed.add(shift);
            } else if (timeNs != PAUSED) {
                placed.add(new LensShift(timeNs, shift.x, shift.y, shift.regionWidth,
                        shift.regionHeight));
            }
        }
        return placed;
    }

    /**
     * Where something measured at a moment on the recording's own clock goes once the pauses
     * before it are moved by their shifts, or {@link #PAUSED} where that is before the end of
     * what came ahead of the pause, which the recorder left out with its frames.
     */
    private static long placedNs(long timeNs, @NonNull Anchors anchors,
            @NonNull long[] shiftsNs) {
        int pause = shiftsNs.length - 1;
        while (pause >= 0 && timeNs < anchors.pausesNs[pause]) {
            pause--;
        }
        if (pause < 0 || shiftsNs[pause] == 0) {
            return timeNs;
        }
        long placedNs = timeNs - shiftsNs[pause];
        // What came ahead of the pause ends where it began, moved as it was.
        long aheadEndNs = anchors.pausesNs[pause] - (pause > 0 ? shiftsNs[pause - 1] : 0);
        return placedNs >= aheadEndNs ? placedNs : PAUSED;
    }

    /** What {@link #pauseShiftNs} says when it can't place a pause's frames clearly. */
    private static final long NO_SHIFT = Long.MIN_VALUE;

    /**
     * How many of the movie's first frames after a pause each try every frame heard of near
     * them as theirs: more than the frames a recorder that handles a pause late keeps after it
     * was noted, which were left out of those heard of with the pause.
     */
    private static final int PAUSE_SEEDS = 8;

    /**
     * How much later the frames heard of after a pause sit than where the movie shows them, on
     * the recording's own clock, as the pause was noted: the movie's frames between this pause
     * and the next, matched against the frames heard of at every offset that puts one of the
     * first {@link #PAUSE_SEEDS} of them on one, from all of the pause kept to a second either
     * way. The offset that lands most of them wins, if it lands at least half of them and a
     * third more than any other does; otherwise, as for frames that come evenly, which land as
     * many a whole frame off, {@link #NO_SHIFT}. An emulator's frames come unevenly, but often
     * enough a frame apart that half of them land a frame off.
     *
     * @param heardNs when each frame heard of was captured, on the recording's own clock, rising
     * @param frameTimesUs where the movie shows each frame, rising, from its first
     * @param firstFrameNs when the movie's first frame was captured, on the recording's clock
     * @param pauseNs where the recorder was told to pause, on the recording's own clock
     * @param endNs where it was next told to pause, or {@link Long#MAX_VALUE}
     * @param leftOutNs how much of this pause and those before it was noted as left out
     * @param timeScale how much longer the movie shows a moment than it took
     */
    @VisibleForTesting
    static long pauseShiftNs(@NonNull long[] heardNs, @NonNull long[] frameTimesUs,
            long firstFrameNs, long pauseNs, long endNs, long leftOutNs, double timeScale) {
        // Where counting from the first frame puts each of the movie's frames after the pause.
        long[] countedNs = new long[frameTimesUs.length];
        int count = 0;
        for (long frameUs : frameTimesUs) {
            long frameNs = firstFrameNs + captureNs(frameUs - frameTimesUs[0], timeScale);
            if (frameNs >= pauseNs && frameNs < endNs) {
                countedNs[count++] = frameNs;
            }
        }
        if (count < 2 || heardNs.length == 0) {
            return NO_SHIFT;
        }
        int step = Math.max(1, count / MATCH_FRAMES);
        int matched = (count + step - 1) / step;
        long bestNs = NO_SHIFT;
        int bestScore = 0;
        int nextScore = 0;
        for (int seed = 0; seed < Math.min(count, PAUSE_SEEDS); seed++) {
            long seedNs = countedNs[seed];
            int from = lowerBound(heardNs, seedNs - leftOutNs - MATCH_REACH_NS);
            for (int j = from; j < heardNs.length && heardNs[j] <= seedNs + MATCH_REACH_NS;
                    j++) {
                long shiftNs = heardNs[j] - seedNs;
                int score = 0;
                for (int i = 0; i < count; i += step) {
                    if (isHeard(heardNs, countedNs[i] + shiftNs)) {
                        score++;
                    }
                }
                boolean nearBest = bestNs != NO_SHIFT
                        && Math.abs(shiftNs - bestNs) <= 2 * MATCH_TOLERANCE_NS;
                if (score > bestScore) {
                    if (!nearBest) {
                        nextScore = bestScore;
                    }
                    bestScore = score;
                    bestNs = shiftNs;
                } else if (!nearBest && score > nextScore) {
                    nextScore = score;
                }
            }
        }
        Log.d(TAG, "The movie's frames after the pause at " + pauseNs + " ns: " + bestScore
                + " of " + matched + " land on frames heard of at " + bestNs + " ns, the next most "
                + nextScore);
        if (bestScore < 2 || 2 * bestScore < matched || 3 * bestScore < 4 * nextScore) {
            return NO_SHIFT;
        }
        // Any offset within the tolerance of the right one lands as many, so the one found is
        // moved by how far, in the middle, the frames it lands sit from those heard of.
        long[] missesNs = new long[bestScore];
        int misses = 0;
        for (int i = 0; i < count && misses < missesNs.length; i += step) {
            long timeNs = countedNs[i] + bestNs;
            int at = lowerBound(heardNs, timeNs - MATCH_TOLERANCE_NS);
            if (at < heardNs.length && heardNs[at] <= timeNs + MATCH_TOLERANCE_NS) {
                missesNs[misses++] = heardNs[at] - timeNs;
            }
        }
        Arrays.sort(missesNs, 0, misses);
        return bestNs + missesNs[misses / 2];
    }

    /** Whether a frame heard of was captured within {@link #MATCH_TOLERANCE_NS} of a time. */
    private static boolean isHeard(@NonNull long[] heardNs, long timeNs) {
        return isHeard(heardNs, timeNs, MATCH_TOLERANCE_NS);
    }

    /** Whether a frame heard of was captured within a tolerance of a time. */
    private static boolean isHeard(@NonNull long[] heardNs, long timeNs, long toleranceNs) {
        int at = lowerBound(heardNs, timeNs - toleranceNs);
        return at < heardNs.length && heardNs[at] <= timeNs + toleranceNs;
    }

    /** The first index whose value is at least the given one, or the length. */
    private static int lowerBound(@NonNull long[] sorted, long value) {
        int low = 0;
        int high = sorted.length;
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (sorted[middle] < value) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return low;
    }

    /** A span on a movie's clock, in microseconds, as the nanoseconds of capture it shows. */
    private static long captureNs(long movieUs, double timeScale) {
        return timeScale == 1 ? movieUs * 1000 : Math.round(movieUs * 1000 / timeScale);
    }

    /**
     * How far apart a movie shows its first and last frames, from where it shows each in rising
     * order, or -1 without any.
     */
    @VisibleForTesting
    static long spanUs(@Nullable long[] frameTimesUs) {
        return frameTimesUs == null || frameTimesUs.length == 0 ? -1
                : frameTimesUs[frameTimesUs.length - 1] - frameTimesUs[0];
    }

    /**
     * A movie's frame interval near its end: the median of its last {@link #END_INTERVALS}
     * intervals, which a dropped frame or two leaves as it is. -1 with fewer than two frames.
     *
     * @param frameTimesUs where the movie shows each frame, in rising order, in microseconds
     */
    @VisibleForTesting
    static long endFrameIntervalUs(@Nullable long[] frameTimesUs) {
        if (frameTimesUs == null || frameTimesUs.length < 2) {
            return -1;
        }
        int count = Math.min(END_INTERVALS, frameTimesUs.length - 1);
        long[] intervals = new long[count];
        for (int i = 0; i < count; i++) {
            int at = frameTimesUs.length - 1 - i;
            intervals[i] = frameTimesUs[at] - frameTimesUs[at - 1];
        }
        Arrays.sort(intervals);
        return intervals[count / 2];
    }

    /**
     * Writes readings into a video as its CAMM track, each at its time on the movie's clock, in
     * order: its time from the first frame's capture, plus where the movie shows that frame.
     *
     * @param firstFrameNs when the video's first frame was captured, on the elapsed-realtime
     *     clock
     * @param timeScale how much longer the movie shows a moment than it took
     * @param pictureTurn how far the stored picture is turned clockwise from the sensor's, whose
     *     axes the readings are in
     */
    @WorkerThread
    @VisibleForTesting
    static boolean write(@NonNull File video, @NonNull List<Reading> readings, long firstFrameNs,
            double timeScale, int pictureTurn) throws IOException {
        List<Reading> sorted = new ArrayList<>(readings);
        Collections.sort(sorted, new Comparator<Reading>() {
            @Override
            public int compare(Reading a, Reading b) {
                return Long.compare(a.timeNs, b.timeNs);
            }
        });
        long[] timesUs = timesUs(sorted, firstFrameNs, Mp4Container.firstVideoFrameUs(video),
                timeScale);
        List<byte[]> samples = new ArrayList<>();
        List<Long> times = new ArrayList<>();
        for (int i = 0; i < sorted.size(); i++) {
            if (timesUs[i] >= 0) {
                samples.add(CameraMotionTrack.encode(sorted.get(i).type,
                        turned(sorted.get(i).values, pictureTurn)));
                times.add(timesUs[i]);
            }
        }
        if (samples.isEmpty()) {
            return false;
        }
        long[] kept = new long[times.size()];
        for (int i = 0; i < kept.length; i++) {
            kept[i] = times.get(i);
        }
        return Mp4Container.addCameraMotion(video, samples, kept);
    }

    /**
     * Each reading's time on the movie's clock, in microseconds: its time from the first
     * frame's capture, stretched as the movie stretches it, plus where the movie shows that
     * frame. A reading from before the movie starts gets -1, to be left out, and two in the same
     * microsecond are a microsecond apart.
     *
     * @param sorted the readings, in the order they were read
     * @param firstFrameNs when the video's first frame was captured, on the elapsed-realtime
     *     clock
     * @param firstFrameUs where the movie shows its first frame, as an edit list holds a track
     *     back when another track starts first
     * @param timeScale how much longer the movie shows a moment than it took: the capture rate
     *     over the rate it plays at for slow motion, and 1 otherwise
     */
    @VisibleForTesting
    @NonNull
    static long[] timesUs(@NonNull List<Reading> sorted, long firstFrameNs, long firstFrameUs,
            double timeScale) {
        long[] timesNs = new long[sorted.size()];
        for (int i = 0; i < timesNs.length; i++) {
            timesNs[i] = sorted.get(i).timeNs;
        }
        return timesUs(timesNs, firstFrameNs, firstFrameUs, timeScale);
    }

    /**
     * Each moment's time on the movie's clock, in microseconds, as {@link #timesUs(List, long,
     * long, double)} gives a reading's.
     *
     * @param sortedNs the moments, rising, on the elapsed-realtime clock
     */
    @NonNull
    static long[] timesUs(@NonNull long[] sortedNs, long firstFrameNs, long firstFrameUs,
            double timeScale) {
        long[] times = new long[sortedNs.length];
        long previous = -1;
        for (int i = 0; i < times.length; i++) {
            long sinceNs = sortedNs[i] - firstFrameNs;
            if (timeScale != 1) {
                sinceNs = Math.round(sinceNs * timeScale);
            }
            // Rounded down, so a reading just before the first frame stays before it.
            long timeUs = (sinceNs >= 0 ? sinceNs / 1000 : -((999 - sinceNs) / 1000))
                    + firstFrameUs;
            if (timeUs < 0) {
                times[i] = -1;
                continue;
            }
            timeUs = Math.max(timeUs, previous + 1);
            previous = timeUs;
            times[i] = timeUs;
        }
        return times;
    }
}
