package com.xlythe.view.camera.caption;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.WorkerThread;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;

/**
 * Decodes a recording's audio track to 16 kHz mono, a buffer at a time, so a long recording is
 * never held in memory whole.
 *
 * <p>The rate and channel count are read from the decoder's output format rather than the
 * track's, because they can differ: an HE-AAC track declares half the rate it decodes to.</p>
 */
@RequiresApi(24)
@WorkerThread
final class AudioDecoder implements SpeechTranscriber.Audio {
    /** Tag for logging. */
    private static final String TAG = "AudioDecoder";

    /** How long to wait on the codec for one buffer, in microseconds. */
    private static final long CODEC_TIMEOUT_US = 10_000L;

    /** Reads the compressed audio from the recording. */
    @NonNull private final MediaExtractor mExtractor;
    /** Decodes it. */
    @NonNull private final MediaCodec mDecoder;
    /** How long the audio track says it is, or 0 if it doesn't say. */
    private final long mDurationMs;
    /** Converts what the decoder produces, once its output format is known. */
    @Nullable private MonoResampler mResampler;
    /** Whether the decoder's output is floats rather than 16-bit integers. */
    private boolean mFloat;
    /** Whether the extractor has run out and the decoder been told so. */
    private boolean mInputEnded;
    /** Whether the decoder has produced its last buffer. */
    private boolean mOutputEnded;

    private AudioDecoder(@NonNull MediaExtractor extractor, @NonNull MediaCodec decoder,
            long durationMs) {
        mExtractor = extractor;
        mDecoder = decoder;
        mDurationMs = durationMs;
    }

    /** Opens a recording's first audio track, or returns null if it has none to decode. */
    @Nullable
    static AudioDecoder open(@NonNull Context context, @Nullable File file, @Nullable Uri uri) {
        MediaExtractor extractor = new MediaExtractor();
        try {
            if (file != null) {
                extractor.setDataSource(file.getAbsolutePath());
            } else if (uri != null) {
                extractor.setDataSource(context, uri, null);
            }
            for (int track = 0; track < extractor.getTrackCount(); track++) {
                MediaFormat format = extractor.getTrackFormat(track);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime == null || !mime.startsWith("audio/")) {
                    continue;
                }
                extractor.selectTrack(track);
                MediaCodec decoder = MediaCodec.createDecoderByType(mime);
                try {
                    decoder.configure(format, null, null, 0);
                    decoder.start();
                } catch (RuntimeException e) {
                    decoder.release();
                    throw e;
                }
                long durationUs = format.containsKey(MediaFormat.KEY_DURATION)
                        ? format.getLong(MediaFormat.KEY_DURATION) : 0;
                return new AudioDecoder(extractor, decoder, durationUs / 1000);
            }
            Log.d(TAG, "The recording has no audio track");
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Unable to decode the recording's audio", e);
        }
        extractor.release();
        return null;
    }

    @Override
    public long getDurationMs() {
        return mDurationMs;
    }

    /**
     * The next stretch of 16 kHz mono samples, which may be empty, or null once the audio has
     * all been read.
     *
     * @throws IllegalStateException if the decoder fails part way
     */
    @Override
    @Nullable
    public short[] read() {
        if (mOutputEnded) {
            return null;
        }
        feed();
        return drain();
    }

    /** Hands the decoder the next compressed sample, if it has room. */
    private void feed() {
        if (mInputEnded) {
            return;
        }
        int index = mDecoder.dequeueInputBuffer(CODEC_TIMEOUT_US);
        if (index < 0) {
            return;
        }
        ByteBuffer input = mDecoder.getInputBuffer(index);
        int size = input == null ? -1 : mExtractor.readSampleData(input, 0);
        if (size < 0) {
            mDecoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            mInputEnded = true;
            return;
        }
        mDecoder.queueInputBuffer(index, 0, size, mExtractor.getSampleTime(), 0);
        mExtractor.advance();
    }

    /** Takes one buffer the decoder has ready, converted, or an empty array if none is. */
    @NonNull
    private short[] drain() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int index = mDecoder.dequeueOutputBuffer(info, CODEC_TIMEOUT_US);
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            configure(mDecoder.getOutputFormat());
            return new short[0];
        }
        if (index < 0) {
            return new short[0];
        }
        short[] samples = new short[0];
        ByteBuffer output = mDecoder.getOutputBuffer(index);
        if (output != null && info.size > 0) {
            if (mResampler == null) {
                configure(mDecoder.getOutputFormat());
            }
            output.position(info.offset);
            output.limit(info.offset + info.size);
            samples = mResampler.process(toShorts(output.slice().order(ByteOrder.nativeOrder())));
        }
        mDecoder.releaseOutputBuffer(index, false);
        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
            mOutputEnded = true;
        }
        return samples;
    }

    /** Reads the decoder's output format, which says how to convert what it produces. */
    private void configure(@NonNull MediaFormat format) {
        mFloat = format.containsKey(MediaFormat.KEY_PCM_ENCODING)
                && format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        == AudioFormat.ENCODING_PCM_FLOAT;
        mResampler = new MonoResampler(format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
    }

    /** The decoder's samples as 16-bit integers, whichever it produced. */
    @NonNull
    private short[] toShorts(@NonNull ByteBuffer pcm) {
        if (mFloat) {
            FloatBuffer floats = pcm.asFloatBuffer();
            short[] shorts = new short[floats.remaining()];
            for (int i = 0; i < shorts.length; i++) {
                float sample = Math.max(-1f, Math.min(1f, floats.get(i)));
                shorts[i] = (short) Math.round(sample * Short.MAX_VALUE);
            }
            return shorts;
        }
        ShortBuffer buffer = pcm.asShortBuffer();
        short[] shorts = new short[buffer.remaining()];
        buffer.get(shorts);
        return shorts;
    }

    @Override
    public void close() {
        try {
            mDecoder.stop();
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to stop the audio decoder", e);
        }
        mDecoder.release();
        mExtractor.release();
    }
}
