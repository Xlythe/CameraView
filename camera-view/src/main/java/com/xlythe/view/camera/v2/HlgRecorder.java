package com.xlythe.view.camera.v2;

import android.Manifest;
import android.location.Location;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.media.MediaMuxer;
import android.os.Bundle;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.AnyThread;
import androidx.annotation.GuardedBy;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RequiresPermission;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.gl.LogCurve;
import com.xlythe.view.camera.AudioProcessor;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.MicrophoneDirections;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Records HEVC Main 10 in BT.2020 HLG, with AAC audio, from what an effect draws into its input
 * surface: what a {@link MediaRecorder} does for the camera's own HDR recording, for a recording
 * drawn through GL.
 *
 * <p>Separate from MediaRecorder because it cannot do this. Handed RGBA from GL, the platform
 * converts it to Y'CbCr as BT.601 and tags the file that way, whatever the frames' dataspace says,
 * and MediaRecorder has no way to say otherwise. An encoder told BT.2020 and HLG converts and tags
 * the frames as that, so the HLG the effect draws reaches the file as HLG.</p>
 *
 * <p>Video timestamps are the ones the effect gives each frame, which is when the camera captured
 * it, on the monotonic clock; audio is timed on the same clock from the AudioRecord's own
 * timestamps. As MediaRecorder does, the file holds what was captured from {@link #start} to
 * {@link #stop}: the encoder's input surface is suspended until the start, which drops the frames
 * the effect drew before it, and each track ends at the first sample from the stop on. Every
 * method other than the listener's is called on the main thread; the encoders are drained on
 * threads of their own.</p>
 *
 * <p>Paused, as MediaRecorder pauses, it keeps nothing captured from the {@link #pause} to the
 * {@link #resume}, and writes what comes after as early as the pauses add up to, so the file
 * plays straight through, sound and picture together. The encoder's input surface is suspended
 * for the pause, so the frames after it follow on from the last before it.</p>
 */
@RequiresApi(34)
final class HlgRecorder {
    private static final String TAG = "HlgRecorder";

    /** How long a drain waits for an encoder's output before looking again. */
    private static final long DRAIN_TIMEOUT_MICROS = 10_000;
    /** How long stopping waits for the encoders to finish. */
    private static final long STOP_TIMEOUT_MILLIS = 5_000;
    /**
     * How long stopping waits for a video frame captured from the stop on, which says every frame
     * captured before it has been drawn, before ending the video anyway: a camera that has
     * stopped sending frames sends no such frame.
     */
    private static final long STOP_GRACE_MILLIS = 200;
    /** Seconds between key frames, as a camera's own recordings have. */
    private static final int KEY_FRAME_INTERVAL_SECONDS = 1;
    /** Bytes in one 16-bit PCM sample of one channel. */
    private static final int BYTES_PER_SAMPLE = 2;
    /**
     * Bytes the file holds besides its samples, allowed for against the size limit: the boxes
     * that describe the file and its tracks. About 2.6 KB on a Galaxy S25 Ultra, with a location.
     */
    private static final int CONTAINER_BYTES = 4_096;
    /**
     * Bytes the file's index takes for each sample, allowed for likewise: its size, its time and
     * where its chunk starts. About 6 on a Galaxy S25 Ultra.
     */
    private static final int INDEX_BYTES_PER_SAMPLE = 16;
    /**
     * The most encoded audio kept waiting for the video, in bytes: about a minute of AAC at 128
     * kb/s. A camera that stops sending frames, or a video encoder that never says its format,
     * would otherwise have the recorder keep every sample it hears until the recording stops;
     * past this, the oldest is dropped.
     */
    @VisibleForTesting
    static final int MAX_WAITING_AUDIO_BYTES = 1 << 20;
    /**
     * The most encoded video kept waiting for the muxer to start, in bytes: about three seconds
     * at 20 Mb/s. The muxer starts once both encoders have said their formats, which they do
     * within a frame or two of the start, but an audio encoder that never does would otherwise
     * have the recorder keep every frame until the recording stops, 2.5 MB a second at 20 Mb/s.
     * Past this, the oldest frames are dropped.
     */
    @VisibleForTesting
    static final int MAX_PENDING_VIDEO_BYTES = 8 << 20;

    /** Told when the recording has reached a limit, or failed. Called on a drain thread. */
    interface Listener {
        /** The duration or size limit was reached; the caller is to stop the recording. */
        void onLimitReached();

        /** An encoder or the muxer failed; the recording is lost. */
        void onError();
    }

    /** How the recording is made: its size, rates and limits. */
    static final class Settings {
        /** The frame size. */
        @NonNull final Size size;
        /** Frames a second. */
        final int frameRate;
        /** The video bit rate, in bits a second. */
        final int videoBitRate;
        /** The HEVC level to encode Main 10 at. */
        final int level;
        /** Audio samples a second. */
        final int audioSampleRate;
        /** Audio channels: 1 or 2. */
        final int audioChannels;
        /** The audio bit rate, in bits a second. */
        final int audioBitRate;
        /** How far the file is tagged to be turned clockwise when shown. */
        final int orientationHint;
        /** Where the recording was made, or null. */
        @Nullable final Location location;
        /** The longest the recording may run, in milliseconds, or 0 or less for no limit. */
        final long maxDurationMillis;
        /** The largest the file may be, in bytes, or 0 or less for no limit. */
        final long maxFileSize;
        /**
         * Whether the effect draws log ({@link LogCurve}) rather than
         * HLG, which the file is tagged as instead: BT.2020, with no transfer of HLG's, so a
         * player shows it flat, as log footage is, and a grading tool decodes it.
         */
        boolean log;
        /**
         * Whether the file has sound. Without it the microphone is never opened, the file has
         * the picture alone, and the muxer starts on the video track, as MediaRecorder does with
         * no audio source.
         */
        boolean sound = true;

        Settings(@NonNull Size size, int frameRate, int videoBitRate, int level,
                int audioSampleRate, int audioChannels, int audioBitRate, int orientationHint,
                @Nullable Location location, long maxDurationMillis, long maxFileSize) {
            this.size = size;
            this.frameRate = frameRate;
            this.videoBitRate = videoBitRate;
            this.level = level;
            this.audioSampleRate = audioSampleRate;
            this.audioChannels = audioChannels;
            this.audioBitRate = audioBitRate;
            this.orientationHint = orientationHint;
            this.location = location;
            this.maxDurationMillis = maxDurationMillis;
            this.maxFileSize = maxFileSize;
        }
    }

    /** The file written. */
    @NonNull private final File mFile;
    /** How it is made. */
    @NonNull private final Settings mSettings;
    /** Told of limits and failures. */
    @NonNull private final Listener mListener;
    /** Guards the muxer and the track state below. */
    private final Object mMuxerLock = new Object();

    /** The video encoder, or null before {@link #prepare} and after {@link #release}. */
    @Nullable private MediaCodec mVideoEncoder;
    /** The audio encoder, likewise. */
    @Nullable private MediaCodec mAudioEncoder;
    /** The microphone, likewise. */
    @Nullable private AudioRecord mAudioRecord;
    /** The effect's way into the video encoder. */
    @Nullable private Surface mInputSurface;
    /** Writes the file. */
    @GuardedBy("mMuxerLock") @Nullable private MediaMuxer mMuxer;
    /** The muxer's video track, or -1 before the encoder says its format. */
    @GuardedBy("mMuxerLock") private int mVideoTrack = -1;
    /** The muxer's audio track, likewise. */
    @GuardedBy("mMuxerLock") private int mAudioTrack = -1;
    /** Whether the muxer has started, which it does once it has both tracks. */
    @GuardedBy("mMuxerLock") private boolean mMuxing;
    /**
     * Video frames encoded before the muxer started, written once it does: no more than
     * {@link #MAX_PENDING_VIDEO_BYTES}.
     */
    @GuardedBy("mMuxerLock") private final ArrayDeque<PendingSample> mPendingVideo =
            new ArrayDeque<>();
    /** The bytes of the frames in {@link #mPendingVideo}. */
    @GuardedBy("mMuxerLock") private long mPendingVideoBytes;
    /** Whether waiting video has been dropped, which is logged once. */
    @GuardedBy("mMuxerLock") private boolean mDroppedVideo;
    /**
     * Whether the video is dropped until the next key frame: the frames up to it depend on
     * frames that were dropped, so they cannot be decoded.
     */
    @GuardedBy("mMuxerLock") private boolean mVideoAwaitingKeyFrame;
    /**
     * Audio encoded ahead of the video, held until a video frame as late has been written, so
     * that the audio ends with the video rather than running on past the last frame the effect
     * drew: the camera stops sending frames before the recording is stopped. Held from the start,
     * while the muxer waits to start too.
     */
    @GuardedBy("mMuxerLock") private final ArrayDeque<PendingSample> mHeldAudio =
            new ArrayDeque<>();
    /** The bytes of the audio in {@link #mHeldAudio}. */
    @GuardedBy("mMuxerLock") private long mWaitingAudioBytes;
    /** Whether waiting audio has been dropped, which is logged once. */
    @GuardedBy("mMuxerLock") private boolean mDroppedAudio;
    /**
     * Whether the recording has stopped, after which nothing more is kept or written: the file
     * is finished, and a drain thread that stopping could not wait for may still be encoding.
     */
    @GuardedBy("mMuxerLock") private boolean mStopped;
    /**
     * When each pause began, in microseconds on the monotonic clock, in order. A sample
     * captured from one up to its end in {@link #mPauseEnds} is dropped.
     */
    @GuardedBy("mMuxerLock") private final List<Long> mPauseStarts = new ArrayList<>();
    /**
     * When each pause ended, likewise, one short of {@link #mPauseStarts} while paused. A sample
     * captured after a pause is written as much earlier as the pauses before it lasted.
     */
    @GuardedBy("mMuxerLock") private final List<Long> mPauseEnds = new ArrayList<>();
    /** The last video timestamp written, in microseconds, or -1. */
    @GuardedBy("mMuxerLock") private long mLastVideoTimeUs = -1;
    /** The first video timestamp written, in microseconds, or -1. */
    @GuardedBy("mMuxerLock") private long mFirstVideoTimeUs = -1;
    /** The bytes of the samples written so far. */
    @GuardedBy("mMuxerLock") private long mBytesWritten;
    /** How many samples, audio and video, were written. */
    @GuardedBy("mMuxerLock") private int mSamplesWritten;
    /** How many video frames were written. */
    @GuardedBy("mMuxerLock") private int mVideoFrames;
    /**
     * Whether a limit was reached, after which nothing more is written and the listener, told
     * once, has the recording stopped.
     */
    @GuardedBy("mMuxerLock") private boolean mLimitReported;

    /** Drains the video encoder. */
    @Nullable private Thread mVideoThread;
    /** Reads the microphone into the audio encoder, and drains it. */
    @Nullable private Thread mAudioThread;
    /** Whether the threads are to keep going; cleared to give everything back. */
    private volatile boolean mRunning;
    /**
     * When the recording stops, in microseconds on the monotonic clock, or {@link Long#MAX_VALUE}
     * until {@link #stop} is called.
     */
    private volatile long mStopUs = Long.MAX_VALUE;
    /** Set once a drain thread failed, which loses the recording. */
    private volatile boolean mFailed;
    /**
     * Changes the sound between the microphone and the encoder, as the app asked: the voice, its
     * own processor, gain, mute, wind reduction and the level meter, started and stopped on the
     * audio thread. Null to leave it as the microphone gives it.
     */
    @Nullable private AudioProcessor mProcessor;
    /** The sound input the app chose, or null for the camera's own. */
    @Nullable private AudioDeviceInfo mInput;
    /** Which way the app chose for the microphone to listen. */
    @CameraView.MicrophoneDirection
    private int mDirection = CameraView.MICROPHONE_DIRECTION_CAMERA;
    /** The samples read, as shorts for {@link #mProcessor}, reused. Audio thread. */
    @NonNull private short[] mSamples = new short[0];

    HlgRecorder(@NonNull File file, @NonNull Settings settings, @NonNull Listener listener) {
        mFile = file;
        mSettings = settings;
        mListener = listener;
    }

    /**
     * Records the sound through processors, or from an input or a direction, the app asked for.
     * Called before {@link #prepare}.
     */
    @MainThread
    void setSound(@Nullable AudioProcessor processor, @Nullable AudioDeviceInfo input,
            @CameraView.MicrophoneDirection int direction) {
        mProcessor = processor;
        mInput = input;
        mDirection = direction;
    }

    /** The format the video encoder is configured with: HEVC Main 10 in BT.2020 HLG. */
    @AnyThread
    @NonNull
    static MediaFormat videoFormat(@NonNull Settings settings) {
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC,
                settings.size.getWidth(), settings.size.getHeight());
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, settings.videoBitRate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, settings.frameRate);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_FRAME_INTERVAL_SECONDS);
        format.setInteger(MediaFormat.KEY_PROFILE,
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10);
        if (settings.level > 0) {
            format.setInteger(MediaFormat.KEY_LEVEL, settings.level);
        }
        format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020);
        format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, settings.log
                ? MediaFormat.COLOR_TRANSFER_SDR_VIDEO : MediaFormat.COLOR_TRANSFER_HLG);
        format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
        // Suspended until the recording starts, so what the effect draws before it is dropped.
        format.setInteger(MediaFormat.KEY_CREATE_INPUT_SURFACE_SUSPENDED, 1);
        return format;
    }

    /** The format the audio encoder is configured with: AAC LC. */
    @AnyThread
    @NonNull
    static MediaFormat audioFormat(@NonNull Settings settings) {
        MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC,
                settings.audioSampleRate, settings.audioChannels);
        format.setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        format.setInteger(MediaFormat.KEY_BIT_RATE, settings.audioBitRate);
        return format;
    }

    /**
     * Makes the encoders, the microphone and the muxer.
     *
     * @throws IOException if an encoder, the microphone or the file cannot be had
     */
    @MainThread
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    void prepare() throws IOException {
        try {
            MediaCodec video = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC);
            mVideoEncoder = video;
            video.configure(videoFormat(mSettings), null, null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE);
            mInputSurface = video.createInputSurface();
            // Started now, so the frames drawn before the recording starts are consumed and
            // dropped rather than queued to be encoded once it does.
            video.start();

            if (!mSettings.sound) {
                prepareMuxer();
                return;
            }
            MediaCodec audio = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            mAudioEncoder = audio;
            audio.configure(audioFormat(mSettings), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);

            int channelMask = mSettings.audioChannels == 2
                    ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
            int minimum = AudioRecord.getMinBufferSize(mSettings.audioSampleRate, channelMask,
                    AudioFormat.ENCODING_PCM_16BIT);
            // CAMCORDER, as the camera's own recordings use: the microphone facing the way the
            // camera does, with the camcorder tuning rather than the voice-call one.
            AudioRecord record = new AudioRecord(MediaRecorder.AudioSource.CAMCORDER,
                    mSettings.audioSampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minimum, 0) * 2);
            mAudioRecord = record;
            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IOException("The microphone would not open");
            }
            if (mInput != null && !record.setPreferredDevice(mInput)) {
                Log.w(TAG, "The audio input " + mInput.getProductName() + " was refused");
            }
            MicrophoneDirections.choose(record, mDirection);

            prepareMuxer();
        } catch (IOException | RuntimeException error) {
            release();
            throw error instanceof IOException ? (IOException) error
                    : new IOException("Unable to prepare an HLG recording", error);
        }
    }

    /** Makes the muxer, tagged with the orientation and the location. */
    @MainThread
    private void prepareMuxer() throws IOException {
        MediaMuxer muxer = new MediaMuxer(mFile.getAbsolutePath(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        muxer.setOrientationHint(mSettings.orientationHint);
        Location location = mSettings.location;
        if (location != null) {
            muxer.setLocation((float) location.getLatitude(), (float) location.getLongitude());
        }
        synchronized (mMuxerLock) {
            mMuxer = muxer;
        }
    }

    /** Where the effect draws the frames, once prepared. */
    @MainThread
    @Nullable
    Surface getSurface() {
        return mInputSurface;
    }

    /**
     * Starts the encoders and the microphone.
     *
     * @throws IllegalStateException if not prepared, or if one will not start
     */
    @MainThread
    void start() {
        MediaCodec video = mVideoEncoder;
        MediaCodec audio = mAudioEncoder;
        AudioRecord record = mAudioRecord;
        if (video == null || (mSettings.sound && (audio == null || record == null))) {
            throw new IllegalStateException("Not prepared");
        }
        long startUs = TimeUnit.NANOSECONDS.toMicros(System.nanoTime());
        Bundle resume = new Bundle();
        resume.putInt(MediaCodec.PARAMETER_KEY_SUSPEND, 0);
        resume.putLong(MediaCodec.PARAMETER_KEY_SUSPEND_TIME, startUs);
        video.setParameters(resume);
        if (audio != null && record != null) {
            audio.start();
            record.startRecording();
        }
        mRunning = true;
        mVideoThread = new Thread(() -> drainVideo(video), "HlgRecorderVideo");
        mVideoThread.start();
        if (audio != null && record != null) {
            mAudioThread = new Thread(() -> encodeAudio(record, audio), "HlgRecorderAudio");
            mAudioThread.start();
        }
    }

    /**
     * Pauses the recording: nothing captured from now until {@link #resume} is kept. Does
     * nothing while paused.
     *
     * @throws IllegalStateException if not started
     */
    @MainThread
    void pause() {
        MediaCodec video = mVideoEncoder;
        if (video == null || !mRunning) {
            throw new IllegalStateException("Not started");
        }
        long pausedUs = TimeUnit.NANOSECONDS.toMicros(System.nanoTime());
        synchronized (mMuxerLock) {
            if (isPausedLocked()) {
                return;
            }
            mPauseStarts.add(pausedUs);
        }
        suspendVideo(video, true, pausedUs);
    }

    /**
     * Carries a paused recording on: what is captured from now is kept, written straight after
     * what came before the pause. Does nothing unless paused.
     */
    @MainThread
    void resume() {
        MediaCodec video = mVideoEncoder;
        if (video == null) {
            return;
        }
        long resumedUs = TimeUnit.NANOSECONDS.toMicros(System.nanoTime());
        synchronized (mMuxerLock) {
            if (!isPausedLocked()) {
                return;
            }
            mPauseEnds.add(resumedUs);
        }
        suspendVideo(video, false, resumedUs);
    }

    /**
     * Suspends the video encoder's input from a moment, which drops the frames drawn from then
     * on, or takes it back from a moment, which drops those drawn before.
     */
    @MainThread
    private static void suspendVideo(@NonNull MediaCodec video, boolean suspended, long fromUs) {
        Bundle parameters = new Bundle();
        parameters.putInt(MediaCodec.PARAMETER_KEY_SUSPEND, suspended ? 1 : 0);
        parameters.putLong(MediaCodec.PARAMETER_KEY_SUSPEND_TIME, fromUs);
        video.setParameters(parameters);
    }

    /** Whether the recording is paused. */
    @GuardedBy("mMuxerLock")
    private boolean isPausedLocked() {
        return mPauseStarts.size() > mPauseEnds.size();
    }

    /**
     * Ends the recording and finishes the file. Stopped while paused, the file ends where the
     * pause began.
     *
     * @throws IllegalStateException if nothing was recorded, or it failed: the file is not a
     *     recording, as MediaRecorder says by failing to stop
     */
    @MainThread
    void stop() {
        MediaCodec video = mVideoEncoder;
        if (video == null) {
            throw new IllegalStateException("Not prepared");
        }
        mStopUs = TimeUnit.NANOSECONDS.toMicros(System.nanoTime());
        boolean paused;
        synchronized (mMuxerLock) {
            paused = isPausedLocked();
        }
        if (paused && mRunning) {
            // Taken back from the stop, so the first frame from it on ends the video at once
            // rather than after the wait for one; the pause still drops it.
            suspendVideo(video, false, mStopUs);
        }
        // A thread that hasn't finished by then is kept, for release() to end.
        join(mVideoThread);
        join(mAudioThread);
        boolean recorded;
        synchronized (mMuxerLock) {
            // The audio as late as the last frame, a frame's length on; the rest has no picture.
            releaseHeldAudio();
            mStopped = true;
            mHeldAudio.clear();
            mWaitingAudioBytes = 0;
            mPendingVideo.clear();
            mPendingVideoBytes = 0;
            recorded = mMuxing && mVideoFrames > 0 && !mFailed;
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
        join(mVideoThread);
        join(mAudioThread);
        mVideoThread = null;
        mAudioThread = null;
        if (mAudioRecord != null) {
            try {
                mAudioRecord.stop();
            } catch (IllegalStateException error) {
                // Never started.
            }
            mAudioRecord.release();
            mAudioRecord = null;
        }
        if (mVideoEncoder != null) {
            mVideoEncoder.release();
            mVideoEncoder = null;
        }
        if (mAudioEncoder != null) {
            mAudioEncoder.release();
            mAudioEncoder = null;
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
            mPendingVideo.clear();
            mPendingVideoBytes = 0;
            mHeldAudio.clear();
            mWaitingAudioBytes = 0;
        }
    }

    /** Writes the video encoder's output until it says the stream has ended. */
    @WorkerThread
    private void drainVideo(@NonNull MediaCodec encoder) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long stopSeenNanos = 0;
        boolean endSignalled = false;
        long deadline = 0;
        try {
            while (true) {
                if (!mRunning) {
                    return;
                }
                if (mStopUs != Long.MAX_VALUE && stopSeenNanos == 0) {
                    stopSeenNanos = System.nanoTime();
                }
                if (!endSignalled && stopSeenNanos != 0 && System.nanoTime() - stopSeenNanos
                        > TimeUnit.MILLISECONDS.toNanos(STOP_GRACE_MILLIS)) {
                    Log.w(TAG, "No frame from the stop on arrived, so the video ends where it is");
                    encoder.signalEndOfInputStream();
                    endSignalled = true;
                }
                if (endSignalled && deadline == 0) {
                    deadline = System.nanoTime()
                            + TimeUnit.MILLISECONDS.toNanos(STOP_TIMEOUT_MILLIS);
                }
                if (deadline != 0 && System.nanoTime() > deadline) {
                    Log.w(TAG, "The video encoder never ended its stream");
                    return;
                }
                int index = encoder.dequeueOutputBuffer(info, DRAIN_TIMEOUT_MICROS);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    addTrack(encoder.getOutputFormat(), true);
                } else if (index >= 0) {
                    ByteBuffer data = encoder.getOutputBuffer(index);
                    boolean ended = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    boolean afterStop = info.presentationTimeUs >= mStopUs;
                    if (afterStop && !endSignalled) {
                        // Every frame captured before the stop has been drawn and encoded.
                        encoder.signalEndOfInputStream();
                        endSignalled = true;
                    }
                    if (data != null && info.size > 0 && !afterStop
                            && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        write(true, data, info);
                    }
                    encoder.releaseOutputBuffer(index, false);
                    if (ended) {
                        return;
                    }
                }
            }
        } catch (RuntimeException error) {
            fail("The video encoder failed", error);
        }
    }

    /** Reads the microphone into the audio encoder, writing what it encodes, until stopped. */
    @WorkerThread
    private void encodeAudio(@NonNull AudioRecord record, @NonNull MediaCodec encoder) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        AudioTimestamp timestamp = new AudioTimestamp();
        long framesRead = 0;
        boolean endQueued = false;
        int frameBytes = BYTES_PER_SAMPLE * mSettings.audioChannels;
        AudioProcessor processor = mProcessor;
        try {
            if (processor != null) {
                processor.onAudioStarted(mSettings.audioSampleRate, mSettings.audioChannels);
            }
            while (true) {
                if (!mRunning && endQueued) {
                    // Released while waiting for the end of the stream, which may never come.
                    return;
                }
                if (!endQueued) {
                    int input = encoder.dequeueInputBuffer(DRAIN_TIMEOUT_MICROS);
                    if (input >= 0) {
                        ByteBuffer buffer = encoder.getInputBuffer(input);
                        long nextUs = audioTimeUs(record, timestamp, framesRead);
                        if (!mRunning || buffer == null || nextUs >= mStopUs) {
                            encoder.queueInputBuffer(input, 0, 0, nextUs,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            endQueued = true;
                        } else {
                            buffer.clear();
                            int read = record.read(buffer, buffer.remaining());
                            int bytes = Math.max(read, 0);
                            if (mProcessor != null && bytes > 0) {
                                process(buffer, bytes - bytes % frameBytes);
                            }
                            encoder.queueInputBuffer(input, 0, bytes, nextUs, 0);
                            framesRead += bytes / frameBytes;
                        }
                    }
                }
                int index = encoder.dequeueOutputBuffer(info, DRAIN_TIMEOUT_MICROS);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    addTrack(encoder.getOutputFormat(), false);
                } else if (index >= 0) {
                    ByteBuffer data = encoder.getOutputBuffer(index);
                    boolean ended = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (data != null && info.size > 0
                            && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        write(false, data, info);
                    }
                    encoder.releaseOutputBuffer(index, false);
                    if (ended) {
                        return;
                    }
                }
            }
        } catch (RuntimeException error) {
            fail("The audio encoder failed", error);
        } finally {
            if (processor != null) {
                try {
                    processor.onAudioStopped();
                } catch (RuntimeException error) {
                    Log.w(TAG, "The sound's processors failed to stop", error);
                }
            }
        }
    }

    /** Runs the processors over the first {@code bytes} of PCM read into a buffer, in place. */
    @WorkerThread
    private void process(@NonNull ByteBuffer buffer, int bytes) {
        AudioProcessor processor = mProcessor;
        if (processor == null) {
            return;
        }
        int count = bytes / BYTES_PER_SAMPLE;
        if (mSamples.length < count) {
            mSamples = new short[count];
        }
        ShortBuffer samples = buffer.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer();
        samples.get(mSamples, 0, count);
        processor.onProcessAudio(mSamples, 0, count);
        samples.clear();
        samples.put(mSamples, 0, count);
    }

    /**
     * When the next frame read from the microphone was captured, in microseconds on the
     * monotonic clock the video is timed on.
     */
    @WorkerThread
    private long audioTimeUs(@NonNull AudioRecord record, @NonNull AudioTimestamp timestamp,
            long framesRead) {
        long nanos;
        if (record.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC)
                == AudioRecord.SUCCESS) {
            nanos = audioTimeNanos(timestamp.nanoTime, timestamp.framePosition, framesRead,
                    mSettings.audioSampleRate);
        } else {
            nanos = System.nanoTime();
        }
        return nanos / 1_000;
    }

    /**
     * When a frame was captured, given when another one was: the frames between them at the
     * sample rate.
     */
    @VisibleForTesting
    static long audioTimeNanos(long knownNanos, long knownFrame, long frame, int sampleRate) {
        return knownNanos + (frame - knownFrame) * 1_000_000_000L / sampleRate;
    }

    /** Adds a track once its encoder says its format, starting the muxer once both are in. */
    @WorkerThread
    private void addTrack(@NonNull MediaFormat format, boolean video) {
        synchronized (mMuxerLock) {
            MediaMuxer muxer = mMuxer;
            if (muxer == null || mStopped) {
                return;
            }
            if (video) {
                mVideoTrack = muxer.addTrack(format);
            } else {
                mAudioTrack = muxer.addTrack(format);
            }
            if (mVideoTrack >= 0 && (mAudioTrack >= 0 || !mSettings.sound) && !mMuxing) {
                muxer.start();
                mMuxing = true;
                // Each frame writes the held audio as late as it.
                for (PendingSample frame : mPendingVideo) {
                    writeVideoLocked(frame.data, frame.info);
                }
                mPendingVideo.clear();
                mPendingVideoBytes = 0;
            }
        }
    }

    /**
     * Writes a video frame straight from the encoder's buffer, or keeps a copy of a sample that
     * has to wait: a frame until the muxer starts, and audio until a frame as late is written.
     */
    @WorkerThread
    private void write(boolean video, @NonNull ByteBuffer data,
            @NonNull MediaCodec.BufferInfo captured) {
        synchronized (mMuxerLock) {
            if (mMuxer == null || mStopped) {
                return;
            }
            MediaCodec.BufferInfo info = withoutPausesLocked(captured);
            if (info == null) {
                // Captured while paused.
                return;
            }
            if (!video) {
                holdAudioLocked(new PendingSample(data, info));
                return;
            }
            boolean keyFrame = isKeyFrame(info);
            if (mVideoAwaitingKeyFrame && !keyFrame) {
                return;
            }
            mVideoAwaitingKeyFrame = false;
            if (mMuxing) {
                writeVideoLocked(data, info);
            } else {
                mPendingVideo.add(new PendingSample(data, info));
                mPendingVideoBytes += info.size;
                dropVideoPastLimitLocked();
            }
        }
    }

    /**
     * A sample's size, flags and time with the pauses before it taken out of its time, or null
     * for a sample captured during a pause.
     */
    @GuardedBy("mMuxerLock")
    @Nullable
    private MediaCodec.BufferInfo withoutPausesLocked(@NonNull MediaCodec.BufferInfo captured) {
        long capturedUs = captured.presentationTimeUs;
        long pausedUs = 0;
        for (int i = 0; i < mPauseStarts.size(); i++) {
            long start = mPauseStarts.get(i);
            long end = i < mPauseEnds.size() ? mPauseEnds.get(i) : Long.MAX_VALUE;
            if (capturedUs >= end) {
                pausedUs += end - start;
            } else if (capturedUs >= start) {
                return null;
            }
        }
        if (pausedUs == 0) {
            return captured;
        }
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        info.set(captured.offset, captured.size, capturedUs - pausedUs, captured.flags);
        return info;
    }

    /** Whether an encoded frame is a key frame, which decodes without the frames before it. */
    @AnyThread
    private static boolean isKeyFrame(@NonNull MediaCodec.BufferInfo info) {
        return (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
    }

    /** Writes a video frame, then whatever audio held back is no later than it. */
    @GuardedBy("mMuxerLock")
    private void writeVideoLocked(@NonNull ByteBuffer data, @NonNull MediaCodec.BufferInfo info) {
        writeLocked(true, data, info);
        mLastVideoTimeUs = Math.max(mLastVideoTimeUs, info.presentationTimeUs);
        releaseHeldAudio();
    }

    /** Holds an audio sample back until a video frame as late has been written. */
    @GuardedBy("mMuxerLock")
    private void holdAudioLocked(@NonNull PendingSample sample) {
        mHeldAudio.add(sample);
        mWaitingAudioBytes += sample.info.size;
        releaseHeldAudio();
        dropAudioPastLimitLocked();
    }

    /** Drops the oldest audio waiting for the video, until no more than the limit waits. */
    @GuardedBy("mMuxerLock")
    private void dropAudioPastLimitLocked() {
        while (mWaitingAudioBytes > MAX_WAITING_AUDIO_BYTES && !mHeldAudio.isEmpty()) {
            mWaitingAudioBytes -= mHeldAudio.poll().info.size;
            if (!mDroppedAudio) {
                mDroppedAudio = true;
                Log.w(TAG, "No video has come for the audio, so the oldest audio is dropped");
            }
        }
    }

    /**
     * Drops the oldest video waiting for the muxer, until no more than the limit waits: a key
     * frame together with the frames after it that depend on it, so that what waits still starts
     * at a key frame.
     */
    @GuardedBy("mMuxerLock")
    private void dropVideoPastLimitLocked() {
        while (mPendingVideoBytes > MAX_PENDING_VIDEO_BYTES && !mPendingVideo.isEmpty()) {
            do {
                mPendingVideoBytes -= mPendingVideo.poll().info.size;
            } while (!mPendingVideo.isEmpty() && !isKeyFrame(mPendingVideo.peek().info));
            if (!mDroppedVideo) {
                mDroppedVideo = true;
                Log.w(TAG, "The muxer has not started, so the oldest video is dropped");
            }
        }
        if (mPendingVideo.isEmpty()) {
            // Every frame waiting was dropped, the newest too, which the next frames depend on.
            mVideoAwaitingKeyFrame = true;
        }
    }

    /** Writes the held audio up to a frame's length past the last video frame written. */
    @GuardedBy("mMuxerLock")
    private void releaseHeldAudio() {
        if (mLastVideoTimeUs < 0) {
            return;
        }
        long untilUs = mLastVideoTimeUs + 1_000_000L / Math.max(1, mSettings.frameRate);
        while (!mHeldAudio.isEmpty() && mHeldAudio.peek().info.presentationTimeUs <= untilUs) {
            PendingSample audio = mHeldAudio.poll();
            mWaitingAudioBytes -= audio.info.size;
            writeLocked(false, audio.data, audio.info);
        }
    }

    /**
     * Writes a sample to its track, unless it would take the recording past a limit: the
     * listener is then told, once, and nothing more is written.
     */
    @GuardedBy("mMuxerLock")
    private void writeLocked(boolean video, @NonNull ByteBuffer data,
            @NonNull MediaCodec.BufferInfo info) {
        MediaMuxer muxer = mMuxer;
        if (muxer == null || mLimitReported) {
            // Past a limit nothing more is written, as MediaRecorder writes nothing more.
            return;
        }
        if (mFirstVideoTimeUs < 0 && video) {
            mFirstVideoTimeUs = info.presentationTimeUs;
        }
        long durationUs = video && mFirstVideoTimeUs >= 0
                ? info.presentationTimeUs - mFirstVideoTimeUs : 0;
        long fileBytes = fileBytes(mBytesWritten + info.size, mSamplesWritten + 1);
        if (reachedLimit(mSettings, fileBytes, durationUs)) {
            mLimitReported = true;
            mListener.onLimitReached();
            return;
        }
        muxer.writeSampleData(video ? mVideoTrack : mAudioTrack, data, info);
        mBytesWritten += info.size;
        mSamplesWritten++;
        if (video) {
            mVideoFrames++;
        }
    }

    /**
     * How large a file of these samples comes out, at most: the size limit is on the file, as
     * MediaRecorder's is, and the boxes that index the samples are written after them, at the
     * stop.
     */
    @VisibleForTesting
    static long fileBytes(long sampleBytes, int samples) {
        return sampleBytes + CONTAINER_BYTES + (long) samples * INDEX_BYTES_PER_SAMPLE;
    }

    /** Whether a recording this large, and this long in microseconds, has reached a limit. */
    @VisibleForTesting
    static boolean reachedLimit(@NonNull Settings settings, long bytes, long durationUs) {
        return (settings.maxFileSize > 0 && bytes >= settings.maxFileSize)
                || (settings.maxDurationMillis > 0
                        && durationUs >= settings.maxDurationMillis * 1_000);
    }

    /** Logs a drain thread's failure and tells the listener, once. */
    @WorkerThread
    private void fail(@NonNull String message, @NonNull RuntimeException error) {
        Log.e(TAG, message, error);
        if (!mFailed) {
            mFailed = true;
            mListener.onError();
        }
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

    /** A sample that has to wait to be written, copied out of the encoder's buffer. */
    private static final class PendingSample {
        /** Its bytes. */
        @NonNull final ByteBuffer data;
        /** Its size, timestamp and flags. */
        @NonNull final MediaCodec.BufferInfo info;

        PendingSample(@NonNull ByteBuffer data, @NonNull MediaCodec.BufferInfo info) {
            ByteBuffer copy = ByteBuffer.allocate(info.size);
            ByteBuffer source = data.duplicate();
            source.position(info.offset);
            source.limit(info.offset + info.size);
            copy.put(source);
            copy.flip();
            this.data = copy;
            this.info = new MediaCodec.BufferInfo();
            this.info.set(0, info.size, info.presentationTimeUs, info.flags);
        }
    }
}
