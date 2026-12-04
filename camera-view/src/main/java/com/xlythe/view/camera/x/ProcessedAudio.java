package com.xlythe.view.camera.x;

import static android.media.AudioFormat.ENCODING_PCM_16BIT;

import androidx.annotation.NonNull;
import androidx.annotation.WorkerThread;
import androidx.camera.video.AudioProcessor;

import com.xlythe.view.camera.PcmProcessor;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;

/**
 * Runs a recording's processors in CameraX's own sound path, between its microphone and its
 * encoder: gain, mute, wind reduction and the level meter, on the 16-bit PCM CameraX reads.
 */
final class ProcessedAudio implements AudioProcessor {
    /** The processors, which change the samples in place. */
    @NonNull
    private final PcmProcessor mProcessor;

    /** The processed samples handed back, reused while big enough. */
    @NonNull
    private ByteBuffer mProcessed = EMPTY_BUFFER;

    /** The samples as shorts, for the processors, reused while big enough. */
    @NonNull
    private short[] mSamples = new short[0];

    /** What {@link #getOutput} hands back next. */
    @NonNull
    private ByteBuffer mOutput = EMPTY_BUFFER;

    ProcessedAudio(@NonNull PcmProcessor processor) {
        mProcessor = processor;
    }

    @NonNull
    @Override
    @WorkerThread
    public AudioFormat configure(
            @NonNull AudioFormat inputAudioFormat)
            throws UnsupportedAudioFormatException {
        if (inputAudioFormat.getEncoding() != ENCODING_PCM_16BIT) {
            throw new UnsupportedAudioFormatException(inputAudioFormat);
        }
        mProcessor.configure(inputAudioFormat.getSampleRate(),
                inputAudioFormat.getChannelCount());
        return inputAudioFormat;
    }

    @Override
    @WorkerThread
    public void queueInput(@NonNull ByteBuffer inputBuffer) {
        int bytes = inputBuffer.remaining();
        if (bytes <= 0) {
            mOutput = EMPTY_BUFFER;
            return;
        }
        int count = bytes / 2;
        if (mSamples.length < count) {
            mSamples = new short[count];
        }
        ByteOrder order = inputBuffer.order();
        ShortBuffer in = inputBuffer.duplicate().order(order).asShortBuffer();
        in.get(mSamples, 0, count);
        inputBuffer.position(inputBuffer.limit());
        mProcessor.process(mSamples, 0, count);
        if (mProcessed.capacity() < count * 2) {
            mProcessed = ByteBuffer.allocateDirect(count * 2);
        }
        mProcessed.clear();
        mProcessed.order(order);
        mProcessed.asShortBuffer().put(mSamples, 0, count);
        mProcessed.limit(count * 2);
        mOutput = mProcessed;
    }

    @NonNull
    @Override
    @WorkerThread
    public ByteBuffer getOutput() {
        ByteBuffer output = mOutput;
        mOutput = EMPTY_BUFFER;
        return output;
    }

    @Override
    @WorkerThread
    public void flush() {
        mOutput = EMPTY_BUFFER;
    }

    @Override
    @WorkerThread
    public void reset() {
        mOutput = EMPTY_BUFFER;
    }
}
