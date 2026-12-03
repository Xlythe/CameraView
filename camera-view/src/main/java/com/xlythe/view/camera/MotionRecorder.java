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
 */
final class MotionRecorder implements SensorEventListener {
    private static final String TAG = "MotionRecorder";

    /** How often the gyroscope is read: 200 times a second, the most without a permission. */
    private static final int GYROSCOPE_PERIOD_US = 5_000;

    /** How often the accelerometer is read: 50 times a second, enough for which way is down. */
    private static final int ACCELEROMETER_PERIOD_US = 20_000;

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

    /** How far from the counted start the movie's frames are matched, either way: a second. */
    private static final long MATCH_REACH_NS = 1_000_000_000L;

    /** How close a movie frame must land to a frame heard of to match it: 2 ms. */
    private static final long MATCH_TOLERANCE_NS = 2_000_000L;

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
     * When each frame heard of since the recorder started was captured, on the elapsed-realtime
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
         * When each frame heard of since the recorder started was captured, rising, on the
         * elapsed-realtime clock.
         */
        @NonNull
        final long[] frames;

        /** How long the sensor took to read a frame out, in nanoseconds, or 0 if not said. */
        final long readoutNs;

        Anchors(long firstFrameNs, long lastFrameNs, long stopNs, boolean framesShown,
                long earliestNs, double timeScale, int uprightTurn, boolean mirrored,
                @NonNull long[] frames) {
            this(firstFrameNs, lastFrameNs, stopNs, framesShown, earliestNs, timeScale,
                    uprightTurn, mirrored, frames, 0);
        }

        Anchors(long firstFrameNs, long lastFrameNs, long stopNs, boolean framesShown,
                long earliestNs, double timeScale, int uprightTurn, boolean mirrored,
                @NonNull long[] frames, long readoutNs) {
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
        mSensorManager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
    }

    /**
     * Starts reading the sensors for a recording that starts now.
     *
     * @param sensorOrientation the camera sensor's orientation, as Camera2 gives it
     * @param front whether the camera faces the same way as the screen
     * @param timeScale how much longer the movie shows a moment than it took: the capture rate
     *     over the rate it plays at for slow motion, and 1 otherwise
     * @param uprightTurn how far the sensor's picture turns clockwise to stand upright,
     *     unmirrored, as the recording starts
     */
    @AnyThread
    synchronized void start(int sensorOrientation, boolean front, double timeScale,
            int uprightTurn) {
        stop();
        synchronized (mReadings) {
            mReadings.clear();
        }
        synchronized (mLensShifts) {
            mLensShifts.clear();
        }
        mAxes = axes(sensorOrientation, front);
        mTimeScale = timeScale > 0 ? timeScale : 1;
        mUprightTurn = uprightTurn;
        mFront = front;
        mFramesShown = false;
        mStartNs = now();
        mRecorderStartNs = -1;
        mFirstFrameNs = -1;
        mRecorderStopNs = -1;
        mRecorderStoppedItself = false;
        mLastFrameNs = -1;
        mFrameCount = 0;
        mReadoutNs = 0;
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
            int periodUs = periodUs(gyroscope, GYROSCOPE_PERIOD_US);
            mSensorManager.registerListener(this, gyroscope, periodUs, handler);
            if (periodUs != GYROSCOPE_PERIOD_US) {
                Log.d(TAG, "Reading the gyroscope every " + periodUs + " us");
            }
        }
        if (accelerometer != null) {
            int periodUs = periodUs(accelerometer, ACCELEROMETER_PERIOD_US);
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
        synchronized (mReadings) {
            mReadings.clear();
        }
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

    /** Hands over the lens shifts measured, and forgets them. */
    @AnyThread
    @NonNull
    List<LensShift> takeLensShifts() {
        synchronized (mLensShifts) {
            List<LensShift> shifts = new ArrayList<>(mLensShifts);
            mLensShifts.clear();
            return shifts;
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

    /**
     * Notes that the recorder starts taking frames now: the first frame the camera captures
     * from now on is the video's first.
     */
    @AnyThread
    synchronized void onRecorderStarted() {
        onRecorderStarted(now());
    }

    /** Notes when the recorder started taking frames, on the elapsed-realtime clock. */
    @VisibleForTesting
    synchronized void onRecorderStarted(long elapsedNs) {
        mRecorderStartNs = elapsedNs;
        mFramesShown = false;
        mFirstFrameNs = -1;
        mRecorderStopNs = -1;
        mRecorderStoppedItself = false;
        mLastFrameNs = -1;
        mFrameCount = 0;
        mReadoutNs = 0;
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
        if (mRecorderStartNs < 0) {
            return;
        }
        mFramesShown |= shown;
        long elapsedNs = toElapsedRealtime(timestampNs, monotonicNowNs, elapsedNowNs);
        if (elapsedNs < mRecorderStartNs) {
            return;
        }
        if (mFirstFrameNs < 0) {
            mFirstFrameNs = elapsedNs;
        }
        if ((mRecorderStopNs < 0 || elapsedNs <= mRecorderStopNs) && elapsedNs > mLastFrameNs) {
            mLastFrameNs = elapsedNs;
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
     * @param frontMirrored whether the recorder stores a front camera's picture mirrored
     */
    @AnyThread
    @NonNull
    synchronized Anchors getAnchors(boolean frontMirrored) {
        boolean stopKnown = mRecorderStopNs >= 0 && !mRecorderStoppedItself;
        long[] frames = Arrays.copyOf(mFrames, mFrameCount);
        Arrays.sort(frames);
        return new Anchors(getStartNs(), stopKnown ? mLastFrameNs : -1,
                stopKnown ? mRecorderStopNs : -1, mFramesShown, mStartNs, mTimeScale,
                mUprightTurn, mFront && frontMirrored, frames, mReadoutNs);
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
            long firstFrameNs = anchors.framesShown || frameTimesUs == null ? countedNs
                    : matchFrames(countedNs, anchors.frames, frameTimesUs, anchors.timeScale);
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
            boolean written = !readings.isEmpty()
                    && write(video, readings, firstFrameNs, anchors.timeScale, pictureTurn);
            if (written) {
                describeReadout(video, anchors.readoutNs, pictureTurn);
            }
            if (!shifts.isEmpty() && !writeLensShifts(video, shifts, firstFrameNs,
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
     * near where counting put it: the frame heard of, within {@link #MATCH_REACH_NS}, from which
     * the most of the movie's frames land on frames heard of, the nearest to the count where
     * several do. The count stands where no frame heard of is near it.
     *
     * @param countedNs where counting put the first frame, on the elapsed-realtime clock
     * @param heardNs when each frame heard of was captured, rising
     * @param frameTimesUs where the movie shows each frame, rising, from its first
     * @param timeScale how much longer the movie shows a moment than it took
     */
    @VisibleForTesting
    static long matchFrames(long countedNs, @NonNull long[] heardNs,
            @NonNull long[] frameTimesUs, double timeScale) {
        if (heardNs.length == 0 || frameTimesUs.length == 0) {
            return countedNs;
        }
        int count = Math.min(frameTimesUs.length, MATCH_FRAMES);
        long[] offsetsNs = new long[count];
        for (int i = 0; i < count; i++) {
            int at = count == 1 ? 0
                    : (int) ((long) i * (frameTimesUs.length - 1) / (count - 1));
            offsetsNs[i] = captureNs(frameTimesUs[at] - frameTimesUs[0], timeScale);
        }
        long best = countedNs;
        int bestScore = -1;
        int from = lowerBound(heardNs, countedNs - MATCH_REACH_NS);
        for (int j = from; j < heardNs.length && heardNs[j] <= countedNs + MATCH_REACH_NS; j++) {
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

    /** Whether a frame heard of was captured within {@link #MATCH_TOLERANCE_NS} of a time. */
    private static boolean isHeard(@NonNull long[] heardNs, long timeNs) {
        int at = lowerBound(heardNs, timeNs - MATCH_TOLERANCE_NS);
        return at < heardNs.length && heardNs[at] <= timeNs + MATCH_TOLERANCE_NS;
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
