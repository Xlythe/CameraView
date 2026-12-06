package com.xlythe.view.camera.edit;

import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.annotation.WorkerThread;
import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;
import androidx.media3.common.util.UnstableApi;

import com.xlythe.view.camera.AppAudioProcessor;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Runs the app's {@link com.xlythe.view.camera.AudioProcessor} on an export's sound, as a media3
 * audio processor on the whole composition: once the clips are joined, each with its voice and
 * pitch, and any music is mixed in, so it hears the export's sound as one, as a recording's
 * processor hears the microphone.
 *
 * <p>It is started before the first buffer after a flush, which is where media3 starts the sound,
 * and stopped at the end of the sound, the next flush or a reset, whichever comes first. Float PCM
 * is handed over as 16-bit samples, as the processor takes them, and turned back.</p>
 */
@OptIn(markerClass = UnstableApi.class)
final class VideoEditAudioProcessor extends BaseAudioProcessor {
    /** The app's processor, held by this export alone while it runs. */
    @NonNull private final AppAudioProcessor mProcessor;

    /** The samples handed to the processor, reused. */
    @NonNull private short[] mSamples = new short[0];

    /** Whether the processor has been started and not yet stopped. */
    private boolean mStarted;

    VideoEditAudioProcessor(@NonNull com.xlythe.view.camera.AudioProcessor processor) {
        mProcessor = new AppAudioProcessor(processor);
    }

    /** The app's processor this runs. */
    @NonNull
    com.xlythe.view.camera.AudioProcessor getProcessor() {
        return mProcessor.getProcessor();
    }

    @NonNull
    @Override
    protected AudioFormat onConfigure(@NonNull AudioFormat inputAudioFormat)
            throws AudioProcessor.UnhandledAudioFormatException {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT
                && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) {
            throw new AudioProcessor.UnhandledAudioFormatException(inputAudioFormat);
        }
        return inputAudioFormat;
    }

    @WorkerThread
    @Override
    public void queueInput(@NonNull ByteBuffer input) {
        int channels = inputAudioFormat.channelCount;
        boolean floats = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT;
        int bytesPerSample = floats ? 4 : 2;
        int count = input.remaining() / (bytesPerSample * channels) * channels;
        if (mSamples.length < count) {
            mSamples = new short[count];
        }
        input.order(ByteOrder.nativeOrder());
        for (int i = 0; i < count; i++) {
            mSamples[i] = floats ? toShort(input.getFloat()) : input.getShort();
        }
        if (!mStarted) {
            start();
        }
        mProcessor.onProcessAudio(mSamples, 0, count);
        ByteBuffer output = replaceOutputBuffer(count * bytesPerSample)
                .order(ByteOrder.nativeOrder());
        for (int i = 0; i < count; i++) {
            if (floats) {
                output.putFloat(mSamples[i] / 32768f);
            } else {
                output.putShort(mSamples[i]);
            }
        }
        output.flip();
    }

    /** A float sample, from -1 to 1, as a 16-bit one, clipped to its range. */
    private static short toShort(float sample) {
        return (short) Math.max(Short.MIN_VALUE,
                Math.min(Short.MAX_VALUE, Math.round(sample * 32768f)));
    }

    @Override
    protected void onFlush(@NonNull StreamMetadata streamMetadata) {
        // The sound starts over from here, so the next buffer starts the processor afresh.
        stop();
    }

    @Override
    protected void onQueueEndOfStream() {
        stop();
    }

    @Override
    protected void onReset() {
        stop();
    }

    /** Starts the processor for the sound configured. */
    private void start() {
        mProcessor.onAudioStarted(inputAudioFormat.sampleRate, inputAudioFormat.channelCount);
        mStarted = true;
    }

    /** Stops the processor, if it started. */
    private void stop() {
        if (mStarted) {
            mStarted = false;
            mProcessor.onAudioStopped();
        }
    }
}
