package com.xlythe.view.camera.edit;

import androidx.annotation.NonNull;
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
 * Sets the volume of one clip's sound in an export: a steady level, such as music's under a
 * recording, and a fade in at its start and out at its end, such as across a crossfade.
 *
 * <p>The fades are equal power, a quarter of a sine wave in and the matching cosine out, so two
 * clips fading across each other keep the loudness of either alone rather than dipping halfway.
 * Time is counted from the clip's first sample, from the last flush, which is where media3 starts
 * each clip's processors.</p>
 */
@OptIn(markerClass = UnstableApi.class)
final class VideoEditGain extends BaseAudioProcessor {
    /** The level everywhere outside the fades, where 1 leaves the sound as it is. */
    private final float mGain;
    /** How long the fade in at the start lasts, in microseconds, or 0. */
    private final long mFadeInUs;
    /** How long the fade out at the end lasts, in microseconds, or 0. */
    private final long mFadeOutUs;
    /** How long the clip lasts, in microseconds, where the fade out ends. */
    private final long mDurationUs;

    /** The frames, one sample per channel, read since the last flush. */
    private long mFrames;

    VideoEditGain(float gain, long fadeInUs, long fadeOutUs, long durationUs) {
        mGain = gain;
        mFadeInUs = fadeInUs;
        mFadeOutUs = fadeOutUs;
        mDurationUs = durationUs;
    }

    /** The level at a moment of the clip, in microseconds from its start. */
    @VisibleForTesting
    float gainAt(long timeUs) {
        float gain = mGain;
        if (mFadeInUs > 0 && timeUs < mFadeInUs) {
            gain *= (float) Math.sin(Math.max(0, timeUs) * Math.PI / 2 / mFadeInUs);
        }
        long fadeOutStart = mDurationUs - mFadeOutUs;
        if (mFadeOutUs > 0 && timeUs > fadeOutStart) {
            gain *= (float) Math.cos(Math.min(mFadeOutUs, timeUs - fadeOutStart) * Math.PI / 2
                    / mFadeOutUs);
        }
        return gain;
    }

    @NonNull
    @Override
    protected AudioFormat onConfigure(@NonNull AudioFormat inputAudioFormat)
            throws AudioProcessor.UnhandledAudioFormatException {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT
                && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) {
            throw new AudioProcessor.UnhandledAudioFormatException(inputAudioFormat);
        }
        boolean changes = mGain != 1f || mFadeInUs > 0 || mFadeOutUs > 0;
        return changes ? inputAudioFormat : AudioFormat.NOT_SET;
    }

    @WorkerThread
    @Override
    public void queueInput(@NonNull ByteBuffer input) {
        int channels = inputAudioFormat.channelCount;
        int sampleRate = inputAudioFormat.sampleRate;
        boolean floats = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT;
        int bytesPerSample = floats ? 4 : 2;
        int remaining = input.remaining();
        ByteBuffer output = replaceOutputBuffer(remaining).order(ByteOrder.nativeOrder());
        input.order(ByteOrder.nativeOrder());
        int frames = remaining / (bytesPerSample * channels);
        for (int frame = 0; frame < frames; frame++) {
            float gain = gainAt((mFrames + frame) * C.MICROS_PER_SECOND / sampleRate);
            for (int channel = 0; channel < channels; channel++) {
                if (floats) {
                    output.putFloat(input.getFloat() * gain);
                } else {
                    int scaled = Math.round(input.getShort() * gain);
                    output.putShort((short) Math.max(Short.MIN_VALUE,
                            Math.min(Short.MAX_VALUE, scaled)));
                }
            }
        }
        mFrames += frames;
        output.flip();
    }

    @Override
    protected void onFlush(@NonNull StreamMetadata streamMetadata) {
        mFrames = 0;
    }

    @Override
    protected void onReset() {
        mFrames = 0;
    }
}
