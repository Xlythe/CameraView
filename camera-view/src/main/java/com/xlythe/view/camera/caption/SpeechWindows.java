package com.xlythe.view.camera.caption;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

/**
 * Cuts 16 kHz mono audio into the windows a recording is recognized in, a few seconds each.
 *
 * <p>A window ends at the quietest moment in its last few seconds rather than at a fixed length,
 * because a cut through the middle of a word loses that word from both windows. Each window
 * knows where it starts in the recording, which is what places its captions.</p>
 */
@WorkerThread
final class SpeechWindows {
    /** Samples in a millisecond of 16 kHz audio. */
    private static final int SAMPLES_PER_MS = MonoResampler.OUTPUT_RATE / 1000;

    /** The longest window: long enough to hold a sentence, which helps the recognizer. */
    static final long MAX_WINDOW_MS = 8_000L;

    /** The shortest window cut before the end, so a pause early on doesn't make tiny ones. */
    static final long MIN_WINDOW_MS = 5_000L;

    /** The span over which loudness is measured when looking for a quiet place to cut. */
    static final long FRAME_MS = 20L;

    /** One window of audio, and where it starts in the recording. */
    static final class Window {
        /** 16 kHz mono samples. */
        @NonNull final short[] mSamples;
        /** Where the first sample falls in the recording. */
        final long mStartMs;

        Window(@NonNull short[] samples, long startMs) {
            mSamples = samples;
            mStartMs = startMs;
        }

        /** Where the window ends in the recording. */
        long getEndMs() {
            return mStartMs + mSamples.length / SAMPLES_PER_MS;
        }
    }

    /** Samples added and not yet handed out. Only the first {@link #mCount} are used. */
    @NonNull private short[] mBuffer = new short[(int) (MAX_WINDOW_MS * SAMPLES_PER_MS)];
    /** How many samples {@link #mBuffer} holds. */
    private int mCount;
    /** How many samples have been handed out, which places the next window. */
    private long mTaken;

    /** Adds the next samples of the recording. */
    void add(@NonNull short[] samples) {
        if (mCount + samples.length > mBuffer.length) {
            short[] grown = new short[Math.max(mBuffer.length * 2, mCount + samples.length)];
            System.arraycopy(mBuffer, 0, grown, 0, mCount);
            mBuffer = grown;
        }
        System.arraycopy(samples, 0, mBuffer, mCount, samples.length);
        mCount += samples.length;
    }

    /**
     * The next window, or null if there isn't one yet.
     *
     * @param ended whether the recording has no more audio, in which case whatever is left is
     *     the last window
     */
    @Nullable
    Window take(boolean ended) {
        int max = (int) (MAX_WINDOW_MS * SAMPLES_PER_MS);
        int length;
        if (mCount >= max) {
            length = quietestCut((int) (MIN_WINDOW_MS * SAMPLES_PER_MS), max);
        } else if (ended && mCount > 0) {
            length = mCount;
        } else {
            return null;
        }
        short[] samples = new short[length];
        System.arraycopy(mBuffer, 0, samples, 0, length);
        System.arraycopy(mBuffer, length, mBuffer, 0, mCount - length);
        mCount -= length;
        Window window = new Window(samples, mTaken / SAMPLES_PER_MS);
        mTaken += length;
        return window;
    }

    /**
     * Where to end a window between two lengths: the middle of the quietest frame between them.
     * Ties go to the latest, so silence makes windows as long as they can be.
     */
    private int quietestCut(int from, int to) {
        int frame = (int) (FRAME_MS * SAMPLES_PER_MS);
        int best = to;
        long bestEnergy = Long.MAX_VALUE;
        for (int start = from; start + frame <= to; start += frame) {
            long energy = 0;
            for (int i = start; i < start + frame; i++) {
                energy += (long) mBuffer[i] * mBuffer[i];
            }
            if (energy <= bestEnergy) {
                bestEnergy = energy;
                best = start + frame / 2;
            }
        }
        return best;
    }
}
