package com.xlythe.view.camera.shadow;

import android.media.MediaCodec;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowMediaCodec;

import java.util.concurrent.TimeUnit;

/**
 * A codec that ends its stream when told its input has ended, as an encoder fed from a surface
 * does, and that a test can silence, as an encoder that never says its format.
 *
 * <p>Robolectric's codec ignores {@code signalEndOfInputStream}, so a drain waiting for the end
 * of a surface encoder's stream waits until it gives up, and it says its format on the first
 * dequeue, so nothing can stand for an encoder that keeps a muxer from starting.</p>
 */
@Implements(MediaCodec.class)
public class ShadowSurfaceInputMediaCodec extends ShadowMediaCodec {
    /** How long ending the stream waits for an input buffer to carry the end in. */
    private static final long END_TIMEOUT_MICROS = TimeUnit.SECONDS.toMicros(1);
    /** How long a dequeue from a silenced codec waits when asked to wait for ever. */
    private static final long SILENT_WAIT_MICROS = TimeUnit.MILLISECONDS.toMicros(10);

    /** Whether this codec gives nothing for now, not even its format. */
    private volatile boolean mSilent;

    /**
     * Has a codec give no output, no format, buffers or end of stream, until it is given voice
     * again: what it would have given then follows.
     */
    public static void setSilent(MediaCodec codec, boolean silent) {
        ShadowSurfaceInputMediaCodec shadow = Shadow.extract(codec);
        shadow.mSilent = silent;
    }

    /** Queues an empty buffer flagged as the end of the stream, as a surface encoder does. */
    @Implementation
    protected void signalEndOfInputStream() {
        int index = native_dequeueInputBuffer(END_TIMEOUT_MICROS);
        if (index >= 0) {
            native_queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
        }
    }

    @Override
    @Implementation
    protected int native_dequeueOutputBuffer(MediaCodec.BufferInfo info, long timeoutUs) {
        if (!mSilent) {
            return super.native_dequeueOutputBuffer(info, timeoutUs);
        }
        try {
            TimeUnit.MICROSECONDS.sleep(timeoutUs < 0 ? SILENT_WAIT_MICROS : timeoutUs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return MediaCodec.INFO_TRY_AGAIN_LATER;
    }
}
