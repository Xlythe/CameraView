package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.stream.VoiceEffects;

/**
 * Changes the microphone's voice as it is spoken: its pitch, then a robot, an echo or a phone
 * line, the same effects a video export applies, in the same order. It is the built-in voice as
 * a ready-made {@link AudioProcessor}, on the same seam as the app's own.
 *
 * <p>A recording runs it ahead of the app's processor, the gain, mute, wind reduction and the
 * level meter, and a stream ahead of the app's processor. Each recording and stream starts it
 * afresh, so an echo or a pitch shift never carries from one into the next.</p>
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class RecordingVoice implements AudioProcessor {
    /** The voice, one of {@link CameraView}'s {@code VOICE_} constants. */
    @CameraView.Voice private final int mVoice;
    /** The pitch, as a ratio: 1 as spoken. */
    private final float mPitch;
    /**
     * The effects for the recording or stream now started, the pitch first. Only the thread
     * reading the microphone.
     */
    @NonNull private VoiceEffects.Effect[] mEffects = new VoiceEffects.Effect[0];

    private RecordingVoice(@CameraView.Voice int voice, float pitch) {
        mVoice = voice;
        mPitch = pitch;
    }

    /** A processor for a voice and a pitch, or null for the voice as spoken. */
    @Nullable
    public static RecordingVoice of(@CameraView.Voice int voice, float pitch) {
        return voice == CameraView.VOICE_NONE && pitch == 1f
                ? null : new RecordingVoice(voice, pitch);
    }

    @CameraView.Voice
    public int getVoice() {
        return mVoice;
    }

    public float getPitch() {
        return mPitch;
    }

    @WorkerThread
    @Override
    public void onAudioStarted(int sampleRate, int channelCount) {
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
    public void onProcessAudio(@NonNull short[] samples, int offset, int count) {
        for (VoiceEffects.Effect effect : mEffects) {
            effect.processPcm16(samples, offset, count);
        }
    }
}
