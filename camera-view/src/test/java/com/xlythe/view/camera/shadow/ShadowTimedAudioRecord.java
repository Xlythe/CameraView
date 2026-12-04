package com.xlythe.view.camera.shadow;

import android.media.AudioRecord;
import android.media.AudioTimestamp;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;

import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;

/**
 * A microphone that hears silence as a real one hears sound: a read returns once the frames it
 * asks for have been heard, at the sample rate, and {@code getTimestamp} says when the last frame
 * read was heard, on the monotonic clock.
 *
 * <p>Robolectric's own answers every read at once, and leaves {@code getTimestamp} to a native
 * method that says it succeeded without saying a time, so audio timed by it starts at 0 and
 * never reaches a stop timed on the monotonic clock.</p>
 *
 * <p>Its clock can be set behind the monotonic clock, as a microphone whose timestamps are on
 * another clock: its audio then never reaches the stop.</p>
 */
@Implements(AudioRecord.class)
public class ShadowTimedAudioRecord {
    /** Bytes in one 16-bit PCM sample of one channel. */
    private static final int BYTES_PER_SAMPLE = 2;

    /** How far every microphone's timestamps are from the monotonic clock, in nanoseconds. */
    private static volatile long sClockOffsetNanos;

    /** The microphone this shadows. */
    @RealObject
    private AudioRecord mRealRecord;

    /** When it started recording, in nanoseconds on the monotonic clock. */
    private volatile long mStartNanos;

    /** The frames read since it started. */
    private volatile long mFramesRead;

    /** Sets how far every microphone's timestamps are from the monotonic clock. */
    public static void setClockOffset(long offset, TimeUnit unit) {
        sClockOffsetNanos = unit.toNanos(offset);
    }

    /** The frames a microphone has handed over since it started. */
    public static long getFramesRead(AudioRecord record) {
        ShadowTimedAudioRecord shadow = Shadow.extract(record);
        return shadow.mFramesRead;
    }

    /**
     * Puts every microphone's clock back on the monotonic clock. Statics outlive the test that
     * set them, so a test that uses this shadow calls it first.
     */
    public static void reset() {
        sClockOffsetNanos = 0;
    }

    /** 20 milliseconds of 16-bit audio, about what a phone asks for. */
    @Implementation
    protected static int native_get_min_buff_size(int sampleRate, int channelCount, int format) {
        return sampleRate / 50 * channelCount * BYTES_PER_SAMPLE;
    }

    @Implementation
    protected int native_start(int syncEvent, int sessionId) {
        mFramesRead = 0;
        mStartNanos = System.nanoTime();
        return AudioRecord.SUCCESS;
    }

    /** Waits until the frames asked for have been heard, and hands them over as silence. */
    @Implementation
    protected int native_read_in_direct_buffer(Object buffer, int sizeInBytes, boolean blocking) {
        int frameBytes = BYTES_PER_SAMPLE * mRealRecord.getChannelCount();
        int frames = Math.min(((ByteBuffer) buffer).remaining(), sizeInBytes) / frameBytes;
        long heardNanos = heardNanos(mFramesRead + frames);
        try {
            long waitNanos;
            while ((waitNanos = heardNanos - System.nanoTime()) > 0) {
                TimeUnit.NANOSECONDS.sleep(waitNanos);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        }
        mFramesRead += frames;
        return frames * frameBytes;
    }

    /** The last frame read, and when it was heard. */
    @Implementation
    protected int native_get_timestamp(AudioTimestamp outTimestamp, int timebase) {
        long frames = mFramesRead;
        outTimestamp.framePosition = frames;
        outTimestamp.nanoTime = heardNanos(frames) + sClockOffsetNanos;
        return AudioRecord.SUCCESS;
    }

    /** When a frame was heard, on the monotonic clock. */
    private long heardNanos(long frame) {
        return mStartNanos + frame * TimeUnit.SECONDS.toNanos(1) / mRealRecord.getSampleRate();
    }
}
