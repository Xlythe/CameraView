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

/**
 * Drops the priming a clip's sound keeps when it starts after its recording does, so the sound
 * plays with its picture again; see {@link com.xlythe.view.camera.SoundPriming}.
 *
 * <p>The priming comes first, before any of the clip's sound, so this drops that long from its
 * start. A clip that ends before its recording does is cut at its end with the priming still in,
 * so it would come up short by as much: silence makes up the length there.</p>
 */
@OptIn(markerClass = UnstableApi.class)
final class VideoEditPriming extends BaseAudioProcessor {
    /** How long the priming plays, at the clip's speed, in microseconds. */
    private final long mPrimingUs;
    /** Whether silence makes up for the dropped sound at the end. */
    private final boolean mPadsEnd;

    /** The frames, one sample per channel, to drop at the start, for the configured rate. */
    private long mFramesToDrop;
    /** The frames dropped since the last flush. */
    private long mDropped;
    /** Whether the silence at the end has been handed on since the last flush. */
    private boolean mPadded;

    /**
     * @param primingUs how long the priming plays, at the clip's speed, in microseconds
     * @param padsEnd whether to make up the length with silence at the end, for a clip that ends
     *     before its recording does
     */
    VideoEditPriming(long primingUs, boolean padsEnd) {
        mPrimingUs = primingUs;
        mPadsEnd = padsEnd;
    }

    /** The frames dropped at the start, for the configured rate. */
    @VisibleForTesting
    long framesToDrop() {
        return mFramesToDrop;
    }

    /** How long the priming plays, at the clip's speed, in microseconds. */
    @VisibleForTesting
    long primingUs() {
        return mPrimingUs;
    }

    /** Whether silence makes up for the dropped sound at the end. */
    @VisibleForTesting
    boolean padsEnd() {
        return mPadsEnd;
    }

    @NonNull
    @Override
    protected AudioFormat onConfigure(@NonNull AudioFormat inputAudioFormat)
            throws AudioProcessor.UnhandledAudioFormatException {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT
                && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) {
            throw new AudioProcessor.UnhandledAudioFormatException(inputAudioFormat);
        }
        mFramesToDrop = Math.round(
                (double) mPrimingUs * inputAudioFormat.sampleRate / C.MICROS_PER_SECOND);
        return mFramesToDrop > 0 ? inputAudioFormat : AudioFormat.NOT_SET;
    }

    @WorkerThread
    @Override
    public void queueInput(@NonNull ByteBuffer input) {
        int bytesPerFrame = inputAudioFormat.bytesPerFrame;
        int frames = input.remaining() / bytesPerFrame;
        int dropping = (int) Math.min(frames, mFramesToDrop - mDropped);
        mDropped += dropping;
        input.position(input.position() + dropping * bytesPerFrame);
        if (!input.hasRemaining()) {
            // An empty output buffer can be the very one media3 handed in, which can't be
            // copied into itself.
            return;
        }
        ByteBuffer output = replaceOutputBuffer(input.remaining());
        output.put(input);
        output.flip();
    }

    @Override
    protected void onQueueEndOfStream() {
        // media3 ends a processor's stream again each time it looks while the one before it has
        // ended, and the silence goes out once.
        if (!mPadsEnd || mDropped == 0 || mPadded) {
            return;
        }
        mPadded = true;
        // Zero is silence in either encoding. A reused buffer still holds old sound, so every
        // byte is written.
        int bytes = (int) mDropped * inputAudioFormat.bytesPerFrame;
        ByteBuffer silence = replaceOutputBuffer(bytes);
        for (int i = 0; i < bytes; i++) {
            silence.put((byte) 0);
        }
        silence.flip();
    }

    @Override
    protected void onFlush(@NonNull StreamMetadata streamMetadata) {
        mDropped = 0;
        mPadded = false;
    }

    @Override
    protected void onReset() {
        mDropped = 0;
        mPadded = false;
        mFramesToDrop = 0;
    }
}
