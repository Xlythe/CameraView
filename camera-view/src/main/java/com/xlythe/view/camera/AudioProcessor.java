package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.WorkerThread;

/**
 * Changes the sound from the camera's microphone on its way to recordings and streams, as a
 * {@link com.xlythe.view.camera.gl.FrameRenderer} changes its pictures: a reverb, a noise gate, a
 * karaoke mix or a voice changer of the app's own. Set one with
 * {@link CameraView#setAudioProcessor}, and on an export with
 * {@link com.xlythe.view.camera.edit.VideoEdits.Builder#setAudioProcessor}.
 *
 * <p>The sound is 16-bit PCM, its channels interleaved, at the rate and channel count
 * {@link #onAudioStarted} gives. Every method is called on a background thread that reads the
 * sound, one buffer at a time, never two at once. Each recording, stream and export starts it
 * with {@link #onAudioStarted} and stops it with {@link #onAudioStopped}, so an effect such as an
 * echo begins afresh each time rather than carrying sound over from the last.</p>
 *
 * <p>It runs after the camera's {@link CameraView#setVoice voice} and
 * {@link CameraView#setPitch pitch}, and before the gain, mute, wind reduction and the level
 * meter, which so measures what it made.</p>
 *
 * <p>One processor serves one recording, stream or export at a time. One that starts while
 * another still has it goes without it.</p>
 */
public interface AudioProcessor {
    /**
     * Called before the first buffer of a recording, stream or export, with what the samples
     * will be. Clear whatever an earlier one left behind here.
     *
     * @param sampleRate samples a second, for each channel
     * @param channelCount how many channels the samples interleave: 1 or 2
     */
    @WorkerThread
    default void onAudioStarted(int sampleRate, int channelCount) {}

    /**
     * Changes {@code count} samples from {@code offset}, in place. {@code count} is always a
     * whole number of frames, one sample for each channel, and the sound keeps its length: what
     * is in those samples when this returns is what is recorded. The array is reused for the next
     * buffer, so keep no reference to it.
     */
    @WorkerThread
    void onProcessAudio(@NonNull short[] samples, int offset, int count);

    /**
     * Called after the last buffer of a recording, stream or export. Release whatever
     * {@link #onAudioStarted} took here.
     */
    @WorkerThread
    default void onAudioStopped() {}
}
