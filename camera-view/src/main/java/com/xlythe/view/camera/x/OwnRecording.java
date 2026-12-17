package com.xlythe.view.camera.x;

import android.location.Location;
import android.media.CamcorderProfile;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.IntRange;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.ICameraModule;
import com.xlythe.view.camera.gl.FrameRenderThread;
import com.xlythe.view.camera.gl.GlMath;
import com.xlythe.view.camera.gl.HdrEglSurface;
import com.xlythe.view.camera.gl.TimeLapse;

import java.io.File;
import java.io.IOException;

/**
 * A CameraX recording made into a MediaRecorder of the library's own that a render thread draws
 * the frames into, as Camera2 records one, in place of CameraX's Recorder: a time-lapse, or a
 * recording at the camera's own pace whose size the other camera can't record.
 *
 * <p>The Recorder carries a recording through a lens switch by starting its encoder again at the
 * size the next camera records, which the file's one video track can't take, so a recording
 * whose size the other camera lacks is drawn here instead, and the other camera's frames are
 * scaled into the same encoder, as Camera2 scales them.</p>
 *
 * <p>A time-lapse has no sound, so it needs nothing of the Recorder but an encoder, and the
 * Recorder's encoder can't carry one through a lens switch. Binding the other camera starts that
 * encoder again, and it drops every frame stamped before that moment. A time-lapse stamps its
 * frames further behind the moment they were taken the longer it runs, so the other camera's
 * frames were dropped until their stamps caught up. This encoder is never told of the switch: the
 * render thread draws the other camera's frames into the same surface, on the same schedule.</p>
 *
 * <p>The frames are drawn upright, so the file is tagged with no turn, as the Recorder's was.
 * Started and stopped on the main thread. The recorder is stopped on a thread of its own, since
 * stopping waits for the encoder to drain and the file to be written.</p>
 *
 * <p>A recording at the camera's own pace starts its recorder once the camera's first frame
 * reaches it, as Camera2 starts its recorder once its session streams. The recorder starts its
 * sound at once, and the bind that brings the frames here takes about half a second on a Galaxy
 * S25 Ultra, so a recorder started with the bind opened its movie on sound alone (#822).</p>
 */
final class OwnRecording {
    /** Log tag shared with the camera modules. */
    private static final String TAG = ICameraModule.TAG;

    /** Hears how a recording goes, on the main thread. */
    interface Listener {
        /** The file has reached its size limit, so the recording is to be stopped. */
        void onLimitReached(@NonNull OwnRecording recording);

        /**
         * The recorder has started, once the camera's first frame reached it: see
         * {@link #startOnFirstFrame}.
         */
        void onStarted(@NonNull OwnRecording recording);

        /**
         * The recorder has stopped and let go of the file.
         *
         * @param error why the file could not be finished, or null for a file written whole
         */
        void onStopped(@NonNull OwnRecording recording, @Nullable Exception error);
    }

    /** The recorder that writes the file, fed through {@link #mSurface}. */
    @NonNull private final MediaRecorder mRecorder;

    /** The recorder's input, which the render thread draws the kept frames into. */
    @NonNull private final Surface mSurface;

    /** The file the recorder writes. */
    @NonNull private final File mFile;

    /** The size the recorder writes, upright. */
    @NonNull private final Size mSize;

    /**
     * Which frames a time-lapse keeps, and when each one plays; null for a recording at the
     * camera's own pace, which keeps every frame.
     */
    @Nullable private final TimeLapse mTimeLapse;

    /** How many times faster than it happened the file plays. */
    private final int mSpeed;

    /** Where the recording's ending is told. */
    @NonNull private final Listener mListener;

    /** Where {@link #mListener} is called: the main thread. */
    @NonNull private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    /** The render thread drawing into the recorder, or null before one is. Main thread only. */
    @Nullable private FrameRenderThread mRenderThread;

    /** Whether the recorder has been started. Main thread only. */
    private boolean mStarted;

    /**
     * Whether the recorder is to start once the camera's first frame reaches it: see
     * {@link #startOnFirstFrame}. Main thread only.
     */
    private boolean mStartsOnFirstFrame;

    /** Whether the camera's first frame has reached the recorder. Main thread only. */
    private boolean mFrameArrived;

    /**
     * Whether the recording was paused before its recorder started, which then starts paused.
     * Main thread only.
     */
    private boolean mPausedBeforeStart;

    /** Whether the recorder is being stopped, or has been let go. Main thread only. */
    private boolean mStopping;

    /**
     * How long the recording ran for until it was last paused, in milliseconds of wall clock.
     * Main thread only.
     */
    private long mRecordedMillis;

    /**
     * When the recording last started or resumed, on the uptime clock, or -1 while it isn't
     * running. Main thread only.
     */
    private long mRunningSince = -1;

    private OwnRecording(@NonNull MediaRecorder recorder, @NonNull Surface surface,
            @NonNull File file, @NonNull Size size, @Nullable TimeLapse timeLapse, int speed,
            @NonNull Listener listener) {
        mRecorder = recorder;
        mSurface = surface;
        mFile = file;
        mSize = size;
        mTimeLapse = timeLapse;
        mSpeed = speed;
        mListener = listener;
    }

    /**
     * Sets a recorder up for a time-lapse and prepares it, as Camera2 sets one up for a
     * time-lapse its renderer keeps the frames of: from the profile's video settings, with the
     * size, bit rate and encoder the recording asks for in the profile's place.
     *
     * @param profile the camera's profile for the recording's quality
     * @param size the size the file is written at, upright
     * @param videoEncoder one of {@link MediaRecorder.VideoEncoder}'s
     * @param bitRate the video bit rate, in bits a second
     * @param maxFileSize the size the file stops at, or 0 or less for none
     * @param location where the recording is made, or null to leave it out
     * @param timeLapse which frames to keep, and when each one plays
     * @param speed how many times faster than it happened the file plays
     * @throws IOException if the recorder can't be prepared
     */
    @MainThread
    @NonNull
    static OwnRecording prepare(@NonNull File file, @NonNull CamcorderProfile profile,
            @NonNull Size size, int videoEncoder, int bitRate, long maxFileSize,
            @Nullable Location location, @NonNull TimeLapse timeLapse,
            @IntRange(from = 2) int speed, @NonNull Listener listener) throws IOException {
        MediaRecorder recorder = new MediaRecorder();
        try {
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            // The render thread keeps the time-lapse's frames, so the recorder plays what it is
            // given as it is stamped.
            TimeLapse.setUpRecorder(recorder, profile, 1, videoEncoder);
            return finish(recorder, file, size, bitRate, maxFileSize, location, timeLapse,
                    speed, listener);
        } catch (IOException | RuntimeException error) {
            recorder.release();
            throw error instanceof IOException ? (IOException) error
                    : new IOException("The recorder could not be set up", error);
        }
    }

    /**
     * Sets a recorder up for a recording at the camera's own pace and prepares it, as Camera2
     * sets one up for a recording its renderer draws: from the profile, with the size, bit rate
     * and encoder the recording asks for in the profile's place, and the sound from the camcorder
     * microphone where it records sound, as AAC in the settings given.
     *
     * @param sound the sound's settings, or null for none: a recording whose sound is recorded
     *     apart, or has none, leaves it out
     * @see #prepare
     */
    @RequiresApi(24)
    @MainThread
    @NonNull
    static OwnRecording prepareRealTime(@NonNull File file, @NonNull CamcorderProfile profile,
            @NonNull Size size, int videoEncoder, int bitRate, long maxFileSize,
            @Nullable Location location, @Nullable Sound sound, @NonNull Listener listener)
            throws IOException {
        MediaRecorder recorder = new MediaRecorder();
        try {
            if (sound != null) {
                // CAMCORDER, as Camera2's recorder and CameraX's use: the microphone facing the
                // camera's way, tuned for a camera rather than a call.
                recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
            }
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            TimeLapse.setUpRecorder(recorder, profile, 1, videoEncoder);
            if (sound != null) {
                recorder.setAudioEncodingBitRate(sound.bitRate);
                recorder.setAudioChannels(sound.channels);
                recorder.setAudioSamplingRate(sound.sampleRate);
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            }
            return finish(recorder, file, size, bitRate, maxFileSize, location, null, 1,
                    listener);
        } catch (IOException | RuntimeException error) {
            recorder.release();
            throw error instanceof IOException ? (IOException) error
                    : new IOException("The recorder could not be set up", error);
        }
    }

    /** How a recording's sound is encoded, as AAC. */
    static final class Sound {
        /** How many channels it has. */
        final int channels;
        /** How many samples a second each channel has. */
        final int sampleRate;
        /** The bit rate it is encoded at, in bits a second. */
        final int bitRate;

        Sound(int channels, int sampleRate, int bitRate) {
            this.channels = channels;
            this.sampleRate = sampleRate;
            this.bitRate = bitRate;
        }

        @NonNull
        @Override
        public String toString() {
            return channels + "ch/" + sampleRate + "Hz/" + bitRate + "bps";
        }
    }

    /** Sets the rest of a recorder up, prepares it, and wraps it. */
    @MainThread
    @NonNull
    private static OwnRecording finish(@NonNull MediaRecorder recorder, @NonNull File file,
            @NonNull Size size, int bitRate, long maxFileSize, @Nullable Location location,
            @Nullable TimeLapse timeLapse, int speed, @NonNull Listener listener)
            throws IOException {
        recorder.setVideoSize(size.getWidth(), size.getHeight());
        recorder.setVideoEncodingBitRate(bitRate);
        if (location != null) {
            recorder.setLocation((float) location.getLatitude(),
                    (float) location.getLongitude());
        }
        recorder.setOutputFile(file.getAbsolutePath());
        if (maxFileSize > 0) {
            recorder.setMaxFileSize(maxFileSize);
        }
        recorder.prepare();
        Surface surface = recorder.getSurface();
        if (surface == null) {
            throw new IOException("The recorder gave no surface to draw into");
        }
        OwnRecording recording = new OwnRecording(recorder, surface, file, size,
                timeLapse, speed, listener);
        recorder.setOnInfoListener((mr, what, extra) -> {
            if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) {
                Log.w(TAG, "Max filesize for the recording reached");
                recording.mMainHandler.post(() -> listener.onLimitReached(recording));
            }
        });
        return recording;
    }

    /** The file the recorder writes. */
    @NonNull
    File getFile() {
        return mFile;
    }

    /** The size the recorder writes, upright. */
    @NonNull
    Size getSize() {
        return mSize;
    }

    /**
     * Has a render thread draw the frames the recording keeps into the recorder: from now on,
     * or, on the thread already drawing it, from the camera it is now given frames by, as
     * {@link FrameRenderThread#carryEncoderOutput} carries an output on.
     *
     * @param transform turns the camera's texture matrix into the one the file is drawn with
     * @param cameraRotation how far the camera's buffer is turned clockwise to be shown
     * @param mirrored whether the camera's frame is then shown mirrored left to right
     */
    @MainThread
    void drawFrom(@NonNull FrameRenderThread renderThread,
            @NonNull FrameRenderThread.TextureTransform transform,
            @GlMath.Rotation int cameraRotation, boolean mirrored) {
        if (mStopping) {
            return;
        }
        if (renderThread == mRenderThread) {
            renderThread.carryEncoderOutput(this, transform, cameraRotation, mirrored);
            return;
        }
        if (mRenderThread != null) {
            mRenderThread.removeOutput(this);
        }
        mRenderThread = renderThread;
        renderThread.addEncoderOutput(this, mSurface, mSize, transform, cameraRotation,
                mirrored, HdrEglSurface.NONE, mTimeLapse,
                mFrameArrived ? null : () -> mMainHandler.post(this::onFrameArrived));
    }

    /**
     * Starts the recorder once the camera's first frame reaches it, or now if one has, and tells
     * the listener; for a recording at the camera's own pace. The frame that arrives is drawn
     * before the recorder starts, so the recorder discards it, and takes the frames after it.
     */
    @MainThread
    void startOnFirstFrame() {
        if (mStopping || mStarted) {
            return;
        }
        mStartsOnFirstFrame = true;
        if (mFrameArrived) {
            startForListener();
        }
    }

    /** The camera's first frame has reached the recorder, which may now start. */
    @MainThread
    private void onFrameArrived() {
        if (mFrameArrived) {
            return;
        }
        mFrameArrived = true;
        if (mStartsOnFirstFrame && !mStopping && !mStarted) {
            startForListener();
        }
    }

    /**
     * Starts the recorder, paused where the recording was paused meanwhile, and tells the
     * listener. A recorder that won't start is let go, with its file, as one stopped before it
     * started is.
     */
    @MainThread
    private void startForListener() {
        try {
            start();
            if (mPausedBeforeStart) {
                pause();
            }
        } catch (RuntimeException error) {
            Log.e(TAG, "Unable to start the recording's recorder", error);
            mStopping = true;
            letGo();
            if (!mFile.delete() && mFile.exists()) {
                Log.w(TAG, "Unable to delete the unstarted recording's file");
            }
            mListener.onStopped(this, error);
            return;
        }
        mListener.onStarted(this);
    }

    /** Starts the recorder, and the time-lapse's schedule once it has. */
    @MainThread
    void start() {
        mRecorder.start();
        mStarted = true;
        mRunningSince = SystemClock.uptimeMillis();
        if (mTimeLapse != null) {
            // Only now, because the encoder drops every frame stamped before it started.
            mTimeLapse.start();
        }
    }

    /**
     * Pauses the time-lapse's schedule, so it keeps no frame until {@link #resume}, as the
     * recorder runs on: see {@link TimeLapse}. A recording at its own pace pauses the recorder,
     * or has it start paused where it hasn't started.
     */
    @MainThread
    void pause() {
        if (mTimeLapse == null && !mStarted) {
            mPausedBeforeStart = true;
            return;
        }
        if (mTimeLapse != null) {
            mTimeLapse.pause();
        } else if (mStarted && Build.VERSION.SDK_INT >= 24) {
            mRecorder.pause();
        }
        if (mRunningSince >= 0) {
            mRecordedMillis += SystemClock.uptimeMillis() - mRunningSince;
            mRunningSince = -1;
        }
    }

    /** Carries the recording on, as though the pause had not happened. */
    @MainThread
    void resume() {
        if (mTimeLapse == null && !mStarted) {
            mPausedBeforeStart = false;
            return;
        }
        if (mTimeLapse != null) {
            mTimeLapse.resume();
        } else if (mStarted && Build.VERSION.SDK_INT >= 24) {
            mRecorder.resume();
        }
        if (mStarted && mRunningSince < 0) {
            mRunningSince = SystemClock.uptimeMillis();
        }
    }

    /**
     * How long the recording has left to run, in milliseconds of wall clock and not counting
     * pauses, until its file plays for a maximum duration; -1 for no maximum.
     *
     * @param maxDurationMillis the longest the file may play for, or 0 or less for no limit
     */
    @MainThread
    long millisUntilLimit(long maxDurationMillis) {
        if (maxDurationMillis <= 0) {
            return -1;
        }
        long recorded = mRecordedMillis
                + (mRunningSince >= 0 ? SystemClock.uptimeMillis() - mRunningSince : 0);
        return Math.max(0, maxDurationMillis * mSpeed - recorded);
    }

    /**
     * Stops the recorder on a thread of its own, and tells the listener once the file is
     * written. A recorder never started is let go at once, and its file deleted.
     *
     * <p>The time-lapse is not told to finish first. MediaRecorder takes the moment it stops at
     * inside stop(), and the frames a time-lapse keeps are stamped behind that moment, so it
     * waits a short timeout for one stamped after it, keeping the frames drawn meanwhile.</p>
     */
    @MainThread
    void stop() {
        if (mStopping) {
            return;
        }
        mStopping = true;
        if (!mStarted) {
            letGo();
            if (!mFile.delete() && mFile.exists()) {
                Log.w(TAG, "Unable to delete the unstarted recording's file");
            }
            mListener.onStopped(this, new IllegalStateException("The recording never started"));
            return;
        }
        new Thread(() -> {
            Exception error = stopRecorder();
            mMainHandler.post(() -> {
                letGo();
                mListener.onStopped(this, error);
            });
        }, "CameraView-OwnRecordingStop").start();
    }

    /** Stops the recorder, returning why the file could not be finished, or null. */
    @WorkerThread
    @Nullable
    private Exception stopRecorder() {
        try {
            mRecorder.stop();
            return null;
        } catch (RuntimeException error) {
            // MediaRecorder throws when it has no frame to write.
            Log.e(TAG, "Unable to finish the recording", error);
            return error;
        }
    }

    /** Stops drawing into the recorder, and lets it go. */
    @MainThread
    private void letGo() {
        FrameRenderThread renderThread = mRenderThread;
        mRenderThread = null;
        if (renderThread != null) {
            renderThread.removeOutput(this);
        }
        mRecorder.release();
    }
}
