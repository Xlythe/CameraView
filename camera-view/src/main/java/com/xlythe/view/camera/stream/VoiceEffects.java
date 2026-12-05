package com.xlythe.view.camera.stream;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.VideoStream;

/**
 * The voice effects, sample by sample: a ring-modulated robot, an echo, and the narrow band of
 * a phone line. A stream applies them to the microphone live, and a video export to the recorded
 * sound, so a voice sounds the same either way.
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

    private VoiceEffects() {}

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

        /** Readies the effect for a sample rate and channel count, clearing what it held. */
        @WorkerThread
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
