package com.xlythe.view.camera.v2;

import android.location.Location;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Bundle;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.AnyThread;
import androidx.annotation.GuardedBy;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.SlowMotion;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Records slow motion from a camera that runs faster than the rate recorded, keeping one of its
 * frames in so many: what MediaRecorder does for slow motion, from a faster session.
 *
 * <p>Separate from MediaRecorder because it cannot drop frames. A camera with one high-speed sensor
 * mode runs every high-speed rate on it, and a slower rate's batch of requests comes out as that
 * many frames back to back at the sensor's rate, then nothing until the next batch: a Galaxy S25
 * Ultra's 120 is four frames 4.2 ms apart every 33 ms. Run at the faster rate, the camera's frames
 * come evenly, and the encoder is told to take no more than the rate recorded, which has its input
 * keep every second (or third, ...) one.</p>
 *
 * <p>Frames reach the encoder stamped when the camera captured them. Each is written as many times
 * further from the first as the rate recorded is over the playback rate, so the file plays back at
 * thirty frames a second, slowed. There is no sound, as there is none in MediaRecorder's slow
 * motion. As MediaRecorder does, the file holds what was captured from {@link #start} to
 * {@link #stop}: the encoder's input is suspended until the start, and the stop ends the input.
 * Paused, it keeps nothing captured until the resume, and the first frame after it follows the
 * last before it by a frame. Every method other than the listener's is called on the main
 * thread; the encoder is drained on a thread of its own.</p>
 */
@RequiresApi(29)
final class SlowMotionRecorder {
    private static final String TAG = "SlowMotionRecorder";

    /** How long a drain waits for the encoder's output before looking again. */
    private static final long DRAIN_TIMEOUT_MICROS = 10_000;
    /** How long stopping waits for the encoder to end its stream. */
    private static final long STOP_TIMEOUT_MILLIS = 2_000;
    /** Seconds of video between key frames, as a camera's own recordings have. */
    private static final int KEY_FRAME_INTERVAL_SECONDS = 1;
    /**
     * Bytes the file holds besides its samples, allowed for against the size limit: the boxes
     * that describe the file and its track.
     */
    private static final int CONTAINER_BYTES = 4_096;
    /** Bytes the file's index takes for each sample, allowed for likewise. */
    private static final int INDEX_BYTES_PER_SAMPLE = 16;

    /** Told when the recording has reached a limit, or failed. Called on the drain thread. */
    interface Listener {
        /** The duration or size limit was reached; the caller is to stop the recording. */
        void onLimitReached();

        /** The encoder or the muxer failed; the recording is lost. */
        void onError();
    }

    /** How the recording is made: its codec, size, rates and limits. */
    static final class Settings {
        /** The video's MIME type. */
        @NonNull final String mimeType;
        /** The frame size. */
        @NonNull final Size size;
        /** How many frames a second of capture are kept. */
        final int frameRate;
        /** The bit rate the file plays back at, in bits a second. */
        final int bitRate;
        /** How far the file is tagged to be turned clockwise when shown. */
        final int orientationHint;
        /** Where the recording was made, or null. */
        @Nullable final Location location;
        /** The most video the file may hold, in milliseconds, or 0 or less for no limit. */
        final long maxDurationMillis;
        /** The largest the file may be, in bytes, or 0 or less for no limit. */
        final long maxFileSize;

        Settings(@NonNull String mimeType, @NonNull Size size, int frameRate, int bitRate,
                int orientationHint, @Nullable Location location, long maxDurationMillis,
                long maxFileSize) {
            this.mimeType = mimeType;
            this.size = size;
            this.frameRate = frameRate;
            this.bitRate = bitRate;
            this.orientationHint = orientationHint;
            this.location = location;
            this.maxDurationMillis = maxDurationMillis;
            this.maxFileSize = maxFileSize;
        }

        /** How many times slower than it was taken the file plays. */
        double slowdown() {
            return (double) frameRate / SlowMotion.PLAYBACK_FRAME_RATE;
        }
    }

    /** The file written. */
    @NonNull private final File mFile;
    /** How it is made. */
    @NonNull private final Settings mSettings;
    /** Told of limits and failures. */
    @NonNull private final Listener mListener;
    /** Guards the muxer and the timeline below. */
    private final Object mMuxerLock = new Object();

    /** The encoder, or null before {@link #prepare} and after {@link #release}. */
    @Nullable private MediaCodec mEncoder;
    /** The camera's way into the encoder. */
    @Nullable private Surface mInputSurface;
    /** Writes the file. */
    @GuardedBy("mMuxerLock") @Nullable private MediaMuxer mMuxer;
    /** The muxer's video track, or -1 before the encoder says its format. */
    @GuardedBy("mMuxerLock") private int mTrack = -1;
    /** Whether the muxer has started, which it does once the encoder says its format. */
    @GuardedBy("mMuxerLock") private boolean mMuxing;
    /** Whether the recording has stopped, after which nothing more is written. */
    @GuardedBy("mMuxerLock") private boolean mStopped;
    /** When the first frame written was captured, in microseconds, or -1. */
    @GuardedBy("mMuxerLock") private long mFirstCapturedUs = -1;
    /** When the last frame written was captured, in microseconds, or -1. */
    @GuardedBy("mMuxerLock") private long mLastCapturedUs = -1;
    /** The capture time the pauses so far take out of every frame after them, in microseconds. */
    @GuardedBy("mMuxerLock") private long mPausedUs;
    /** Whether the recording is paused. */
    @GuardedBy("mMuxerLock") private boolean mPaused;
    /**
     * Whether the recording has resumed since its last pause and the gap the pause left has not
     * been taken out yet: the first frame after the resume to come more than a frame and a half
     * after the one before it closes it. Frames the encoder held from before the pause come first,
     * a frame apart.
     */
    @GuardedBy("mMuxerLock") private boolean mClosingPause;
    /** The bytes of the frames written so far. */
    @GuardedBy("mMuxerLock") private long mBytesWritten;
    /** How many frames were written. */
    @GuardedBy("mMuxerLock") private int mFramesWritten;
    /** Whether a limit was reached, after which nothing more is written. */
    @GuardedBy("mMuxerLock") private boolean mLimitReported;

    /** Drains the encoder. */
    @Nullable private Thread mDrainThread;
    /** Whether the drain thread is to keep going; cleared to give everything back. */
    private volatile boolean mRunning;
    /** Set once the drain thread failed, which loses the recording. */
    private volatile boolean mFailed;

    SlowMotionRecorder(@NonNull File file, @NonNull Settings settings,
            @NonNull Listener listener) {
        mFile = file;
        mSettings = settings;
        mListener = listener;
    }

    /**
     * The format the encoder is configured with.
     *
     * <p>It takes no more than the rate recorded, which has the encoder's input drop the frames
     * between, evenly. Its rate, key frames and bit rate are on the clock the frames were captured
     * on, which the file runs slower than: a second of capture is several seconds of file, so a
     * key frame comes as often in the file as in an ordinary recording, and each frame is given
     * the bits a frame of an ordinary recording at the file's bit rate has.</p>
     *
     * @param bitRates the bit rates the encoder takes, or null where it does not say
     */
    @AnyThread
    @NonNull
    static MediaFormat videoFormat(@NonNull Settings settings,
            @Nullable Range<Integer> bitRates) {
        MediaFormat format = MediaFormat.createVideoFormat(settings.mimeType,
                settings.size.getWidth(), settings.size.getHeight());
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, encoderBitRate(settings, bitRates));
        format.setInteger(MediaFormat.KEY_FRAME_RATE, settings.frameRate);
        format.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL,
                (float) (KEY_FRAME_INTERVAL_SECONDS / settings.slowdown()));
        format.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, settings.frameRate);
        // Encoded as the camera captures, so no frame waits behind another.
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        format.setInteger(MediaFormat.KEY_OPERATING_RATE, settings.frameRate);
        // Suspended until the recording starts, so the frames before it are dropped.
        format.setInteger(MediaFormat.KEY_CREATE_INPUT_SURFACE_SUSPENDED, 1);
        return format;
    }

    /**
     * The bit rate the encoder is asked for, on the clock the frames were captured on: the file's,
     * times the slowdown, held to what the encoder takes.
     */
    @VisibleForTesting
    static int encoderBitRate(@NonNull Settings settings, @Nullable Range<Integer> bitRates) {
        long bitRate = Math.min(Integer.MAX_VALUE,
                Math.round(settings.bitRate * settings.slowdown()));
        return bitRates == null ? (int) bitRate : bitRates.clamp((int) bitRate);
    }

    /**
     * Makes the encoder and the muxer.
     *
     * @throws IOException if the encoder or the file cannot be had
     */
    @MainThread
    void prepare() throws IOException {
        try {
            MediaCodec encoder = MediaCodec.createEncoderByType(mSettings.mimeType);
            mEncoder = encoder;
            encoder.configure(videoFormat(mSettings, bitRates(encoder, mSettings.mimeType)),
                    null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            mInputSurface = encoder.createInputSurface();
            // Started now, so the frames before the recording starts are consumed and dropped
            // rather than held up in the camera.
            encoder.start();

            MediaMuxer muxer = new MediaMuxer(mFile.getAbsolutePath(), muxerFormat(mSettings));
            muxer.setOrientationHint(mSettings.orientationHint);
            Location location = mSettings.location;
            if (location != null) {
                muxer.setLocation((float) location.getLatitude(),
                        (float) location.getLongitude());
            }
            synchronized (mMuxerLock) {
                mMuxer = muxer;
            }
        } catch (IOException | RuntimeException error) {
            release();
            throw error instanceof IOException ? (IOException) error
                    : new IOException("Unable to prepare a slow-motion recording", error);
        }
    }

    /** The bit rates an encoder takes for a type, or null where it does not say. */
    @Nullable
    private static Range<Integer> bitRates(@NonNull MediaCodec encoder, @NonNull String mimeType) {
        try {
            MediaCodecInfo.VideoCapabilities video = encoder.getCodecInfo()
                    .getCapabilitiesForType(mimeType).getVideoCapabilities();
            return video == null ? null : video.getBitrateRange();
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to read what bit rates the encoder takes", error);
            return null;
        }
    }

    /** The container a type of video is written in: WebM for VP8 and VP9, MP4 for the rest. */
    @VisibleForTesting
    static int muxerFormat(@NonNull Settings settings) {
        return MediaFormat.MIMETYPE_VIDEO_VP8.equals(settings.mimeType)
                || MediaFormat.MIMETYPE_VIDEO_VP9.equals(settings.mimeType)
                ? MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
                : MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4;
    }

    /** Where the camera writes the frames, once prepared. */
    @MainThread
    @Nullable
    Surface getSurface() {
        return mInputSurface;
    }

    /**
     * Takes the camera's frames from now on.
     *
     * @throws IllegalStateException if not prepared
     */
    @MainThread
    void start() {
        MediaCodec encoder = mEncoder;
        if (encoder == null) {
            throw new IllegalStateException("Not prepared");
        }
        suspend(encoder, false);
        mRunning = true;
        mDrainThread = new Thread(() -> drain(encoder), "SlowMotionRecorder");
        mDrainThread.start();
    }

    /**
     * Pauses the recording: nothing captured from now until {@link #resume} is kept. Does nothing
     * while paused.
     *
     * @throws IllegalStateException if not started
     */
    @MainThread
    void pause() {
        MediaCodec encoder = mEncoder;
        if (encoder == null || !mRunning) {
            throw new IllegalStateException("Not started");
        }
        synchronized (mMuxerLock) {
            if (mPaused) {
                return;
            }
            mPaused = true;
        }
        suspend(encoder, true);
    }

    /**
     * Carries a paused recording on: what is captured from now is kept, written a frame after
     * what came before the pause. Does nothing unless paused.
     */
    @MainThread
    void resume() {
        MediaCodec encoder = mEncoder;
        if (encoder == null) {
            return;
        }
        synchronized (mMuxerLock) {
            if (!mPaused) {
                return;
            }
            mPaused = false;
            mClosingPause = true;
        }
        suspend(encoder, false);
    }

    /** Suspends the encoder's input, which drops the frames from now on, or takes it back. */
    @MainThread
    private static void suspend(@NonNull MediaCodec encoder, boolean suspended) {
        Bundle parameters = new Bundle();
        parameters.putInt(MediaCodec.PARAMETER_KEY_SUSPEND, suspended ? 1 : 0);
        encoder.setParameters(parameters);
    }

    /**
     * Ends the recording and finishes the file, with every frame the encoder was given.
     *
     * @throws IllegalStateException if nothing was recorded, or it failed: the file is not a
     *     recording, as MediaRecorder says by failing to stop
     */
    @MainThread
    void stop() {
        MediaCodec encoder = mEncoder;
        if (encoder == null) {
            throw new IllegalStateException("Not prepared");
        }
        if (mRunning) {
            try {
                encoder.signalEndOfInputStream();
            } catch (IllegalStateException error) {
                Log.w(TAG, "The encoder would not end its stream", error);
            }
        }
        // A drain thread that hasn't ended the stream by then is left for release() to end.
        join(mDrainThread);
        boolean recorded;
        synchronized (mMuxerLock) {
            mStopped = true;
            recorded = mMuxing && mFramesWritten > 0 && !mFailed;
            MediaMuxer muxer = mMuxer;
            if (muxer != null && mMuxing) {
                try {
                    muxer.stop();
                } catch (IllegalStateException error) {
                    Log.w(TAG, "The muxer would not finish the file", error);
                    recorded = false;
                }
            }
            mMuxing = false;
        }
        if (!recorded) {
            throw new IllegalStateException("Nothing was recorded");
        }
    }

    /** Gives everything back. Safe to call more than once. */
    @MainThread
    void release() {
        mRunning = false;
        join(mDrainThread);
        mDrainThread = null;
        if (mEncoder != null) {
            mEncoder.release();
            mEncoder = null;
        }
        if (mInputSurface != null) {
            mInputSurface.release();
            mInputSurface = null;
        }
        synchronized (mMuxerLock) {
            if (mMuxer != null) {
                mMuxer.release();
                mMuxer = null;
            }
        }
    }

    /** Writes the encoder's output until it ends its stream, or until released. */
    @WorkerThread
    private void drain(@NonNull MediaCodec encoder) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        try {
            while (mRunning) {
                int index = encoder.dequeueOutputBuffer(info, DRAIN_TIMEOUT_MICROS);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    startMuxer(encoder.getOutputFormat());
                } else if (index >= 0) {
                    ByteBuffer data = encoder.getOutputBuffer(index);
                    boolean ended = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (data != null && info.size > 0
                            && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        write(data, info);
                    }
                    encoder.releaseOutputBuffer(index, false);
                    if (ended) {
                        return;
                    }
                }
            }
        } catch (RuntimeException error) {
            Log.e(TAG, "The encoder failed", error);
            if (!mFailed) {
                mFailed = true;
                mListener.onError();
            }
        }
    }

    /**
     * Adds the track once the encoder says its format, tagged with the rate it was captured at,
     * as MediaRecorder tags slow motion, and starts the muxer.
     */
    @WorkerThread
    private void startMuxer(@NonNull MediaFormat format) {
        synchronized (mMuxerLock) {
            MediaMuxer muxer = mMuxer;
            if (muxer == null || mStopped || mMuxing) {
                return;
            }
            format.setInteger(MediaFormat.KEY_CAPTURE_RATE, mSettings.frameRate);
            mTrack = muxer.addTrack(format);
            muxer.start();
            mMuxing = true;
        }
    }

    /**
     * Writes a frame at its time in the file, unless it would take the recording past a limit:
     * the listener is then told, once, and nothing more is written.
     */
    @WorkerThread
    private void write(@NonNull ByteBuffer data, @NonNull MediaCodec.BufferInfo captured) {
        synchronized (mMuxerLock) {
            MediaMuxer muxer = mMuxer;
            if (muxer == null || !mMuxing || mStopped || mLimitReported) {
                return;
            }
            long capturedUs = captured.presentationTimeUs;
            long frameUs = 1_000_000L / mSettings.frameRate;
            if (mClosingPause && mLastCapturedUs >= 0
                    && capturedUs - mLastCapturedUs > frameUs * 3 / 2) {
                mPausedUs += capturedUs - mLastCapturedUs - frameUs;
                mClosingPause = false;
            }
            if (mFirstCapturedUs < 0) {
                mFirstCapturedUs = capturedUs;
            }
            long fileUs = fileTimeUs(capturedUs - mPausedUs - mFirstCapturedUs,
                    mSettings.slowdown());
            if (reachedLimit(mSettings, fileBytes(mBytesWritten + captured.size,
                    mFramesWritten + 1), fileUs)) {
                mLimitReported = true;
                mListener.onLimitReached();
                return;
            }
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            info.set(captured.offset, captured.size, fileUs, captured.flags);
            muxer.writeSampleData(mTrack, data, info);
            mLastCapturedUs = Math.max(mLastCapturedUs, capturedUs);
            mBytesWritten += captured.size;
            mFramesWritten++;
        }
    }

    /**
     * When a frame plays in the file, in microseconds, given how long after the first frame it
     * was captured, with the pauses taken out: that much later times the slowdown.
     */
    @VisibleForTesting
    static long fileTimeUs(long sinceFirstUs, double slowdown) {
        return Math.round(sinceFirstUs * slowdown);
    }

    /**
     * How large a file of these samples comes out, at most: the size limit is on the file, as
     * MediaRecorder's is, and the boxes that index the samples are written after them.
     */
    @VisibleForTesting
    static long fileBytes(long sampleBytes, int samples) {
        return sampleBytes + CONTAINER_BYTES + (long) samples * INDEX_BYTES_PER_SAMPLE;
    }

    /**
     * Whether a file this large, with this much video in microseconds, has reached a limit. The
     * duration limit is on the video, as MediaRecorder's is, not on the time it took to record.
     */
    @VisibleForTesting
    static boolean reachedLimit(@NonNull Settings settings, long bytes, long fileUs) {
        return (settings.maxFileSize > 0 && bytes >= settings.maxFileSize)
                || (settings.maxDurationMillis > 0
                        && fileUs >= settings.maxDurationMillis * 1_000);
    }

    /** Waits a while for a thread to finish, if there is one. */
    private static void join(@Nullable Thread thread) {
        if (thread == null) {
            return;
        }
        try {
            thread.join(STOP_TIMEOUT_MILLIS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }
}
