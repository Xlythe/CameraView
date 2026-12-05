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

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.stream.VoiceEffects;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The voice effects a video export applies to the recorded sound, as media3 audio processors:
 * a ring-modulated robot, an echo, and the narrow band of a phone line, each the shared
 * {@link VoiceEffects} a live stream also uses. The pitch shift is media3's own Sonic, in
 * {@link VideoEditor}.
 *
 * <p>Each works on 16-bit or float PCM, sample by sample, in place, so the sound keeps its
 * length and stays in step with the picture. Time and filter state start over at each flush,
 * which is where media3 starts each clip.</p>
 */
@OptIn(markerClass = UnstableApi.class)
final class VideoEditVoices {
    /** The robot's carrier, as {@link VoiceEffects#ROBOT_CARRIER_HZ}. */
    @VisibleForTesting
    static final float ROBOT_CARRIER_HZ = VoiceEffects.ROBOT_CARRIER_HZ;

    /** How long after the sound its echo comes back, as {@link VoiceEffects#ECHO_DELAY_US}. */
    @VisibleForTesting
    static final long ECHO_DELAY_US = VoiceEffects.ECHO_DELAY_US;

    /** How much quieter each echo is, as {@link VoiceEffects#ECHO_FEEDBACK}. */
    @VisibleForTesting
    static final float ECHO_FEEDBACK = VoiceEffects.ECHO_FEEDBACK;

    /** The band a phone line carries, as {@link VoiceEffects} has it. */
    @VisibleForTesting
    static final float PHONE_LOW_HZ = VoiceEffects.PHONE_LOW_HZ;
    @VisibleForTesting
    static final float PHONE_HIGH_HZ = VoiceEffects.PHONE_HIGH_HZ;

    private VideoEditVoices() {}

    /** The processor for a voice, or null for {@link CameraView#VOICE_NONE}. */
    @Nullable
    static AudioProcessor of(@CameraView.Voice int voice) {
        switch (voice) {
            case CameraView.VOICE_ROBOT:
                return new Robot();
            case CameraView.VOICE_ECHO:
                return new Echo();
            case CameraView.VOICE_PHONE:
                return new Phone();
            case CameraView.VOICE_NONE:
            default:
                return null;
        }
    }

    /**
     * A processor that changes each sample in turn through one of the shared
     * {@link VoiceEffects}, given as a float from -1 to 1 whatever the encoding, and clips what
     * it returns to that range.
     */
    abstract static class SampleProcessor extends BaseAudioProcessor {
        /** The effect each sample goes through. */
        @NonNull private final VoiceEffects.Effect mEffect;

        /** The frames, one sample per channel, read since the last flush. */
        private long mFrames;

        SampleProcessor(@NonNull VoiceEffects.Effect effect) {
            mEffect = effect;
        }

        /** Readies the effect for a sample rate and channel count, clearing what it held. */
        final void prepare(int sampleRate, int channelCount) {
            mEffect.prepare(sampleRate, channelCount);
        }

        /** One sample, of a channel, at a frame counted from the last flush. */
        final float process(float sample, int channel, long frame) {
            return mEffect.process(sample, channel, frame);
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

    /** The robot, as {@link VoiceEffects.Robot} makes it. */
    static final class Robot extends SampleProcessor {
        Robot() {
            super(new VoiceEffects.Robot());
        }
    }

    /** The echo, as {@link VoiceEffects.Echo} makes it. */
    static final class Echo extends SampleProcessor {
        Echo() {
            super(new VoiceEffects.Echo());
        }
    }

    /** The phone line, as {@link VoiceEffects.Phone} makes it. */
    static final class Phone extends SampleProcessor {
        Phone() {
            super(new VoiceEffects.Phone());
        }
    }
}
