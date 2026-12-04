package com.xlythe.view.camera;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;
import androidx.annotation.WorkerThread;

/**
 * Changes a recording's sound on its way from the microphone to the encoder: interleaved 16-bit
 * samples, a buffer at a time, in place.
 *
 * <p>The recording paths that read the microphone themselves run every processor a recording
 * asks for, in order, on the thread reading it: gain, mute, wind reduction and the level meter
 * are processors, and so can be anything else that needs the sound before it is encoded.</p>
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public interface PcmProcessor {
    /**
     * Says what the samples will be, before the first buffer and whenever it changes, on the
     * thread that sets the recording up.
     */
    @AnyThread
    void configure(int sampleRate, int channelCount);

    /**
     * Processes {@code count} samples from {@code offset}, interleaved by channel, in place.
     * {@code count} is always a whole number of frames.
     */
    @WorkerThread
    void process(@NonNull short[] samples, int offset, int count);
}
