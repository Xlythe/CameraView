package com.xlythe.view.camera.stream;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.VideoStream;

/**
 * The voice effects, sample by sample: a ring-modulated robot, an echo, the narrow band of a
 * phone line, and a change of pitch. A stream and a recording apply them to the microphone live,
 * and a video export applies the first three to the recorded sound, so a voice sounds the same
 * every way.
 *
 * <p>Each works on samples from -1 to 1, in place, so the sound keeps its length and stays in
 * step with the picture. Time and filter state start over at each {@link Effect#prepare}.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class VoiceEffects {
    /** The robot's carrier, low enough to sound like a buzz in the voice rather than a tone. */
    public static final float ROBOT_CARRIER_HZ = 50f;

    /** How long after the sound its echo comes back, in microseconds. */
    public static final long ECHO_DELAY_US = 250_000;

    /** How loud each echo is against the sound before it: each repeat is this much quieter. */
    public static final float ECHO_FEEDBACK = 0.45f;

    /** The lowest frequency a phone line carries. */
    public static final float PHONE_LOW_HZ = 300f;

    /** The highest frequency a phone line carries. */
    public static final float PHONE_HIGH_HZ = 3400f;

    /**
     * How far a pitch shift's read point drifts from the sound coming in before it jumps back
     * by as much, in microseconds. Longer is smoother and adds delay; this is two to three
     * periods of a low voice.
     */
    public static final long PITCH_WINDOW_US = 30_000;

    /** How long a pitch shift's jump fades from the old read point to the new, in microseconds. */
    public static final long PITCH_CROSSFADE_US = 8_000;

    /**
     * How far either way a pitch shift's jump may land from a whole window, in microseconds, to
     * meet the sound in step: more than half the period of the lowest voice it meets.
     */
    public static final long PITCH_SEARCH_US = 6_000;

    private VoiceEffects() {}

    /**
     * The effect for a pitch, from {@link VideoStream#MIN_PITCH} to {@link VideoStream#MAX_PITCH},
     * or null for 1, which leaves the voice as it is.
     */
    @Nullable
    public static Effect pitch(float pitch) {
        if (!(pitch >= VideoStream.MIN_PITCH && pitch <= VideoStream.MAX_PITCH)) {
            throw new IllegalArgumentException("Pitch must be " + VideoStream.MIN_PITCH + " to "
                    + VideoStream.MAX_PITCH + ", not " + pitch);
        }
        return pitch == 1f ? null : new Pitch(pitch);
    }

    /** The effect for a voice, or null for {@link VideoStream#VOICE_NONE} or one unknown. */
    @Nullable
    public static Effect of(@VideoStream.Voice int voice) {
        switch (voice) {
            case VideoStream.VOICE_ROBOT:
                return new Robot();
            case VideoStream.VOICE_ECHO:
                return new Echo();
            case VideoStream.VOICE_PHONE:
                return new Phone();
            case VideoStream.VOICE_NONE:
            default:
                return null;
        }
    }

    /** An effect that changes each sample in turn. */
    public abstract static class Effect {
        /** How many channels the 16-bit PCM it was prepared for interleaves. */
        private int mChannels = 1;

        /** The frames, one sample per channel, of 16-bit PCM changed since it was prepared. */
        private long mFrames;

        /**
         * Readies the effect for a sample rate and channel count, clearing what it held. Called
         * before the first sample, from whichever thread sets the sound up.
         */
        @AnyThread
        public final void prepare(int sampleRate, int channelCount) {
            mChannels = Math.max(1, channelCount);
            mFrames = 0;
            onPrepare(sampleRate, mChannels);
        }

        /** Readies the effect, as {@link #prepare} says. */
        abstract void onPrepare(int sampleRate, int channelCount);

        /** One sample, from -1 to 1, of a channel, at a frame counted from the preparing. */
        @WorkerThread
        public abstract float process(float sample, int channel, long frame);

        /**
         * Changes 16-bit little-endian PCM in place, the channels interleaved as prepared,
         * carrying on in time from the last call. Whole frames only: a length that ends partway
         * through one leaves that frame's bytes as they are.
         */
        @WorkerThread
        public final void processPcm16(@NonNull byte[] buffer, int offset, int length) {
            int frames = length / (2 * mChannels);
            int at = offset;
            for (int frame = 0; frame < frames; frame++) {
                for (int channel = 0; channel < mChannels; channel++) {
                    short value = (short) ((buffer[at] & 0xFF) | (buffer[at + 1] << 8));
                    float processed = Math.max(-1f, Math.min(1f,
                            process(value / 32768f, channel, mFrames + frame)));
                    int out = Math.max(Short.MIN_VALUE,
                            Math.min(Short.MAX_VALUE, Math.round(processed * 32768f)));
                    buffer[at] = (byte) out;
                    buffer[at + 1] = (byte) (out >> 8);
                    at += 2;
                }
            }
            mFrames += frames;
        }

        /**
         * Changes 16-bit samples in place, the channels interleaved as prepared, carrying on in
         * time from the last call, as {@link #processPcm16(byte[], int, int)} does for bytes.
         * Whole frames only: a count that ends partway through one leaves that frame as it is.
         */
        @WorkerThread
        public final void processPcm16(@NonNull short[] samples, int offset, int count) {
            int frames = count / mChannels;
            int at = offset;
            for (int frame = 0; frame < frames; frame++) {
                for (int channel = 0; channel < mChannels; channel++) {
                    float processed = Math.max(-1f, Math.min(1f,
                            process(samples[at] / 32768f, channel, mFrames + frame)));
                    samples[at] = (short) Math.max(Short.MIN_VALUE,
                            Math.min(Short.MAX_VALUE, Math.round(processed * 32768f)));
                    at++;
                }
            }
            mFrames += frames;
        }
    }

    /**
     * A ring modulator: the voice multiplied by a low sine wave, which moves each of its
     * frequencies up and down by the carrier's and leaves none where it was, the metallic voice
     * of a robot.
     */
    public static final class Robot extends Effect {
        /** How far the carrier turns per frame, in radians. */
        private double mStep;

        @Override
        void onPrepare(int sampleRate, int channelCount) {
            mStep = 2 * Math.PI * ROBOT_CARRIER_HZ / sampleRate;
        }

        @Override
        public float process(float sample, int channel, long frame) {
            return (float) (sample * Math.sin(mStep * frame));
        }
    }

    /**
     * An echo: the sound comes back after a delay, and that comes back again, each repeat
     * quieter by the feedback, until it dies away. The output is as long as the input, so an
     * echo still sounding at the end of a clip is cut off there.
     */
    public static final class Echo extends Effect {
        /** The output delayed, a ring of frames for each channel. */
        private float[] mDelayed = new float[0];
        /** How many frames the delay is. */
        private int mDelayFrames = 1;
        /** How many channels the ring interleaves. */
        private int mChannels = 1;

        @Override
        void onPrepare(int sampleRate, int channelCount) {
            mDelayFrames = (int) Math.max(1, ECHO_DELAY_US * sampleRate / 1_000_000L);
            mChannels = channelCount;
            mDelayed = new float[mDelayFrames * channelCount];
        }

        @Override
        public float process(float sample, int channel, long frame) {
            int index = (int) (frame % mDelayFrames) * mChannels + channel;
            float output = sample + ECHO_FEEDBACK * mDelayed[index];
            mDelayed[index] = output;
            return output;
        }
    }

    /**
     * A phone line: only the band a call carries, between two fourth-order filters, a high
     * pass and a low pass, each two Butterworth sections in a row.
     */
    public static final class Phone extends Effect {
        /** The four sections, each with its own state for every channel. */
        private Biquad[][] mSections = new Biquad[0][];

        @Override
        void onPrepare(int sampleRate, int channelCount) {
            // A low pass above what the rate can carry would do nothing but ring.
            float high = Math.min(PHONE_HIGH_HZ, sampleRate * 0.45f);
            mSections = new Biquad[channelCount][];
            for (int channel = 0; channel < channelCount; channel++) {
                mSections[channel] = new Biquad[] {
                        Biquad.highPass(PHONE_LOW_HZ, sampleRate),
                        Biquad.highPass(PHONE_LOW_HZ, sampleRate),
                        Biquad.lowPass(high, sampleRate),
                        Biquad.lowPass(high, sampleRate)};
            }
        }

        @Override
        public float process(float sample, int channel, long frame) {
            float value = sample;
            for (Biquad section : mSections[channel]) {
                value = section.process(value);
            }
            return value;
        }
    }

    /**
     * A change of pitch that keeps the sound's length and pace, live, with a short fixed delay.
     *
     * <p>The sound goes into a short history, and is read back out at the pitch's speed: twice
     * as fast is an octave up. Read that way, the read point drifts away from the sound coming
     * in, so each time it drifts a {@link #PITCH_WINDOW_US window} it jumps back by about as
     * much, fading from where it was to where it lands. The jump is moved a little either way
     * ({@link #PITCH_SEARCH_US}) to where the sound it lands on best matches the sound it
     * leaves, so a voice's cycles meet in step and the fade neither cancels nor doubles them.
     * That is what keeps a voice clean where a fixed jump would warble.</p>
     *
     * <p>Unlike a whole-file shift such as media3's Sonic, it never needs sound that hasn't been
     * spoken yet, so it adds a short delay of its own whatever the read size. Raised, the sound
     * is filtered first so nothing above the new top of the band folds back down into it.</p>
     */
    public static final class Pitch extends Effect {
        /** How fast the sound is read back: the pitch, as a ratio. */
        private final float mPitch;

        /** The sound as it came in, a ring of frames for each channel. */
        private float[][] mHistory = new float[0][];
        /** One less than the ring's length, a power of two, to wrap a frame into it. */
        private int mMask;
        /** For a pitch above 1, each channel's low pass ahead of the history; else null. */
        @Nullable private Biquad[][] mAntiAlias;
        /** How many channels the history keeps. */
        private int mChannels = 1;

        /** How far each jump goes, in frames. */
        private int mWindow;
        /** How long each jump fades, in frames. */
        private int mCrossfade;
        /** How far either way a jump's landing is searched, in frames. */
        private int mSearch;
        /** How many frames of history the read point covers during a fade. */
        private int mSpan;
        /** Every how many frames a landing is compared, to keep the search cheap at high rates. */
        private int mStep;
        /** Raised, the least the read point trails the sound before it jumps back, in frames. */
        private int mMinDelay;
        /** Lowered, the most the read point trails the sound before it jumps on, in frames. */
        private int mMaxDelay;

        /** Where the sound is read, in frames since the preparing, with a fraction between. */
        private double mRead;
        /** Where a jump lands, read alongside {@link #mRead} while the fade lasts. */
        private double mLanding;
        /** Whether a jump is fading from {@link #mRead} to {@link #mLanding}. */
        private boolean mFading;
        /** How many frames of the fade have been read. */
        private int mFade;

        Pitch(float pitch) {
            mPitch = pitch;
        }

        /** The ratio this reads the sound back at. */
        public float getPitch() {
            return mPitch;
        }

        @Override
        void onPrepare(int sampleRate, int channelCount) {
            mChannels = channelCount;
            mWindow = frames(PITCH_WINDOW_US, sampleRate);
            mCrossfade = frames(PITCH_CROSSFADE_US, sampleRate);
            mSearch = frames(PITCH_SEARCH_US, sampleRate);
            mSpan = (int) Math.ceil(mCrossfade * mPitch);
            mStep = Math.max(1, sampleRate / 16000);
            // Raised, the read point has to stay behind the sound by what a fade reads, so the
            // fade's landing can be compared before it is heard. Lowered, it jumps on by a window
            // and may land a search short of that, still a fade's reading behind the sound.
            mMinDelay = mSpan + 4;
            mMaxDelay = mWindow + mSearch + mSpan + 4;
            int longest = Math.max(mMinDelay + mWindow + mSearch, mMaxDelay + mCrossfade) + 16;
            int length = Integer.highestOneBit(longest) << 1;
            mMask = length - 1;
            mHistory = new float[channelCount][length];
            if (mPitch > 1f) {
                // Read faster, a frequency comes out higher by the pitch, so whatever would land
                // above the band's top is filtered out first, with a margin for the filter's roll.
                float cutoff = 0.45f * sampleRate / mPitch;
                mAntiAlias = new Biquad[channelCount][];
                for (int channel = 0; channel < channelCount; channel++) {
                    mAntiAlias[channel] = new Biquad[] {
                            Biquad.lowPass(cutoff, sampleRate),
                            Biquad.lowPass(cutoff, sampleRate)};
                }
            } else {
                mAntiAlias = null;
            }
            // The read point starts as far from its jump as it can, behind silence.
            mRead = mPitch > 1f ? -(mMinDelay + mWindow) : -(mMaxDelay - mWindow);
            mFading = false;
            mFade = 0;
        }

        @Override
        public float process(float sample, int channel, long frame) {
            float input = sample;
            if (mAntiAlias != null) {
                for (Biquad section : mAntiAlias[channel]) {
                    input = section.process(input);
                }
            }
            float[] history = mHistory[channel];
            history[(int) (frame & mMask)] = input;
            if (channel == 0 && !mFading) {
                jumpIfDrifted(frame);
            }
            double output = read(history, mRead);
            if (mFading) {
                double gain = 0.5 - 0.5 * Math.cos(Math.PI * (mFade + 0.5) / mCrossfade);
                output = (1 - gain) * output + gain * read(history, mLanding);
            }
            if (channel == mChannels - 1) {
                advance();
            }
            return (float) output;
        }

        /** Starts a jump once the read point has drifted a window from the sound coming in. */
        private void jumpIfDrifted(long frame) {
            double delay = frame - mRead;
            if (mPitch > 1f && delay < mMinDelay) {
                startFade(mRead - mWindow, frame);
            } else if (mPitch < 1f && delay > mMaxDelay) {
                startFade(mRead + mWindow, frame);
            }
        }

        /**
         * Fades to near a landing, moved to where the sound after it best matches the sound
         * after the read point, by normalised correlation on the first channel. The two are
         * read at the same speed, so the history matched sample for sample is what they read.
         */
        private void startFade(double landing, long frame) {
            float[] history = mHistory[0];
            long from = (long) Math.floor(mRead);
            long to = (long) Math.floor(landing);
            double energy = 0;
            for (int i = 0; i < mSpan; i += mStep) {
                float value = history[(int) ((from + i) & mMask)];
                energy += value * value;
            }
            int best = 0;
            if (energy > 1e-9) {
                double bestScore = Double.NEGATIVE_INFINITY;
                for (int shift = -mSearch; shift <= mSearch; shift++) {
                    long start = to + shift;
                    if (start + mSpan + 2 > frame) {
                        continue;
                    }
                    double dot = 0;
                    double power = 0;
                    for (int i = 0; i < mSpan; i += mStep) {
                        float candidate = history[(int) ((start + i) & mMask)];
                        dot += candidate * history[(int) ((from + i) & mMask)];
                        power += candidate * candidate;
                    }
                    double score = dot / Math.sqrt(power + 1e-12);
                    if (score > bestScore) {
                        bestScore = score;
                        best = shift;
                    }
                }
            }
            mLanding = landing + best;
            mFading = true;
            mFade = 0;
        }

        /** Moves the read points on by a frame of the pitch's speed, ending a fade that's done. */
        private void advance() {
            mRead += mPitch;
            if (mFading) {
                mLanding += mPitch;
                if (++mFade >= mCrossfade) {
                    mRead = mLanding;
                    mFading = false;
                }
            }
        }

        /** The sound between frames, by a Catmull-Rom curve through the four around it. */
        private double read(float[] history, double position) {
            long index = (long) Math.floor(position);
            double t = position - index;
            float p0 = history[(int) ((index - 1) & mMask)];
            float p1 = history[(int) (index & mMask)];
            float p2 = history[(int) ((index + 1) & mMask)];
            float p3 = history[(int) ((index + 2) & mMask)];
            return p1 + 0.5 * t * (p2 - p0 + t * (2 * p0 - 5 * p1 + 4 * p2 - p3
                    + t * (3 * (p1 - p2) + p3 - p0)));
        }

        /** A span in microseconds, in whole frames at a rate, never none. */
        private static int frames(long micros, int sampleRate) {
            return (int) Math.max(1, micros * sampleRate / 1_000_000L);
        }
    }

    /** A second-order filter section, from the Audio EQ Cookbook, with a Butterworth Q. */
    static final class Biquad {
        /** The Q of a Butterworth section, which is flat in its pass band. */
        private static final double BUTTERWORTH_Q = Math.sqrt(0.5);

        /** The coefficients, normalized so the output's own is 1. */
        private final double mB0;
        private final double mB1;
        private final double mB2;
        private final double mA1;
        private final double mA2;
        /** The last two inputs and outputs. */
        private double mX1;
        private double mX2;
        private double mY1;
        private double mY2;

        private Biquad(double b0, double b1, double b2, double a0, double a1, double a2) {
            mB0 = b0 / a0;
            mB1 = b1 / a0;
            mB2 = b2 / a0;
            mA1 = a1 / a0;
            mA2 = a2 / a0;
        }

        static Biquad lowPass(float cutoffHz, int sampleRate) {
            double w = 2 * Math.PI * cutoffHz / sampleRate;
            double alpha = Math.sin(w) / (2 * BUTTERWORTH_Q);
            double cos = Math.cos(w);
            return new Biquad((1 - cos) / 2, 1 - cos, (1 - cos) / 2,
                    1 + alpha, -2 * cos, 1 - alpha);
        }

        static Biquad highPass(float cutoffHz, int sampleRate) {
            double w = 2 * Math.PI * cutoffHz / sampleRate;
            double alpha = Math.sin(w) / (2 * BUTTERWORTH_Q);
            double cos = Math.cos(w);
            return new Biquad((1 + cos) / 2, -(1 + cos), (1 + cos) / 2,
                    1 + alpha, -2 * cos, 1 - alpha);
        }

        float process(float input) {
            double output = mB0 * input + mB1 * mX1 + mB2 * mX2 - mA1 * mY1 - mA2 * mY2;
            mX2 = mX1;
            mX1 = input;
            mY2 = mY1;
            mY1 = output;
            return (float) output;
        }
    }
}
