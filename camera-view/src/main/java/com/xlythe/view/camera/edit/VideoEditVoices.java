package com.xlythe.view.camera.edit;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;
import androidx.media3.common.util.UnstableApi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The voice effects a video export applies to the recorded sound, as media3 audio processors:
 * a ring-modulated robot, an echo, and the narrow band of a phone line. The pitch shift is
 * media3's own Sonic, in {@link VideoEditor}.
 *
 * <p>Each works on 16-bit or float PCM, sample by sample, in place, so the sound keeps its
 * length and stays in step with the picture. Time and filter state start over at each flush,
 * which is where media3 starts each clip.</p>
 */
@OptIn(markerClass = UnstableApi.class)
final class VideoEditVoices {
    /** The robot's carrier, low enough to sound like a buzz in the voice rather than a tone. */
    @VisibleForTesting
    static final float ROBOT_CARRIER_HZ = 50f;

    /** How long after the sound its echo comes back. */
    @VisibleForTesting
    static final long ECHO_DELAY_US = 250_000;

    /** How loud each echo is against the sound before it: each repeat is this much quieter. */
    @VisibleForTesting
    static final float ECHO_FEEDBACK = 0.45f;

    /** The band a phone line carries, from its lowest to its highest frequency. */
    @VisibleForTesting
    static final float PHONE_LOW_HZ = 300f;
    @VisibleForTesting
    static final float PHONE_HIGH_HZ = 3400f;

    private VideoEditVoices() {}

    /** The processor for a voice, or null for {@link VideoEdits#VOICE_NONE}. */
    @Nullable
    static AudioProcessor of(@VideoEdits.Voice int voice) {
        switch (voice) {
            case VideoEdits.VOICE_ROBOT:
                return new Robot();
            case VideoEdits.VOICE_ECHO:
                return new Echo();
            case VideoEdits.VOICE_PHONE:
                return new Phone();
            case VideoEdits.VOICE_NONE:
            default:
                return null;
        }
    }

    /**
     * A processor that changes each sample in turn, given as a float from -1 to 1 whatever the
     * encoding, and clips what it returns to that range.
     */
    abstract static class SampleProcessor extends BaseAudioProcessor {
        /** The frames, one sample per channel, read since the last flush. */
        private long mFrames;

        /** Readies the effect for a sample rate and channel count, clearing what it held. */
        abstract void prepare(int sampleRate, int channelCount);

        /** One sample, of a channel, at a frame counted from the last flush. */
        abstract float process(float sample, int channel, long frame);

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
            int frameBytes = (floats ? 4 : 2) * channels;
            int frames = input.remaining() / frameBytes;
            ByteBuffer output = replaceOutputBuffer(frames * frameBytes)
                    .order(ByteOrder.nativeOrder());
            input.order(ByteOrder.nativeOrder());
            for (int frame = 0; frame < frames; frame++) {
                for (int channel = 0; channel < channels; channel++) {
                    float sample = floats ? input.getFloat() : input.getShort() / 32768f;
                    float processed = Math.max(-1f, Math.min(1f,
                            process(sample, channel, mFrames + frame)));
                    if (floats) {
                        output.putFloat(processed);
                    } else {
                        output.putShort((short) Math.max(Short.MIN_VALUE,
                                Math.min(Short.MAX_VALUE, Math.round(processed * 32768f))));
                    }
                }
            }
            mFrames += frames;
            output.flip();
        }

        @Override
        protected void onFlush(@NonNull StreamMetadata streamMetadata) {
            mFrames = 0;
            if (!inputAudioFormat.equals(AudioFormat.NOT_SET)) {
                prepare(inputAudioFormat.sampleRate, inputAudioFormat.channelCount);
            }
        }

        @Override
        protected void onReset() {
            mFrames = 0;
        }
    }


    /**
     * A ring modulator: the voice multiplied by a low sine wave, which moves each of its
     * frequencies up and down by the carrier's and leaves none where it was, the metallic voice
     * of a robot.
     */
    static final class Robot extends SampleProcessor {
        /** How far the carrier turns per frame, in radians. */
        private double mStep;

        @Override
        void prepare(int sampleRate, int channelCount) {
            mStep = 2 * Math.PI * ROBOT_CARRIER_HZ / sampleRate;
        }

        @Override
        float process(float sample, int channel, long frame) {
            return (float) (sample * Math.sin(mStep * frame));
        }
    }

    /**
     * An echo: the sound comes back after a delay, and that comes back again, each repeat
     * quieter by the feedback, until it dies away. The output is as long as the input, so an
     * echo still sounding at the end of a clip is cut off there.
     */
    static final class Echo extends SampleProcessor {
        /** The output delayed, a ring of frames for each channel. */
        private float[] mDelayed = new float[0];
        /** How many frames the delay is. */
        private int mDelayFrames;
        /** How many channels the ring interleaves. */
        private int mChannels;

        @Override
        void prepare(int sampleRate, int channelCount) {
            mDelayFrames = (int) Math.max(1, ECHO_DELAY_US * sampleRate / C.MICROS_PER_SECOND);
            mChannels = channelCount;
            mDelayed = new float[mDelayFrames * channelCount];
        }

        @Override
        float process(float sample, int channel, long frame) {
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
    static final class Phone extends SampleProcessor {
        /** The four sections, each with its own state for every channel. */
        private Biquad[][] mSections = new Biquad[0][];

        @Override
        void prepare(int sampleRate, int channelCount) {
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
        float process(float sample, int channel, long frame) {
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
