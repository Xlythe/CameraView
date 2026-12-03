package com.xlythe.view.camera.caption;

import androidx.annotation.NonNull;
import androidx.annotation.WorkerThread;

/**
 * Turns decoded audio of any rate and channel count into 16 kHz mono, a chunk at a time.
 *
 * <p>16 kHz mono 16-bit is what speech recognizers are built for, and the one format every
 * recognizer is documented to take from a file; a recording's 48 kHz stereo is not. Channels
 * are averaged, then each output sample is interpolated between the two input samples around
 * it. When the input is faster, a moving average as wide as the step between output samples
 * runs first, so the sound above 8 kHz that 16 kHz can't hold is smoothed away rather than
 * folded back down into the speech band.</p>
 */
@WorkerThread
final class MonoResampler {
    /** The rate every output sample is at. */
    static final int OUTPUT_RATE = 16_000;

    /** How many channels each input frame holds. */
    private final int mChannels;
    /** How far apart output samples are, in input samples. */
    private final double mStep;
    /** How many input samples the moving average spans. */
    private final int mWidth;
    /** The last {@link #mWidth} downmixed input samples, for the moving average. */
    @NonNull private final float[] mRing;
    /** Where the next downmixed sample goes in {@link #mRing}. */
    private int mRingIndex;
    /** The sum of {@link #mRing}. */
    private float mRingSum;
    /** The last smoothed sample of the previous chunk, which the next chunk interpolates from. */
    private float mPrevious;
    /**
     * Where the next output sample falls, in input samples, counting the previous chunk's last
     * sample as 0 and this chunk's first as 1.
     */
    private double mPosition = 1;

    MonoResampler(int sampleRate, int channels) {
        if (sampleRate <= 0 || channels <= 0) {
            throw new IllegalArgumentException("Can't resample " + channels + " channels at "
                    + sampleRate + " Hz");
        }
        mChannels = channels;
        mStep = (double) sampleRate / OUTPUT_RATE;
        mWidth = Math.max(1, (int) Math.round(mStep));
        mRing = new float[mWidth];
    }

    /**
     * Resamples the next chunk of interleaved 16-bit samples. A trailing partial frame is
     * ignored. The output may be empty when the chunk is shorter than one output sample.
     */
    @NonNull
    short[] process(@NonNull short[] interleaved) {
        int frames = interleaved.length / mChannels;
        float[] smoothed = new float[frames + 1];
        smoothed[0] = mPrevious;
        for (int frame = 0; frame < frames; frame++) {
            float sum = 0;
            for (int channel = 0; channel < mChannels; channel++) {
                sum += interleaved[frame * mChannels + channel];
            }
            float mono = sum / mChannels;
            mRingSum += mono - mRing[mRingIndex];
            mRing[mRingIndex] = mono;
            mRingIndex = (mRingIndex + 1) % mWidth;
            smoothed[frame + 1] = mRingSum / mWidth;
        }

        int count = 0;
        for (double position = mPosition; position <= frames; position += mStep) {
            count++;
        }
        short[] out = new short[count];
        for (int i = 0; i < count; i++) {
            int index = (int) mPosition;
            double fraction = mPosition - index;
            double value = index >= frames ? smoothed[frames]
                    : smoothed[index] * (1 - fraction) + smoothed[index + 1] * fraction;
            out[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE,
                    Math.round(value)));
            mPosition += mStep;
        }
        mPosition -= frames;
        mPrevious = smoothed[frames];
        return out;
    }
}
