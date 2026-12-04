package com.xlythe.view.camera;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.stream.VoiceEffects;

/**
 * Changes a recording's voice as it is spoken: its pitch, then a robot, an echo or a phone line,
 * the same effects a stream sends and a video export applies, in the same order.
 *
 * <p>It is one of the processors a recording's sound goes through on its way from the microphone
 * to the encoder, ahead of the gain, mute, wind reduction and the level meter. Each recording
 * configures it afresh, so an echo or a pitch shift never carries from one recording into the
 * next.</p>
 */
final class RecordingVoice implements PcmProcessor {
    /** The voice, one of {@link VideoStream}'s {@code VOICE_} constants. */
    @VideoStream.Voice private final int mVoice;
    /** The pitch, as a ratio: 1 as spoken. */
    private final float mPitch;
    /**
     * The effects for the recording now configured, the pitch first; written as it is set up and
     * read on the thread reading the microphone.
     */
    @NonNull private volatile VoiceEffects.Effect[] mEffects = new VoiceEffects.Effect[0];

    RecordingVoice(@VideoStream.Voice int voice, float pitch) {
        mVoice = voice;
        mPitch = pitch;
    }

    /** A processor for a voice and a pitch, or null for the voice as spoken. */
    @Nullable
    static RecordingVoice of(@VideoStream.Voice int voice, float pitch) {
        return voice == VideoStream.VOICE_NONE && pitch == 1f
                ? null : new RecordingVoice(voice, pitch);
    }

    @VideoStream.Voice
    int getVoice() {
        return mVoice;
    }

    float getPitch() {
        return mPitch;
    }

    @AnyThread
    @Override
    public void configure(int sampleRate, int channelCount) {
        VoiceEffects.Effect pitched = VoiceEffects.pitch(mPitch);
        VoiceEffects.Effect voiced = VoiceEffects.of(mVoice);
        int count = (pitched == null ? 0 : 1) + (voiced == null ? 0 : 1);
        VoiceEffects.Effect[] effects = new VoiceEffects.Effect[count];
        int at = 0;
        if (pitched != null) {
            pitched.prepare(sampleRate, channelCount);
            effects[at++] = pitched;
        }
        if (voiced != null) {
            voiced.prepare(sampleRate, channelCount);
            effects[at] = voiced;
        }
        mEffects = effects;
    }

    @WorkerThread
    @Override
    public void process(@NonNull short[] samples, int offset, int count) {
        for (VoiceEffects.Effect effect : mEffects) {
            effect.processPcm16(samples, offset, count);
        }
    }
}
