package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.util.Range;
import android.util.Size;

import androidx.annotation.Nullable;

import com.xlythe.view.camera.shadow.ShadowSurfaceInputMediaCodec;
import com.xlythe.view.camera.shadow.ShadowTimedMediaMuxer;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowMediaCodec;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * How slow motion that keeps one of the camera's frames in so many is encoded and written: the
 * encoder told to take no more than the rate recorded, which drops the frames between, with its
 * rate, key frames and bit rate on the capture clock; and each frame written that many times
 * further from the first as the rate is over thirty, so a 120 recording from a 240 session plays
 * 4x slower at thirty frames a second, with no gap for a pause and a limit on the video's length.
 *
 * <p>The encoder here passes what it is given straight through, as Robolectric's does, so the
 * frames drawn are those it would have kept.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowSurfaceInputMediaCodec.class,
        ShadowTimedMediaMuxer.class})
public class SlowMotionRecorderTest {
    /** The size of each frame a test draws. */
    private static final int FRAME_BYTES = 16 * 1024;
    /** A kept frame's length at 120 frames a second, in microseconds. */
    private static final long FRAME_MICROS = 8_333;
    /** When the first frame drawn was captured, on the camera's clock, in microseconds. */
    private static final long FIRST_CAPTURE_MICROS = 5_000_000_000L;
    /** How long a test waits for the drain thread to catch up. */
    private static final long CATCH_UP_SECONDS = 10;

    /** Where a recording goes. */
    private File output;
    /** The recorder under test, or null; released after the test. */
    @Nullable private SlowMotionRecorder recorder;
    /** How many times the recorder said a limit was reached. */
    private final AtomicInteger limits = new AtomicInteger();

    @Before
    public void setUp() {
        ShadowMediaCodec.clearCodecs();
        ShadowTimedMediaMuxer.reset();
        output = new File(RuntimeEnvironment.getApplication().getCacheDir(), "slow-motion.mp4");
    }

    @After
    public void tearDown() {
        if (recorder != null) {
            recorder.release();
        }
        ShadowMediaCodec.clearCodecs();
        ShadowTimedMediaMuxer.reset();
        if (output.exists() && !output.delete()) {
            output.deleteOnExit();
        }
    }

    /** 120 recorded at 1080p, with a file bit rate of 16 Mb/s and the limits given. */
    private static SlowMotionRecorder.Settings settings(long maxDurationMillis) {
        return new SlowMotionRecorder.Settings(MediaFormat.MIMETYPE_VIDEO_AVC,
                new Size(1920, 1080), 120, 16_000_000, 90, null, maxDurationMillis, 0);
    }

    /**
     * The encoder takes no more than 120 frames a second, which drops every second one of a 240
     * session's evenly, and is set up for 120 of them: a key frame every quarter second of capture,
     * a second of the file, and four times the file's bit rate, a second of the file's worth of
     * bits for each.
     */
    @Test
    public void theEncoderTakesNoMoreThanTheRateRecorded() {
        MediaFormat format = SlowMotionRecorder.videoFormat(settings(0), null);

        assertEquals(120f, format.getFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER), 0f);
        assertEquals(120, format.getInteger(MediaFormat.KEY_FRAME_RATE));
        assertEquals(0.25f, format.getFloat(MediaFormat.KEY_I_FRAME_INTERVAL), 0f);
        assertEquals(64_000_000, format.getInteger(MediaFormat.KEY_BIT_RATE));
        assertEquals(MediaFormat.MIMETYPE_VIDEO_AVC, format.getString(MediaFormat.KEY_MIME));
        assertEquals(1920, format.getInteger(MediaFormat.KEY_WIDTH));
        assertEquals(1080, format.getInteger(MediaFormat.KEY_HEIGHT));
        assertEquals(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                format.getInteger(MediaFormat.KEY_COLOR_FORMAT));
        assertEquals("its input is suspended until the recording starts", 1,
                format.getInteger(MediaFormat.KEY_CREATE_INPUT_SURFACE_SUSPENDED));
    }

    /** The bit rate is held to what the encoder takes. */
    @Test
    public void theBitRateIsHeldToWhatTheEncoderTakes() {
        assertEquals(40_000_000,
                SlowMotionRecorder.encoderBitRate(settings(0), new Range<>(1, 40_000_000)));
        assertEquals(64_000_000, SlowMotionRecorder.encoderBitRate(settings(0), null));
    }

    /** VP8 and VP9 go in WebM, which is what the muxer writes them in; the rest in MP4. */
    @Test
    public void theContainerSuitsTheCodec() {
        assertEquals(MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
                SlowMotionRecorder.muxerFormat(settings(0)));
        assertEquals(MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM,
                SlowMotionRecorder.muxerFormat(new SlowMotionRecorder.Settings(
                        MediaFormat.MIMETYPE_VIDEO_VP9, new Size(1280, 720), 120, 1, 0, null, 0,
                        0)));
    }

    /**
     * Frames kept a 120th of a second apart are written a thirtieth apart from the first, which
     * is where the file starts, and the track is tagged with the rate they were captured at, as
     * MediaRecorder tags slow motion.
     */
    @Test
    public void eachFrameIsWrittenFourTimesFurtherApart() throws Exception {
        startRecording(settings(0));
        MediaCodec encoder = encoder();
        for (int frame = 0; frame < 6; frame++) {
            draw(encoder, FIRST_CAPTURE_MICROS + frame * FRAME_MICROS, frame == 0);
        }
        List<Long> written = awaitWritten(6);

        for (int frame = 0; frame < 6; frame++) {
            assertEquals("frame " + frame, frame * FRAME_MICROS * 4, (long) written.get(frame));
        }
        assertEquals(120, ShadowTimedMediaMuxer.trackFormat(MediaFormat.KEY_CAPTURE_RATE));
    }

    /**
     * A pause leaves no gap: the first frame after it is written a frame after the last before
     * it. A gap the camera left with no pause stays, since the frames it lost were never taken.
     */
    @Test
    public void aPauseLeavesNoGap() throws Exception {
        startRecording(settings(0));
        MediaCodec encoder = encoder();
        for (int frame = 0; frame < 3; frame++) {
            draw(encoder, FIRST_CAPTURE_MICROS + frame * FRAME_MICROS, frame == 0);
        }
        awaitWritten(3);
        recorder.pause();
        recorder.resume();
        long resumed = FIRST_CAPTURE_MICROS + TimeUnit.SECONDS.toMicros(2);
        draw(encoder, resumed, true);
        draw(encoder, resumed + FRAME_MICROS, false);
        // Three frames lost, with no pause.
        draw(encoder, resumed + 4 * FRAME_MICROS, false);
        List<Long> written = awaitWritten(6);

        long frame = FRAME_MICROS * 4;
        assertEquals("the frame after the pause follows the one before it", 3 * frame,
                (long) written.get(3));
        assertEquals(4 * frame, (long) written.get(4));
        assertEquals("the frames the camera lost leave their gap", 7 * frame,
                (long) written.get(5));
    }

    /**
     * The duration limit is on the video, not the time it took: a second of file is a quarter of
     * a second of capture, and the frame that would reach it is not written.
     */
    @Test
    public void theDurationLimitIsOnTheVideo() throws Exception {
        startRecording(settings(1_000));
        MediaCodec encoder = encoder();
        // Frame 30 plays at 999.96 ms, frame 31 at 1033.29.
        for (int frame = 0; frame < 32; frame++) {
            draw(encoder, FIRST_CAPTURE_MICROS + frame * FRAME_MICROS, frame == 0);
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CATCH_UP_SECONDS);
        while (limits.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }

        assertEquals("the limit was reported once", 1, limits.get());
        assertEquals(31, ShadowTimedMediaMuxer.writtenTimesUs().size());
    }

    /** Stopped with nothing recorded, it says so, as MediaRecorder does by failing to stop. */
    @Test
    public void stoppingWithNothingRecordedFails() throws Exception {
        startRecording(settings(0));
        try {
            recorder.stop();
            throw new AssertionError("a recording without a frame stopped");
        } catch (IllegalStateException expected) {
            assertTrue(ShadowTimedMediaMuxer.writtenTimesUs().isEmpty());
        }
    }

    /** Prepares and starts a recorder with an encoder that passes its input straight through. */
    private void startRecording(SlowMotionRecorder.Settings settings) throws Exception {
        ShadowMediaCodec.addEncoder(MediaFormat.MIMETYPE_VIDEO_AVC,
                new ShadowMediaCodec.CodecConfig(FRAME_BYTES, FRAME_BYTES,
                        (in, out) -> out.put(in)));
        recorder = new SlowMotionRecorder(output, settings, new SlowMotionRecorder.Listener() {
            @Override
            public void onLimitReached() {
                limits.incrementAndGet();
            }

            @Override
            public void onError() {}
        });
        recorder.prepare();
        recorder.start();
    }

    /** The recorder's encoder. */
    private MediaCodec encoder() {
        return ReflectionHelpers.getField(recorder, "mEncoder");
    }

    /** Draws a frame captured at a time into the encoder, as the camera does through its surface. */
    private static void draw(MediaCodec encoder, long capturedUs, boolean keyFrame) {
        int index = encoder.dequeueInputBuffer(TimeUnit.SECONDS.toMicros(CATCH_UP_SECONDS));
        assertTrue("the encoder took the frame", index >= 0);
        ByteBuffer input = encoder.getInputBuffer(index);
        input.clear();
        input.put(new byte[FRAME_BYTES]);
        encoder.queueInputBuffer(index, 0, FRAME_BYTES, capturedUs,
                keyFrame ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
    }

    /** When the first so many samples written play, once that many have been written. */
    private static List<Long> awaitWritten(int samples) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CATCH_UP_SECONDS);
        List<Long> written = ShadowTimedMediaMuxer.writtenTimesUs();
        while (written.size() < samples && System.nanoTime() < deadline) {
            Thread.sleep(10);
            written = ShadowTimedMediaMuxer.writtenTimesUs();
        }
        assertTrue(written.size() + " of " + samples + " samples were written",
                written.size() >= samples);
        return new ArrayList<>(written.subList(0, samples));
    }
}
