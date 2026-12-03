package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.util.Size;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowMediaCodec;

import java.io.File;
import java.lang.reflect.Field;
import java.util.concurrent.TimeUnit;

/**
 * What an HDR recording drawn through an effect is made as: HEVC Main 10 told BT.2020 and HLG,
 * which is what makes the encoder convert and tag GL's frames as HLG, AAC audio timed on the
 * video's clock, and the limits MediaRecorder would have kept.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class HlgRecorderTest {
    /** The most audio the recorder may hold for the video, 1 MiB, and one encoder buffer more. */
    private static final long WAITING_LIMIT_BYTES = (1 << 20) + 4096;

    @After
    public void forgetTheEncoders() {
        ShadowMediaCodec.clearCodecs();
    }

    private static HlgRecorder.Settings settings(long maxDurationMillis, long maxFileSize) {
        return new HlgRecorder.Settings(new Size(1920, 1080), 30, 20_000_000,
                MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51, 48_000, 2, 192_000, 90,
                null, maxDurationMillis, maxFileSize);
    }

    @Test
    public void theVideoIsHevcMain10ToldBt2020Hlg() {
        MediaFormat format = HlgRecorder.videoFormat(settings(0, 0));

        assertEquals(MediaFormat.MIMETYPE_VIDEO_HEVC, format.getString(MediaFormat.KEY_MIME));
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                format.getInteger(MediaFormat.KEY_PROFILE));
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51,
                format.getInteger(MediaFormat.KEY_LEVEL));
        assertEquals(MediaFormat.COLOR_STANDARD_BT2020,
                format.getInteger(MediaFormat.KEY_COLOR_STANDARD));
        assertEquals(MediaFormat.COLOR_TRANSFER_HLG,
                format.getInteger(MediaFormat.KEY_COLOR_TRANSFER));
        assertEquals(MediaFormat.COLOR_RANGE_LIMITED,
                format.getInteger(MediaFormat.KEY_COLOR_RANGE));
        assertEquals(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                format.getInteger(MediaFormat.KEY_COLOR_FORMAT));
        assertEquals(1920, format.getInteger(MediaFormat.KEY_WIDTH));
        assertEquals(1080, format.getInteger(MediaFormat.KEY_HEIGHT));
        assertEquals(20_000_000, format.getInteger(MediaFormat.KEY_BIT_RATE));
        assertEquals(30, format.getInteger(MediaFormat.KEY_FRAME_RATE));
    }

    /** No level is set where none is known, so the encoder chooses. */
    @Test
    public void anUnknownLevelIsLeftToTheEncoder() {
        HlgRecorder.Settings unknown = new HlgRecorder.Settings(new Size(1280, 720), 30,
                8_000_000, 0, 48_000, 1, 96_000, 0, null, 0, 0);

        assertFalse(HlgRecorder.videoFormat(unknown).containsKey(MediaFormat.KEY_LEVEL));
    }

    @Test
    public void theAudioIsAacLc() {
        MediaFormat format = HlgRecorder.audioFormat(settings(0, 0));

        assertEquals(MediaFormat.MIMETYPE_AUDIO_AAC, format.getString(MediaFormat.KEY_MIME));
        assertEquals(MediaCodecInfo.CodecProfileLevel.AACObjectLC,
                format.getInteger(MediaFormat.KEY_AAC_PROFILE));
        assertEquals(48_000, format.getInteger(MediaFormat.KEY_SAMPLE_RATE));
        assertEquals(2, format.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
        assertEquals(192_000, format.getInteger(MediaFormat.KEY_BIT_RATE));
    }

    /** A frame is captured as long after a known one as the frames between them take to play. */
    @Test
    public void audioIsTimedFromAFrameWhoseTimeIsKnown() {
        assertEquals(1_000_000_000L, HlgRecorder.audioTimeNanos(1_000_000_000L, 0, 0, 48_000));
        assertEquals(2_000_000_000L,
                HlgRecorder.audioTimeNanos(1_000_000_000L, 0, 48_000, 48_000));
        assertEquals("before the known frame", 500_000_000L,
                HlgRecorder.audioTimeNanos(1_000_000_000L, 24_000, 0, 48_000));
    }

    @Test
    public void theSizeLimitIsReachedAtTheLimit() {
        HlgRecorder.Settings limited = settings(0, 1_000_000);

        assertFalse(HlgRecorder.reachedLimit(limited, 999_999, 60_000_000));
        assertTrue(HlgRecorder.reachedLimit(limited, 1_000_000, 0));
    }

    /** The size limit is on the file, so the boxes indexing the samples count against it. */
    @Test
    public void theFileIsLargerThanItsSamples() {
        assertTrue(HlgRecorder.fileBytes(1_000, 1) > 1_000);
        assertTrue("each sample adds to the index",
                HlgRecorder.fileBytes(1_000, 100) > HlgRecorder.fileBytes(1_000, 1));
        assertTrue("samples a little under the limit reach it",
                HlgRecorder.reachedLimit(settings(0, 1_000_000),
                        HlgRecorder.fileBytes(999_000, 60), 0));
    }

    @Test
    public void theDurationLimitIsReachedAtTheLimit() {
        HlgRecorder.Settings limited = settings(2_000, 0);

        assertFalse(HlgRecorder.reachedLimit(limited, Long.MAX_VALUE - 1, 1_999_999));
        assertTrue(HlgRecorder.reachedLimit(limited, 0, 2_000_000));
    }

    /** No limit, as MediaRecorder takes 0, is never reached. */
    @Test
    public void noLimitIsNeverReached() {
        assertFalse(HlgRecorder.reachedLimit(settings(0, 0), Long.MAX_VALUE, Long.MAX_VALUE));
        assertFalse(HlgRecorder.reachedLimit(settings(-1, -1), Long.MAX_VALUE, Long.MAX_VALUE));
    }

    /**
     * Audio waiting for video that never comes is held to a limit, rather than kept until the
     * recording stops. Robolectric's microphone answers at once and its encoders pass their input
     * straight through, so audio piles up far faster here than on a phone.
     */
    @Test
    public void audioWaitingForVideoIsHeldToALimit() throws Exception {
        givenPassThroughEncoders();
        File file = File.createTempFile("hlg", ".mp4");
        HlgRecorder recorder = new HlgRecorder(file, settings(0, 0), new NoListener());
        try {
            recorder.prepare();
            recorder.start();

            long most = 0;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < deadline && most <= WAITING_LIMIT_BYTES) {
                most = Math.max(most, waitingAudioBytes(recorder));
                Thread.sleep(20);
            }

            assertTrue("audio waiting for video: " + most + " bytes",
                    most > 0 && most <= WAITING_LIMIT_BYTES);
        } finally {
            recorder.release();
            file.delete();
        }
    }

    /** Released, the recorder's threads end, even after a stop that waited for them in vain. */
    @Test
    public void releasingEndsTheRecordersThreads() throws Exception {
        givenPassThroughEncoders();
        File file = File.createTempFile("hlg", ".mp4");
        HlgRecorder recorder = new HlgRecorder(file, settings(0, 0), new NoListener());
        try {
            recorder.prepare();
            recorder.start();
            Thread.sleep(100);
            try {
                recorder.stop();
            } catch (IllegalStateException nothingRecorded) {
                // No video frame came, so there is no recording.
            }
        } finally {
            recorder.release();
            file.delete();
        }

        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            assertFalse(thread.getName() + " outlived the recorder",
                    thread.isAlive() && thread.getName().startsWith("HlgRecorder"));
        }
    }

    private static void givenPassThroughEncoders() {
        ShadowMediaCodec.clearCodecs();
        ShadowMediaCodec.addEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC,
                new ShadowMediaCodec.CodecConfig(4096, 4096, (in, out) -> out.put(in)));
        ShadowMediaCodec.addEncoder(MediaFormat.MIMETYPE_AUDIO_AAC,
                new ShadowMediaCodec.CodecConfig(4096, 4096, (in, out) -> out.put(in)));
    }

    /** The bytes of audio the recorder holds back for the video, read under its own lock. */
    private static long waitingAudioBytes(HlgRecorder recorder)
            throws ReflectiveOperationException {
        Object lock = field(recorder, "mMuxerLock");
        synchronized (lock) {
            long bytes = 0;
            for (String name : new String[] {"mPending", "mHeldAudio"}) {
                for (Object sample : (Iterable<?>) field(recorder, name)) {
                    if (!(boolean) field(sample, "video")) {
                        bytes += ((MediaCodec.BufferInfo) field(sample, "info")).size;
                    }
                }
            }
            return bytes;
        }
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    /** Hears nothing. */
    private static final class NoListener implements HlgRecorder.Listener {
        @Override
        public void onLimitReached() {}

        @Override
        public void onError() {}
    }
}
