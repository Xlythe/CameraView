package com.xlythe.view.camera;

import android.Manifest;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RequiresPermission;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Records a recording's sound itself, for a recorder that records only its picture: from the
 * microphone through the recording's processors into AAC, kept apart while the recording runs,
 * then written into the finished movie as its sound track, lined up with its first frame and
 * cut at its end.
 *
 * <p>This is the path a recording takes when the platform's recorder cannot do what the app
 * asked of the sound, such as a gain, mute or a level meter. The picture is recorded exactly as
 * it is without it. The microphone is opened before the recorder starts, so the sound covers the
 * first frame, and the movie's edit list starts it there.</p>
 */
@RequiresApi(16)
final class ProAudioRecorder {
    private static final String TAG = ICameraModule.TAG;

    /** The rates tried, best first: 48 kHz, as cameras record, then 44.1 kHz. */
    private static final int[] SAMPLE_RATES = {48_000, 44_100};

    /** The bit rate each channel is encoded at: transparent AAC for speech and music. */
    @VisibleForTesting
    static final int BIT_RATE_PER_CHANNEL = 96_000;

    /**
     * How many samples the AAC encoder puts ahead of the sound when it doesn't say: what the
     * platform's encoder adds, measured from a click's place in what it decodes to.
     */
    @VisibleForTesting
    static final int DEFAULT_PRIMING_SAMPLES = 2048;

    /** How long a wait for the encoder's buffers lasts before looking again. */
    private static final long CODEC_TIMEOUT_US = 10_000;

    /** How long stopping waits for the thread to finish the sound. */
    private static final long STOP_TIMEOUT_MILLIS = 5_000;

    /**
     * How many seconds of sound the microphone holds for the reading thread. The thread waits on
     * the encoder, which can stall for half a second while the camera's own encoder starts; a
     * microphone that fills meanwhile drops sound, and all that follows plays early.
     */
    private static final int BUFFER_SECONDS = 2;

    /**
     * How long stopping keeps reading for sound captured before the stop, in milliseconds. What
     * the microphone holds comes at once, so this only bounds the wait where the first sample's
     * time was read early.
     */
    private static final long TAIL_TIMEOUT_MILLIS = 500;

    /** How often the file's size is checked against its limit, in milliseconds. */
    private static final long LIMIT_CHECK_MILLIS = 500;

    /**
     * Bytes the movie gains besides the sound's frames, allowed for against the size limit: the
     * track's boxes and four bytes of index for each frame.
     */
    private static final int TRACK_BYTES = 4_096;

    /** What the app asked of the sound, read as the recording runs. */
    @NonNull
    private final ProAudio mSettings;

    /**
     * The processors the sound goes through, in order, started and stopped on the reading
     * thread.
     */
    @NonNull
    private final AudioProcessor mProcessors;

    /** Where the encoded frames are kept until the movie is finished. */
    @NonNull
    private final File mFrames;

    /** The movie being recorded, whose size counts against the limit with the sound's. */
    @NonNull
    private final File mVideo;

    /** The largest the finished movie may be, in bytes, or 0 or less for no limit. */
    private final long mMaxFileSize;

    /** Told, on the reading thread, when the movie and its sound reach the size limit. */
    @NonNull
    private final Runnable mOnLimitReached;

    /** The microphone. */
    @Nullable
    private AudioRecord mRecord;

    /** The AAC encoder. */
    @Nullable
    private MediaCodec mEncoder;

    /** Reads the microphone, processes and encodes. */
    @Nullable
    private Thread mThread;

    /** Whether the thread keeps reading; cleared to stop. */
    private volatile boolean mRunning;

    /** The rate the microphone was opened at. */
    private int mSampleRate;

    /** The channels the microphone was opened with. */
    private int mChannelCount;

    /** Each encoded frame's size, the first {@link #mFrameCount} in use. Reading thread. */
    @NonNull
    private int[] mSizes = new int[256];

    /** How many frames have been encoded. */
    private volatile int mFrameCount;

    /** How many bytes of frames have been written. Reading thread. */
    private long mFrameBytes;

    /**
     * When the first sample was captured, on the elapsed-realtime clock, in nanoseconds, or -1
     * until known.
     */
    private volatile long mStartNs = -1;

    /**
     * When the sound was told to stop, on the elapsed-realtime clock, in nanoseconds, or -1
     * while it runs. The microphone's sound up to then is still read and kept. That is once the
     * recorder has finished the movie, so the sound reaches past the movie's end, and is cut
     * there as it is written.
     */
    private volatile long mStopNs = -1;

    /** The decoder configuration, once the encoder has given it. */
    @Nullable
    private volatile byte[] mDecoderConfig;

    /** How many samples the encoder puts ahead of the sound. */
    private volatile int mPrimingSamples = DEFAULT_PRIMING_SAMPLES;

    /** Whether something went wrong, so the movie keeps no sound rather than broken sound. */
    private volatile boolean mFailed;

    ProAudioRecorder(@NonNull ProAudio settings, @NonNull File frames, @NonNull File video,
            long maxFileSize, @NonNull Runnable onLimitReached) {
        mSettings = settings;
        mProcessors = settings.newChain();
        mFrames = frames;
        mVideo = video;
        mMaxFileSize = maxFileSize;
        mOnLimitReached = onLimitReached;
    }

    /**
     * Opens the microphone and starts reading it, before the recorder starts.
     *
     * @return false, holding nothing, if the microphone or the encoder can't be had
     */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    @MainThread
    boolean start() {
        AudioRecord record = null;
        MediaCodec encoder = null;
        try {
            record = openMicrophone();
            if (record == null) {
                return false;
            }
            if (Build.VERSION.SDK_INT >= 23 && mSettings.hasInput()) {
                choose(record, mSettings.getInput());
            }
            if (Build.VERSION.SDK_INT >= 29 && mSettings.hasDirection()) {
                MicrophoneDirections.choose(record, mSettings.getDirection());
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            encoder.configure(encoderFormat(mSampleRate, mChannelCount), null, null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();
            OutputStream out = new BufferedOutputStream(new FileOutputStream(mFrames));
            record.startRecording();
            mRecord = record;
            mEncoder = encoder;
            mRunning = true;
            AudioRecord reading = record;
            MediaCodec encoding = encoder;
            mThread = new Thread(() -> run(reading, encoding, out), "ProAudioRecorder");
            mThread.start();
            return true;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Unable to record the sound apart from the picture", e);
            if (encoder != null) {
                encoder.release();
            }
            if (record != null) {
                record.release();
            }
            mRecord = null;
            mEncoder = null;
            return false;
        }
    }

    /** The microphone the camera records from, at the best rate and channels it gives. */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    @Nullable
    private AudioRecord openMicrophone() {
        for (int channels = 2; channels >= 1; channels--) {
            int mask = channels == 2 ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
            for (int rate : SAMPLE_RATES) {
                int minimum = AudioRecord.getMinBufferSize(rate, mask,
                        AudioFormat.ENCODING_PCM_16BIT);
                if (minimum <= 0) {
                    continue;
                }
                int size = bufferBytes(minimum, rate, channels);
                // CAMCORDER, as the recorders use: the microphone facing the camera, with
                // camcorder tuning rather than speech processing.
                AudioRecord record = new AudioRecord(MediaRecorder.AudioSource.CAMCORDER, rate,
                        mask, AudioFormat.ENCODING_PCM_16BIT, size);
                if (record.getState() == AudioRecord.STATE_INITIALIZED) {
                    mSampleRate = rate;
                    mChannelCount = channels;
                    return record;
                }
                record.release();
            }
        }
        Log.w(TAG, "The microphone could not be opened");
        return null;
    }

    @RequiresApi(23)
    private static void choose(@NonNull AudioRecord record, @Nullable AudioDeviceInfo input) {
        if (input != null && !record.setPreferredDevice(input)) {
            Log.w(TAG, "The audio input " + input.getProductName() + " was refused");
        }
    }

    /** AAC LC at the microphone's rate and channels. */
    @NonNull
    static MediaFormat encoderFormat(int sampleRate, int channelCount) {
        MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC,
                sampleRate, channelCount);
        format.setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE_PER_CHANNEL * channelCount);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE,
                AacTrack.SAMPLES_PER_FRAME * channelCount * 2 * 4);
        return format;
    }

    /** Reads, processes and encodes until stopped, then finishes the sound. */
    @WorkerThread
    private void run(@NonNull AudioRecord record, @NonNull MediaCodec encoder,
            @NonNull OutputStream out) {
        short[] samples = new short[AacTrack.SAMPLES_PER_FRAME * mChannelCount];
        byte[] bytes = new byte[samples.length * 2];
        ByteBuffer pcm = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long framesRead = 0;
        long lastLimitCheck = Long.MIN_VALUE / 2;
        long tailDeadline = -1;
        try {
            mProcessors.onAudioStarted(mSampleRate, mChannelCount);
            while (true) {
                if (!mRunning) {
                    long now = System.nanoTime() / 1_000_000;
                    if (tailDeadline < 0) {
                        tailDeadline = now + TAIL_TIMEOUT_MILLIS;
                    }
                    if (!isBehindTheStop(framesRead) || now > tailDeadline) {
                        break;
                    }
                }
                int read = record.read(samples, 0, samples.length);
                if (read < 0) {
                    Log.w(TAG, "The microphone failed: " + read);
                    mFailed = true;
                    break;
                }
                read -= read % mChannelCount;
                if (read == 0) {
                    continue;
                }
                if (mStartNs < 0) {
                    mStartNs = firstSampleNs(record, framesRead + read / mChannelCount);
                }
                mProcessors.onProcessAudio(samples, 0, read);
                pcm.clear();
                pcm.asShortBuffer().put(samples, 0, read);
                long timeUs = framesRead * 1_000_000 / mSampleRate;
                queue(encoder, bytes, read * 2, timeUs, false);
                framesRead += read / mChannelCount;
                drain(encoder, info, out, false);
                long now = System.nanoTime() / 1_000_000;
                if (mMaxFileSize > 0 && now - lastLimitCheck >= LIMIT_CHECK_MILLIS) {
                    lastLimitCheck = now;
                    if (mVideo.length() + mFrameBytes + TRACK_BYTES + 4L * mFrameCount
                            >= mMaxFileSize) {
                        Log.w(TAG, "The recording and its sound reached the size limit");
                        mOnLimitReached.run();
                    }
                }
            }
            queue(encoder, bytes, 0, framesRead * 1_000_000 / mSampleRate, true);
            drain(encoder, info, out, true);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "The sound stopped being recorded", e);
            mFailed = true;
        } finally {
            try {
                mProcessors.onAudioStopped();
            } catch (RuntimeException e) {
                Log.w(TAG, "The sound's processors failed to stop", e);
            }
            try {
                out.close();
            } catch (IOException e) {
                mFailed = true;
            }
        }
    }

    /**
     * Whether sound captured before the stop is still to be read: the microphone holds what the
     * thread hadn't read when the recording was told to stop.
     *
     * @param framesRead how many frames have been read so far
     */
    @WorkerThread
    private boolean isBehindTheStop(long framesRead) {
        long startNs = mStartNs;
        long stopNs = mStopNs;
        return startNs >= 0 && stopNs > startNs
                && framesRead * 1_000_000_000L / mSampleRate < stopNs - startNs;
    }

    /**
     * When the first sample read was captured, on the elapsed-realtime clock: from the
     * microphone's own timestamp where it gives one, otherwise counted back from now by the
     * samples read.
     *
     * @param framesRead how many frames have been read so far, the last of which arrived now
     */
    @WorkerThread
    private long firstSampleNs(@NonNull AudioRecord record, long framesRead) {
        long countedNs = elapsedNowNs() - framesRead * 1_000_000_000L / mSampleRate;
        if (Build.VERSION.SDK_INT >= 24) {
            AudioTimestamp timestamp = new AudioTimestamp();
            if (record.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_BOOTTIME)
                    == AudioRecord.SUCCESS && timestamp.nanoTime > 0) {
                long startNs = timestamp.nanoTime
                        - timestamp.framePosition * 1_000_000_000L / mSampleRate;
                // Counting back from now is late by the microphone's latency, but a clock that
                // isn't elapsed realtime would be seconds out.
                Log.d(TAG, "The sound's first sample was captured at " + startNs
                        + " ns by the microphone's timestamp, " + countedNs
                        + " ns counted back from now");
                return startNs;
            }
        }
        return countedNs;
    }

    /** Now, on the elapsed-realtime clock, in nanoseconds; milliseconds only before API 17. */
    @AnyThread
    private static long elapsedNowNs() {
        return Build.VERSION.SDK_INT >= 17 ? SystemClock.elapsedRealtimeNanos()
                : SystemClock.elapsedRealtime() * 1_000_000;
    }

    /**
     * The microphone's buffer, in bytes of 16-bit samples: {@link #BUFFER_SECONDS} of sound, or
     * twice the platform's minimum where that is more.
     */
    @VisibleForTesting
    static int bufferBytes(int minimum, int rate, int channels) {
        return Math.max(minimum * 2, rate * channels * 2 * BUFFER_SECONDS);
    }

    /** Hands the encoder PCM, waiting for room, or the end of the sound. */
    @WorkerThread
    private void queue(@NonNull MediaCodec encoder, @NonNull byte[] bytes, int length,
            long timeUs, boolean end) {
        int offset = 0;
        long deadline = System.nanoTime() / 1_000_000 + STOP_TIMEOUT_MILLIS;
        do {
            int index = encoder.dequeueInputBuffer(CODEC_TIMEOUT_US);
            if (index < 0) {
                if (System.nanoTime() / 1_000_000 > deadline) {
                    throw new IllegalStateException("The encoder took no sound");
                }
                continue;
            }
            ByteBuffer input = inputBuffer(encoder, index);
            input.clear();
            int chunk = Math.min(length - offset, input.remaining());
            input.put(bytes, offset, chunk);
            long chunkTimeUs = timeUs + (long) (offset / 2 / mChannelCount) * 1_000_000
                    / mSampleRate;
            offset += chunk;
            encoder.queueInputBuffer(index, 0, chunk, chunkTimeUs,
                    end && offset >= length ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
            if (end && offset >= length) {
                return;
            }
        } while (offset < length || end);
    }

    /** Writes out what the encoder has finished, to its end when {@code untilEnd}. */
    @WorkerThread
    private void drain(@NonNull MediaCodec encoder, @NonNull MediaCodec.BufferInfo info,
            @NonNull OutputStream out, boolean untilEnd) throws IOException {
        long deadline = System.nanoTime() / 1_000_000 + STOP_TIMEOUT_MILLIS;
        while (true) {
            // Between buffers nothing waits for output, so reading keeps well ahead of the
            // microphone.
            int index = encoder.dequeueOutputBuffer(info, untilEnd ? CODEC_TIMEOUT_US : 0);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!untilEnd || System.nanoTime() / 1_000_000 > deadline) {
                    return;
                }
                continue;
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                onFormat(encoder.getOutputFormat());
                continue;
            }
            if (index < 0) {
                continue;
            }
            ByteBuffer output = outputBuffer(encoder, index);
            boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
            if (config && mDecoderConfig == null && info.size > 0) {
                byte[] csd = new byte[info.size];
                output.position(info.offset);
                output.get(csd);
                mDecoderConfig = csd;
            } else if (!config && info.size > 0) {
                byte[] frame = new byte[info.size];
                output.position(info.offset);
                output.get(frame);
                out.write(frame);
                if (mFrameCount == mSizes.length) {
                    mSizes = Arrays.copyOf(mSizes, mSizes.length * 2);
                }
                mSizes[mFrameCount] = info.size;
                mFrameBytes += info.size;
                mFrameCount++;
            }
            encoder.releaseOutputBuffer(index, false);
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                return;
            }
        }
    }

    /** Takes the decoder configuration and the priming from the encoder's output format. */
    @WorkerThread
    private void onFormat(@NonNull MediaFormat format) {
        ByteBuffer csd = format.getByteBuffer("csd-0");
        if (csd != null && mDecoderConfig == null) {
            byte[] config = new byte[csd.remaining()];
            csd.duplicate().get(config);
            mDecoderConfig = config;
        }
        if (format.containsKey("encoder-delay")) {
            mPrimingSamples = format.getInteger("encoder-delay");
        }
    }

    @SuppressWarnings("deprecation")
    @NonNull
    private static ByteBuffer inputBuffer(@NonNull MediaCodec codec, int index) {
        return Build.VERSION.SDK_INT >= 21 ? codec.getInputBuffer(index)
                : codec.getInputBuffers()[index];
    }

    @SuppressWarnings("deprecation")
    @NonNull
    private static ByteBuffer outputBuffer(@NonNull MediaCodec codec, int index) {
        return Build.VERSION.SDK_INT >= 21 ? codec.getOutputBuffer(index)
                : codec.getOutputBuffers()[index];
    }

    /**
     * Finishes the sound once the recorder has finished the movie: what the microphone captured
     * up to now is still read and encoded, then the encoder is ended. That runs past the movie's
     * last frame by as long as the recorder took to finish, which {@link #writeInto} leaves out.
     */
    @AnyThread
    void stop() {
        mStopNs = elapsedNowNs();
        mRunning = false;
        Thread thread = mThread;
        if (thread != null) {
            try {
                thread.join(STOP_TIMEOUT_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (thread.isAlive()) {
                Log.w(TAG, "The sound took too long to finish");
                mFailed = true;
            }
            mThread = null;
        }
        if (mRecord != null) {
            try {
                mRecord.stop();
            } catch (IllegalStateException e) {
                Log.w(TAG, "The microphone could not be stopped", e);
            }
            mRecord.release();
            mRecord = null;
        }
        if (mEncoder != null && !(thread != null && thread.isAlive())) {
            try {
                mEncoder.stop();
            } catch (IllegalStateException e) {
                Log.w(TAG, "The encoder could not be stopped", e);
            }
            mEncoder.release();
            mEncoder = null;
        }
    }

    /**
     * Writes the sound into the finished movie, lined up with its first frame and cut at its
     * end, and lets the frames go. A sound that failed, or a movie that can't take it, leaves the
     * movie silent.
     *
     * @param firstFrameNs when the movie's first frame was captured, on the elapsed-realtime
     *     clock
     * @return whether the movie now has the sound
     */
    @WorkerThread
    boolean writeInto(long firstFrameNs) {
        try {
            byte[] config = mDecoderConfig;
            long startNs = mStartNs;
            int count = mFrameCount;
            if (mFailed || config == null || startNs < 0 || count == 0) {
                Log.w(TAG, "No sound was recorded for " + mVideo);
                return false;
            }
            AacTrack.Format format = new AacTrack.Format(mSampleRate, mChannelCount,
                    BIT_RATE_PER_CHANNEL * mChannelCount, config);
            long soundStartUs = (startNs - firstFrameNs) / 1000;
            Log.d(TAG, "Writing " + count + " frames of sound into " + mVideo + ", starting "
                    + soundStartUs + " us from its first frame, primed by " + mPrimingSamples
                    + " samples");
            return Mp4Container.addAudio(mVideo, mFrames, Arrays.copyOf(mSizes, count), format,
                    soundStartUs, mPrimingSamples);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Unable to write the sound into " + mVideo, e);
            return false;
        } finally {
            discard();
        }
    }

    /** Lets the encoded frames go, as when the recording failed. */
    @AnyThread
    void discard() {
        if (mFrames.exists() && !mFrames.delete()) {
            Log.w(TAG, "Unable to delete " + mFrames);
        }
    }
}
