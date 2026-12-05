package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.shadow.ShadowSurfaceInputMediaCodec;
import com.xlythe.view.camera.shadow.ShadowTimedAudioRecord;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAudioRecord;
import org.robolectric.shadows.ShadowMediaCodec;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What an HDR recording drawn through an effect is made as: HEVC Main 10 told BT.2020 and HLG,
 * which is what makes the encoder convert and tag GL's frames as HLG, AAC audio timed on the
 * video's clock, the limits MediaRecorder would have kept, and the most it holds while it waits
 * for the muxer or the video.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = ShadowSurfaceInputMediaCodec.class)
public class HlgRecorderTest {
    /** The size of each buffer the audio encoder takes and gives. */
    private static final int AUDIO_BUFFER_BYTES = 4096;
    /** The most audio the recorder may hold, and one encoder buffer more. */
    private static final long WAITING_LIMIT_BYTES =
            HlgRecorder.MAX_WAITING_AUDIO_BYTES + AUDIO_BUFFER_BYTES;
    /** The size of each frame a test draws: 64 KiB, about 16 Mb/s at 30 frames a second. */
    private static final int FRAME_BYTES = 64 * 1024;
    /** A frame's length at 30 frames a second, in microseconds. */
    private static final long FRAME_MICROS = 33_333;
    /** Frames between key frames: one a second, as the recorder asks for. */
    private static final int KEY_FRAME_INTERVAL = 30;
    /** How long a test waits for the recorder's threads to catch up. */
    private static final long CATCH_UP_SECONDS = 10;

    /** Where a recording goes. */
    private File output;
    /** The recorder under test, or null; released after the test. */
    @Nullable private HlgRecorder recorder;
    /** The bytes an instant microphone has handed over. */
    private final AtomicLong heardBytes = new AtomicLong();

    @Before
    public void setUp() {
        ShadowMediaCodec.clearCodecs();
        ShadowAudioRecord.clearSource();
        ShadowTimedAudioRecord.reset();
        output = new File(RuntimeEnvironment.getApplication().getCacheDir(), "hlg-recording.mp4");
    }

    @After
    public void tearDown() {
        if (recorder != null) {
            recorder.release();
        }
        ShadowMediaCodec.clearCodecs();
        ShadowAudioRecord.clearSource();
        ShadowTimedAudioRecord.reset();
        if (output.exists() && !output.delete()) {
            output.deleteOnExit();
        }
    }

    private static HlgRecorder.Settings settings(long maxDurationMillis, long maxFileSize) {
        return new HlgRecorder.Settings(new Size(1920, 1080), 30, 20_000_000,
                MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51, 48_000, 2, 192_000, 90,
                null, maxDurationMillis, maxFileSize);
    }

    /** A log recording is told BT.2020 with SDR's transfer, so it plays flat, as log does. */
    @Test
    public void aLogRecordingIsNotToldHlg() {
        HlgRecorder.Settings log = settings(0, 0);
        log.log = true;
        MediaFormat format = HlgRecorder.videoFormat(log);

        assertEquals(MediaFormat.COLOR_STANDARD_BT2020,
                format.getInteger(MediaFormat.KEY_COLOR_STANDARD));
        assertEquals(MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
                format.getInteger(MediaFormat.KEY_COLOR_TRANSFER));
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                format.getInteger(MediaFormat.KEY_PROFILE));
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
     * recording stops. The muxer has started: both encoders said their formats.
     */
    @Test
    public void audioWaitingForVideoIsHeldToALimit() throws Exception {
        givenPassThroughEncoders();
        givenAnInstantMicrophone();
        recorder = new HlgRecorder(output, settings(0, 0), new NoListener());
        recorder.prepare();
        recorder.start();
        awaitMuxing();

        long most = mostAudioHeldWhileHearing(2L * HlgRecorder.MAX_WAITING_AUDIO_BYTES);

        assertTrue("audio waiting for video: " + most + " bytes", most <= WAITING_LIMIT_BYTES);
        assertTrue("the newest audio is held", heldAudioBytes() > 0);
    }

    /**
     * Audio waiting for the muxer to start, which a video encoder that never says its format
     * keeps from starting, is held to the same limit.
     */
    @Test
    public void audioWaitingForTheMuxerIsHeldToALimit() throws Exception {
        givenPassThroughEncoders();
        givenAnInstantMicrophone();
        recorder = new HlgRecorder(output, settings(0, 0), new NoListener());
        recorder.prepare();
        ShadowSurfaceInputMediaCodec.setSilent(encoder("mVideoEncoder"), true);
        recorder.start();

        long most = mostAudioHeldWhileHearing(2L * HlgRecorder.MAX_WAITING_AUDIO_BYTES);

        assertFalse("the muxer never started", muxing());
        assertTrue("audio waiting for the muxer: " + most + " bytes",
                most <= WAITING_LIMIT_BYTES);
        assertTrue("the newest audio is held", heldAudioBytes() > 0);
    }

    /**
     * Video waiting for the muxer to start, which an audio encoder that never says its format
     * keeps from starting, is held to a limit: the oldest frames are dropped a key frame's worth
     * at a time, so what is held still starts at a key frame. Once the muxer starts, it is
     * written.
     */
    @Test
    public void videoWaitingForTheMuxerIsHeldToALimit() throws Exception {
        givenPassThroughEncoders();
        recorder = new HlgRecorder(output, settings(0, 0), new NoListener());
        recorder.prepare();
        MediaCodec video = encoder("mVideoEncoder");
        MediaCodec audio = encoder("mAudioEncoder");
        ShadowSurfaceInputMediaCodec.setSilent(audio, true);
        recorder.start();

        // Three times the limit, a key frame a second.
        int frames = 3 * HlgRecorder.MAX_PENDING_VIDEO_BYTES / FRAME_BYTES;
        for (int frame = 0; frame < frames; frame++) {
            drawFrame(video, frame, frame % KEY_FRAME_INTERVAL == 0);
        }
        List<MediaCodec.BufferInfo> held = heldVideoOnceItEndsWith(frames - 1);

        assertFalse("the muxer never started", muxing());
        assertTrue("video waiting for the muxer: " + bytes(held) + " bytes",
                bytes(held) <= HlgRecorder.MAX_PENDING_VIDEO_BYTES);
        long first = held.get(0).presentationTimeUs / FRAME_MICROS;
        assertTrue("the oldest frames were dropped", first > 0);
        assertTrue("what is held starts at a key frame",
                (held.get(0).flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0);
        assertEquals("every frame from there on is held", frames - first, held.size());

        ShadowSurfaceInputMediaCodec.setSilent(audio, false);
        awaitVideoFramesWritten(held.size());
        assertEquals("the first frame written is the first held",
                held.get(0).presentationTimeUs, (long) field(recorder, "mFirstVideoTimeUs"));
        assertTrue("nothing waits once written", heldVideo().isEmpty());
    }

    /**
     * Where every frame waiting for the muxer is dropped, the newest too, the frames after it
     * are dropped up to the next key frame: they cannot be decoded without the ones dropped.
     */
    @Test
    public void framesAfterADroppedOneWaitForAKeyFrame() throws Exception {
        givenPassThroughEncoders();
        recorder = new HlgRecorder(output, settings(0, 0), new NoListener());
        recorder.prepare();
        MediaCodec video = encoder("mVideoEncoder");
        ShadowSurfaceInputMediaCodec.setSilent(encoder("mAudioEncoder"), true);
        recorder.start();

        // One key frame, then more frames that depend on it than the limit holds.
        int longGroup = HlgRecorder.MAX_PENDING_VIDEO_BYTES / FRAME_BYTES + 60;
        for (int frame = 0; frame < longGroup; frame++) {
            drawFrame(video, frame, frame == 0);
        }
        for (int frame = longGroup; frame < longGroup + 5; frame++) {
            drawFrame(video, frame, frame == longGroup);
        }
        List<MediaCodec.BufferInfo> held = heldVideoOnceItEndsWith(longGroup + 4);

        assertEquals("only the next key frame and the frames after it", 5, held.size());
        assertEquals(longGroup * FRAME_MICROS, held.get(0).presentationTimeUs);
        assertTrue((held.get(0).flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0);
    }

    /**
     * Stopped, the recorder ends each track at the stop and finishes promptly: the audio at its
     * first sample from the stop on, the video when its encoder ends the stream it was told to
     * end. Nothing is drawn, so nothing is recorded.
     */
    @Test
    @Config(shadows = ShadowTimedAudioRecord.class)
    public void stoppingEndsEachTrackAtTheStop() throws Exception {
        givenPassThroughEncoders();
        recorder = new HlgRecorder(output, settings(0, 0), new NoListener());
        recorder.prepare();
        recorder.start();
        Thread.sleep(200);

        long stopping = System.nanoTime();
        try {
            recorder.stop();
        } catch (IllegalStateException nothingRecorded) {
            // No frame was drawn.
        }
        long stopMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopping);

        assertFalse("the audio ended by the stop's end, " + stopMillis + " ms",
                thread("mAudioThread").isAlive());
        assertFalse("the video ended by the stop's end, " + stopMillis + " ms",
                thread("mVideoThread").isAlive());
    }

    /**
     * Once stopped, the recorder keeps nothing more, even from a thread that stopping could not
     * wait for: a microphone whose clock runs an hour behind never reaches the stop, so its
     * thread encodes on. Released, the recorder's threads end.
     */
    @Test
    @Config(shadows = ShadowTimedAudioRecord.class)
    public void nothingIsKeptAfterTheStop() throws Exception {
        givenPassThroughEncoders();
        ShadowTimedAudioRecord.setClockOffset(-1, TimeUnit.HOURS);
        recorder = new HlgRecorder(output, settings(0, 0), new NoListener());
        recorder.prepare();
        AudioRecord microphone = (AudioRecord) field(recorder, "mAudioRecord");
        recorder.start();
        Thread.sleep(100);
        try {
            recorder.stop();
        } catch (IllegalStateException nothingRecorded) {
            // No frame was drawn.
        }
        assertTrue("the audio outlived the stop", thread("mAudioThread").isAlive());

        // Ten of the encoder's buffers more.
        long heard = ShadowTimedAudioRecord.getFramesRead(microphone);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CATCH_UP_SECONDS);
        while (ShadowTimedAudioRecord.getFramesRead(microphone) < heard + 10 * 1024
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue("the microphone was heard after the stop",
                ShadowTimedAudioRecord.getFramesRead(microphone) >= heard + 10 * 1024);
        assertEquals("audio kept after the stop", 0, heldAudioBytes());
        assertTrue("video kept after the stop", heldVideo().isEmpty());

        recorder.release();
        recorder = null;
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            assertFalse(thread.getName() + " outlived the recorder",
                    thread.isAlive() && thread.getName().startsWith("HlgRecorder"));
        }
    }

    /**
     * A pause keeps nothing captured in it, and what is captured after it is written as much
     * earlier as it lasted, so the video runs straight on from the last frame before it.
     */
    @Test
    public void aPauseIsLeftOutOfWhatIsWritten() throws Exception {
        givenPassThroughEncoders();
        givenAnInstantMicrophone();
        recorder = new HlgRecorder(output, settings(0, 0), new NoListener());
        recorder.prepare();
        MediaCodec video = encoder("mVideoEncoder");
        recorder.start();

        // Captured a second ago and since, before the pause.
        long before = TimeUnit.NANOSECONDS.toMicros(System.nanoTime()) - 1_000_000;
        for (int frame = 0; frame < 10; frame++) {
            drawFrameAt(video, before + frame * FRAME_MICROS, frame == 0);
        }
        recorder.pause();
        recorder.pause();
        long pausedUs = pauseTimes("mPauseStarts").get(0);
        assertEquals("pausing twice is one pause", 1, pauseTimes("mPauseStarts").size());
        for (int frame = 0; frame < 10; frame++) {
            drawFrameAt(video, pausedUs + frame * FRAME_MICROS, false);
        }
        Thread.sleep(500);
        recorder.resume();
        recorder.resume();
        long resumedUs = pauseTimes("mPauseEnds").get(0);
        assertEquals("resuming twice is one resume", 1, pauseTimes("mPauseEnds").size());
        for (int frame = 0; frame < 10; frame++) {
            drawFrameAt(video, resumedUs + frame * FRAME_MICROS, frame == 0);
        }
        awaitVideoFramesWritten(20);

        synchronized (field(recorder, "mMuxerLock")) {
            assertEquals("the last frame, as early as the pause lasted",
                    resumedUs + 9 * FRAME_MICROS - (resumedUs - pausedUs),
                    (long) field(recorder, "mLastVideoTimeUs"));
        }
    }

    /** A recorder not yet started has nothing to pause. */
    @Test
    public void aRecorderNotStartedCannotPause() throws Exception {
        givenPassThroughEncoders();
        recorder = new HlgRecorder(output, settings(0, 0), new NoListener());
        recorder.prepare();

        assertThrows(IllegalStateException.class, recorder::pause);
        recorder.resume();
        assertTrue("resuming what was never paused does nothing",
                pauseTimes("mPauseEnds").isEmpty());
    }

    /** Draws a frame captured at a time, as the effect does through its surface. */
    private static void drawFrameAt(MediaCodec encoder, long capturedUs, boolean keyFrame) {
        int index = encoder.dequeueInputBuffer(TimeUnit.SECONDS.toMicros(CATCH_UP_SECONDS));
        assertTrue("the encoder took the frame", index >= 0);
        ByteBuffer input = encoder.getInputBuffer(index);
        input.clear();
        input.put(new byte[FRAME_BYTES]);
        encoder.queueInputBuffer(index, 0, FRAME_BYTES, capturedUs,
                keyFrame ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
    }

    /** When each pause began or ended, read under the recorder's lock. */
    private List<Long> pauseTimes(String name) throws ReflectiveOperationException {
        synchronized (field(recorder, "mMuxerLock")) {
            List<Long> times = new ArrayList<>();
            for (Object time : (Iterable<?>) field(recorder, name)) {
                times.add((Long) time);
            }
            return times;
        }
    }

    /** Encoders that pass what goes in straight out, which is all the recorder's plumbing needs. */
    private static void givenPassThroughEncoders() {
        ShadowMediaCodec.addEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC,
                new ShadowMediaCodec.CodecConfig(FRAME_BYTES, FRAME_BYTES,
                        (in, out) -> out.put(in)));
        ShadowMediaCodec.addEncoder(MediaFormat.MIMETYPE_AUDIO_AAC,
                new ShadowMediaCodec.CodecConfig(AUDIO_BUFFER_BYTES, AUDIO_BUFFER_BYTES,
                        (in, out) -> out.put(in)));
    }

    /**
     * A microphone that answers every read at once, as Robolectric's does, counting the bytes:
     * audio piles up far faster than on a phone.
     */
    private void givenAnInstantMicrophone() {
        ShadowAudioRecord.setSource(new ShadowAudioRecord.AudioRecordSource() {
            @Override
            public int readInDirectBuffer(@NonNull ByteBuffer buffer, int sizeInBytes,
                    boolean isBlocking) {
                int read = Math.min(buffer.remaining(), sizeInBytes);
                heardBytes.addAndGet(read);
                return read;
            }
        });
    }

    /**
     * Waits for the muxer to start, which it does once both encoders' drain threads have said
     * their formats: they run on their own, and a loaded machine can hold one up.
     */
    private void awaitMuxing() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CATCH_UP_SECONDS);
        while (!muxing() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue("the muxer started", muxing());
    }

    private boolean muxing() throws ReflectiveOperationException {
        synchronized (field(recorder, "mMuxerLock")) {
            return (boolean) field(recorder, "mMuxing");
        }
    }

    /**
     * The most audio held while the microphone hands over this many bytes more than it has
     * already.
     */
    private long mostAudioHeldWhileHearing(long moreBytes) throws Exception {
        long bytes = heardBytes.get() + moreBytes;
        long most = 0;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CATCH_UP_SECONDS);
        while (heardBytes.get() < bytes && System.nanoTime() < deadline) {
            most = Math.max(most, heldAudioBytes());
            Thread.sleep(5);
        }
        assertTrue("the microphone handed over " + heardBytes.get() + " bytes",
                heardBytes.get() >= bytes);
        return Math.max(most, heldAudioBytes());
    }

    /** Draws a frame into the video encoder, as the effect does through its surface. */
    private static void drawFrame(MediaCodec encoder, int frame, boolean keyFrame) {
        int index = encoder.dequeueInputBuffer(TimeUnit.SECONDS.toMicros(CATCH_UP_SECONDS));
        assertTrue("the encoder took frame " + frame, index >= 0);
        ByteBuffer input = encoder.getInputBuffer(index);
        input.clear();
        input.put(new byte[FRAME_BYTES]);
        encoder.queueInputBuffer(index, 0, FRAME_BYTES, frame * FRAME_MICROS,
                keyFrame ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
    }

    /** The video held for the muxer, once its newest is this frame. */
    private List<MediaCodec.BufferInfo> heldVideoOnceItEndsWith(int frame) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CATCH_UP_SECONDS);
        List<MediaCodec.BufferInfo> held = heldVideo();
        while ((held.isEmpty() || held.get(held.size() - 1).presentationTimeUs
                != frame * FRAME_MICROS) && System.nanoTime() < deadline) {
            Thread.sleep(10);
            held = heldVideo();
        }
        assertFalse("frame " + frame + " was held", held.isEmpty());
        assertEquals(frame * FRAME_MICROS, held.get(held.size() - 1).presentationTimeUs);
        return held;
    }

    /** Waits for this many video frames to be written. */
    private void awaitVideoFramesWritten(int frames) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CATCH_UP_SECONDS);
        while (videoFramesWritten() < frames && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals("video frames written", frames, videoFramesWritten());
    }

    private int videoFramesWritten() throws ReflectiveOperationException {
        synchronized (field(recorder, "mMuxerLock")) {
            return (int) field(recorder, "mVideoFrames");
        }
    }

    private static long bytes(List<MediaCodec.BufferInfo> samples) {
        long bytes = 0;
        for (MediaCodec.BufferInfo sample : samples) {
            bytes += sample.size;
        }
        return bytes;
    }

    /** The bytes of audio the recorder holds, read under its own lock. */
    private long heldAudioBytes() throws ReflectiveOperationException {
        return bytes(held("mHeldAudio"));
    }

    /** The video frames the recorder holds for the muxer, read under its own lock. */
    private List<MediaCodec.BufferInfo> heldVideo() throws ReflectiveOperationException {
        return held("mPendingVideo");
    }

    /** The size, time and flags of each sample in one of the recorder's queues. */
    private List<MediaCodec.BufferInfo> held(String queue) throws ReflectiveOperationException {
        synchronized (field(recorder, "mMuxerLock")) {
            List<MediaCodec.BufferInfo> held = new ArrayList<>();
            for (Object sample : (Iterable<?>) field(recorder, queue)) {
                held.add((MediaCodec.BufferInfo) field(sample, "info"));
            }
            return held;
        }
    }

    private MediaCodec encoder(String name) throws ReflectiveOperationException {
        return (MediaCodec) field(recorder, name);
    }

    private Thread thread(String name) throws ReflectiveOperationException {
        return (Thread) field(recorder, name);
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
