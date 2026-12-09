package com.xlythe.view.camera.stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.view.Surface;

import com.xlythe.view.camera.shadow.ShadowInputRefusingMediaCodec;
import com.xlythe.view.camera.shadow.ShadowSlowStartingMediaCodec;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowMediaCodec;
import org.robolectric.shadows.ShadowMediaCodecList;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.Pipe;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The decoding half of a stream.
 *
 * <p>What arrives over a socket is the library's own framing - a header frame describing the video,
 * then length-prefixed H.264 frames - and this is the code that turns it back into something a
 * Surface can show. Robolectric's MediaCodec shadow stands in for the decoder, so what is under
 * test is the framing and the lifecycle: that the header is read before anything else, that a
 * stream which does not start with one is refused rather than fed to a decoder configured from
 * nothing, and that the end of a stream is reported once.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class VideoPlayerTest {
    private static final long TIMEOUT_SECONDS = 5;

    /** A decoder the device runs in hardware, which is tried first. */
    private static final String HARDWARE = "c2.vendor.avc.decoder";

    /** The platform's software decoder, which is tried last. */
    private static final String SOFTWARE = "c2.android.avc.decoder";

    private SurfaceTexture surfaceTexture;
    private Surface surface;

    @Before
    public void setUp() {
        ShadowSlowStartingMediaCodec.reset();
        ShadowInputRefusingMediaCodec.reset();
        ShadowMediaCodecList.reset();
        listDecoder(HARDWARE, /* softwareOnly= */ false);
        surfaceTexture = new SurfaceTexture(0);
        surface = new Surface(surfaceTexture);
    }

    @After
    public void tearDown() {
        // A test that failed while a decoder was held mid-start would otherwise leave its thread
        // waiting forever.
        ShadowSlowStartingMediaCodec.finishStarting();
        ShadowMediaCodec.clearCodecs();
        ShadowMediaCodecList.reset();
        surfaceTexture.release();
    }

    @Test
    public void aStreamIsPlayedAndItsMetadataReported() throws Exception {
        AtomicReference<VideoFrame> metadata = new AtomicReference<>();
        CountDownLatch described = new CountDownLatch(1);
        VideoPlayer player = new VideoPlayer(surface, stream(
                header(640, 480, 90),
                data(new byte[] {1, 2, 3, 4})));
        player.setOnMetadataAvailableListener((width, height, orientation, flipped) -> {
            metadata.set(new VideoFrame.Builder(VideoFrame.Type.HEADER)
                    .width(width).height(height).orientation(orientation).flipped(flipped)
                    .build());
            described.countDown();
        });

        player.start();

        assertTrue("the header has to be reported before any frame is shown",
                described.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(640, metadata.get().getWidth());
        assertEquals(480, metadata.get().getHeight());
        // Zero, not the 90 in the header: from API 23 the decoder is told the rotation and
        // applies it itself, so what the listener is given is the rotation still left to do. A
        // view that turned the frame by the header's value would turn it twice.
        assertEquals("the decoder already applied the rotation",
                0, metadata.get().getOrientation());
        player.stop();
    }

    /** The end of a stream is reported once, which is how a view knows to clear itself. */
    @Test
    public void theEndOfAStreamIsReported() throws Exception {
        CountDownLatch ended = new CountDownLatch(1);
        VideoPlayer player = new VideoPlayer(surface, stream(header(320, 240, 0)));
        player.setStreamEndListener(ended::countDown);

        player.start();

        assertTrue("a stream that runs out has to say so",
                ended.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertFalse(player.isPlaying());
    }

    /**
     * A stream that does not begin with a header is refused.
     *
     * <p>The decoder is configured from the header's dimensions, so feeding it a data frame first
     * would mean configuring it from nothing and failing somewhere less obvious.</p>
     */
    @Test
    public void aStreamWithoutAHeaderIsRefused() throws Exception {
        CountDownLatch ended = new CountDownLatch(1);
        VideoPlayer player = new VideoPlayer(surface, stream(data(new byte[] {9, 9, 9})));
        player.setStreamEndListener(ended::countDown);

        player.start();

        assertTrue(ended.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertFalse(player.isPlaying());
    }

    /** A truncated stream ends rather than blocking forever waiting for the rest of a frame. */
    @Test
    public void aTruncatedStreamEnds() throws Exception {
        byte[] whole = bytesOf(header(320, 240, 0), data(new byte[] {1, 2, 3, 4, 5, 6, 7, 8}));
        byte[] truncated = new byte[whole.length - 4];
        System.arraycopy(whole, 0, truncated, 0, truncated.length);
        CountDownLatch ended = new CountDownLatch(1);
        VideoPlayer player = new VideoPlayer(surface, new ByteArrayInputStream(truncated));
        player.setStreamEndListener(ended::countDown);

        player.start();

        assertTrue(ended.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    /** A frame claiming a negative length is refused rather than used to size an array. */
    @Test
    public void aFrameWithANonsenseLengthIsRefused() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(ByteBuffer.allocate(Integer.BYTES).putInt(-1).array());
        CountDownLatch ended = new CountDownLatch(1);
        VideoPlayer player = new VideoPlayer(surface, new ByteArrayInputStream(out.toByteArray()));
        player.setStreamEndListener(ended::countDown);

        player.start();

        assertTrue(ended.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    public void aPlayerCannotBeStartedTwiceOrRestarted() throws Exception {
        CountDownLatch ended = new CountDownLatch(1);
        VideoPlayer player = new VideoPlayer(surface, stream(header(320, 240, 0)));
        player.setStreamEndListener(ended::countDown);

        player.start();
        player.start();
        assertTrue(ended.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        player.stop();
        player.start();

        assertFalse("a stopped player stays stopped", player.isPlaying());
    }

    /** Stopping before starting is safe, and stopping twice is the same as stopping once. */
    @Test
    public void stoppingIsIdempotent() {
        VideoPlayer player = new VideoPlayer(surface, stream(header(320, 240, 0)));

        player.stop();
        player.stop();

        assertFalse(player.isPlaying());
    }

    /**
     * Stopping while the decoder is still starting waits for the start to finish.
     *
     * <p>A view stops playback from the main thread whenever it is detached, which can be the
     * moment the header arrives. Before API 29, a MediaCodec released while a start is completing
     * on another thread aborts the process, so the release has to come after.</p>
     */
    @Test
    @Config(shadows = ShadowSlowStartingMediaCodec.class)
    public void stoppingWhileTheDecoderStartsWaitsForTheStart() throws Exception {
        VideoPlayer player = new VideoPlayer(surface, stream(
                header(320, 240, 0),
                data(new byte[] {1, 2, 3, 4})));
        player.start();
        assertTrue("the decoder has to begin starting",
                ShadowSlowStartingMediaCodec.awaitStarting(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        Thread stopper = new Thread(player::stop, "Stopper");
        stopper.start();
        VideoRecorderTest.awaitBlockedOrFinished(stopper);
        ShadowSlowStartingMediaCodec.finishStarting();
        stopper.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));

        assertFalse("stop() has to return once the decoder has started", stopper.isAlive());
        assertEquals("the decoder is stopped and released only after it has started",
                Arrays.asList("started", "stopped", "released"),
                ShadowSlowStartingMediaCodec.getEvents());
        assertFalse(player.isPlaying());
    }

    /**
     * A decoder that starts but refuses the stream's frames is released, and the next one is
     * given the same first frame.
     *
     * <p>The API 37 arm64 emulator's hardware decoder does this: it refuses every buffer an app
     * queues to it, so a player that tried only that decoder ended at the first frame.</p>
     */
    @Test
    @Config(shadows = ShadowInputRefusingMediaCodec.class)
    public void aDecoderThatRefusesTheStreamIsReplacedByTheNext() throws Exception {
        listDecoder(SOFTWARE, /* softwareOnly= */ true);
        ShadowInputRefusingMediaCodec.refuse(HARDWARE);
        CountDownLatch ended = new CountDownLatch(1);
        VideoPlayer player = new VideoPlayer(surface, stream(
                header(640, 480, 0),
                data(new byte[] {0, 0, 0, 1, 0x67, 0x42}),
                data(new byte[] {1, 2, 3, 4})));
        player.setStreamEndListener(ended::countDown);

        player.start();

        assertTrue(ended.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("the software decoder plays the whole stream, its first frame included",
                Arrays.asList(
                        HARDWARE + " created", HARDWARE + " refused", HARDWARE + " released",
                        SOFTWARE + " created", SOFTWARE + " queued 6", SOFTWARE + " queued 4",
                        SOFTWARE + " released"),
                ShadowInputRefusingMediaCodec.getEvents());
    }

    /**
     * Hardware decoders are tried before software ones, whatever order the device lists them in.
     * Before API 29 the platform does not say which is which, so the platform's own decoders are
     * known by name.
     */
    @Test
    @Config(sdk = {28, 37}, shadows = ShadowInputRefusingMediaCodec.class)
    public void hardwareDecodersAreTriedBeforeSoftwareOnes() throws Exception {
        ShadowMediaCodecList.reset();
        listDecoder(SOFTWARE, /* softwareOnly= */ true);
        listDecoder(HARDWARE, /* softwareOnly= */ false);
        CountDownLatch ended = new CountDownLatch(1);
        VideoPlayer player = new VideoPlayer(surface, stream(
                header(640, 480, 0),
                data(new byte[] {1, 2, 3, 4})));
        player.setStreamEndListener(ended::countDown);

        player.start();

        assertTrue(ended.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(Arrays.asList(
                        HARDWARE + " created", HARDWARE + " queued 4", HARDWARE + " released"),
                ShadowInputRefusingMediaCodec.getEvents());
    }

    /** When every decoder refuses the stream, the stream ends and every decoder is released. */
    @Test
    @Config(shadows = ShadowInputRefusingMediaCodec.class)
    public void aStreamNoDecoderTakesEnds() throws Exception {
        listDecoder(SOFTWARE, /* softwareOnly= */ true);
        ShadowInputRefusingMediaCodec.refuse(HARDWARE);
        ShadowInputRefusingMediaCodec.refuse(SOFTWARE);
        CountDownLatch ended = new CountDownLatch(1);
        VideoPlayer player = new VideoPlayer(surface, stream(
                header(640, 480, 0),
                data(new byte[] {1, 2, 3, 4}),
                data(new byte[] {5, 6, 7, 8})));
        player.setStreamEndListener(ended::countDown);

        player.start();

        assertTrue("a stream nothing can decode has to end",
                ended.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertFalse(player.isPlaying());
        assertEquals(Arrays.asList(
                        HARDWARE + " created", HARDWARE + " refused", HARDWARE + " released",
                        SOFTWARE + " created", SOFTWARE + " refused", SOFTWARE + " released"),
                ShadowInputRefusingMediaCodec.getEvents());
    }

    /**
     * A player that no decoder can serve closes its stream, so what writes to it sees an error
     * instead of blocking on a pipe nobody reads, which would hold up whatever a transport sends
     * behind it.
     */
    @Test
    @Config(shadows = ShadowInputRefusingMediaCodec.class)
    public void aPlayerNoDecoderServesReleasesItsWriter() throws Exception {
        ShadowInputRefusingMediaCodec.refuse(HARDWARE);
        assertTheWriterSeesTheEnd(bytesOf(header(640, 480, 0), data(new byte[] {1, 2, 3, 4})));
    }

    /** So does a player that fails partway through a stream. */
    @Test
    public void aPlayerThatFailsMidStreamReleasesItsWriter() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(bytesOf(header(640, 480, 0), data(new byte[] {1, 2, 3, 4})));
        out.write(ByteBuffer.allocate(Integer.BYTES).putInt(-1).array());
        assertTheWriterSeesTheEnd(out.toByteArray());
    }

    /**
     * A player with no surface reads the stream all the same, and decodes what it read once a
     * surface comes: the configuration first, then the frames, none of them lost.
     */
    @Test
    @Config(shadows = ShadowInputRefusingMediaCodec.class)
    public void framesReadBeforeTheSurfaceAreDecodedOnceItComes() throws Exception {
        assertDecodedAfterTheSurfaceComes(
                Arrays.asList(
                        frame(6, MediaCodec.BUFFER_FLAG_CODEC_CONFIG),
                        frame(10, MediaCodec.BUFFER_FLAG_KEY_FRAME),
                        frame(4, 0)),
                Arrays.asList(6, 10, 4, 5));
    }

    /**
     * Without a surface, a player keeps only the frames from the last key frame on, which is all
     * a decoder needs to begin.
     */
    @Test
    @Config(shadows = ShadowInputRefusingMediaCodec.class)
    public void withoutASurfaceOnlyTheFramesFromTheLastKeyFrameAreKept() throws Exception {
        assertDecodedAfterTheSurfaceComes(
                Arrays.asList(
                        frame(6, MediaCodec.BUFFER_FLAG_CODEC_CONFIG),
                        frame(10, MediaCodec.BUFFER_FLAG_KEY_FRAME),
                        frame(4, 0),
                        frame(12, MediaCodec.BUFFER_FLAG_KEY_FRAME),
                        frame(3, 0)),
                Arrays.asList(6, 12, 3, 5));
    }

    /**
     * Past what it holds, a player with no surface drops its frames and starts again from the
     * next key frame, so a view that never gets a surface costs a bounded amount of memory and
     * never holds up the writer.
     */
    @Test
    @Config(shadows = ShadowInputRefusingMediaCodec.class)
    public void pastWhatItHoldsAPlayerWaitsForTheNextKeyFrame() throws Exception {
        List<VideoFrame> before = new ArrayList<>();
        before.add(frame(6, MediaCodec.BUFFER_FLAG_CODEC_CONFIG));
        before.add(frame(10, MediaCodec.BUFFER_FLAG_KEY_FRAME));
        int big = 1024 * 1024;
        for (int held = 0; held <= VideoPlayer.MAX_HELD_BYTES; held += big) {
            before.add(frame(big, 0));
        }
        // Its key frame was dropped, so it is too.
        before.add(frame(7, 0));
        before.add(frame(12, MediaCodec.BUFFER_FLAG_KEY_FRAME));
        before.add(frame(3, 0));

        assertDecodedAfterTheSurfaceComes(before, Arrays.asList(6, 12, 3, 5));
    }

    /** A surface handed over after the player stopped is released, as is a second one. */
    @Test
    public void aSurfaceThePlayerCannotUseIsReleased() {
        VideoPlayer first = new VideoPlayer(stream(header(320, 240, 0)));
        Surface kept = new Surface(surfaceTexture);
        Surface extra = new Surface(surfaceTexture);
        first.setSurface(kept);
        first.setSurface(extra);
        assertTrue("the first surface is the player's", kept.isValid());
        assertFalse("a second one is released", extra.isValid());
        first.stop();
        assertFalse("stopping releases the player's surface", kept.isValid());

        Surface late = new Surface(surfaceTexture);
        first.setSurface(late);
        assertFalse("one handed over after the player stopped is released", late.isValid());
    }

    /**
     * Writes a header and these frames to a player with no surface, waits until it has read them,
     * then gives it a surface and one more frame of 5 bytes, and checks the sizes the decoder was
     * given, in order.
     */
    private void assertDecodedAfterTheSurfaceComes(List<VideoFrame> before, List<Integer> decoded)
            throws Exception {
        Pipe pipe = Pipe.open();
        CountingInputStream reading = new CountingInputStream(
                Channels.newInputStream(pipe.source()));
        OutputStream writing = Channels.newOutputStream(pipe.sink());
        CountDownLatch ended = new CountDownLatch(1);
        VideoPlayer player = new VideoPlayer(reading);
        player.setStreamEndListener(ended::countDown);
        player.start();
        AtomicReference<IOException> writeError = new AtomicReference<>();
        List<VideoFrame> frames = new ArrayList<>();
        frames.add(header(640, 480, 0));
        frames.addAll(before);
        byte[] bytes = bytesOf(frames.toArray(new VideoFrame[0]));
        // Written from its own thread: more than the pipe buffers gets through only as it is read.
        Thread writer = new Thread(() -> {
            try {
                writing.write(bytes);
            } catch (IOException e) {
                writeError.set(e);
            }
        }, "Transport");
        writer.setDaemon(true);
        writer.start();
        try {
            reading.awaitRead(bytes.length);
            assertNull(writeError.get());
            assertEquals("nothing is decoded without a surface", new ArrayList<String>(),
                    ShadowInputRefusingMediaCodec.getEvents());

            player.setSurface(surface);
            writing.write(bytesOf(frame(5, 0)));
            writing.close();
            assertTrue(ended.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            pipe.sink().close();
            pipe.source().close();
        }

        List<String> events = new ArrayList<>();
        events.add(HARDWARE + " created");
        for (int size : decoded) {
            events.add(HARDWARE + " queued " + size);
        }
        events.add(HARDWARE + " released");
        assertEquals(events, ShadowInputRefusingMediaCodec.getEvents());
    }

    /** Counts what is read through it, so a test can wait until a player has read a stretch. */
    private static final class CountingInputStream extends FilterInputStream {
        /** The bytes read so far. */
        private final AtomicLong mRead = new AtomicLong();

        CountingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0) {
                mRead.incrementAndGet();
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = super.read(buffer, offset, length);
            if (read > 0) {
                mRead.addAndGet(read);
            }
            return read;
        }

        /** Waits until this many bytes have been read. */
        void awaitRead(long bytes) throws InterruptedException {
            long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
            while (mRead.get() < bytes) {
                assertTrue("the player read " + mRead.get() + " of " + bytes + " bytes",
                        System.currentTimeMillis() < deadline);
                Thread.sleep(5);
            }
        }
    }

    /**
     * Plays a pipe whose writer sends these bytes and then data frames for as long as it can, as
     * a transport does, and checks that the writer is stopped by an error once the player ends.
     *
     * <p>The pipe is the operating system's, like the one a transport hands an app, so only the
     * player closing it releases the writer. A java.io pipe would fail the writer anyway once the
     * player's thread had died, whether or not the player closed it.</p>
     */
    private void assertTheWriterSeesTheEnd(byte[] start) throws Exception {
        Pipe pipe = Pipe.open();
        InputStream reading = Channels.newInputStream(pipe.source());
        OutputStream writing = Channels.newOutputStream(pipe.sink());
        AtomicReference<IOException> writeError = new AtomicReference<>();
        Thread writer = new Thread(() -> {
            byte[] frame = bytesOf(data(new byte[600]));
            try {
                writing.write(start);
                while (true) {
                    writing.write(frame);
                }
            } catch (IOException e) {
                writeError.set(e);
            }
        }, "Transport");
        // A writer that is never released must not keep the test run alive.
        writer.setDaemon(true);
        CountDownLatch ended = new CountDownLatch(1);
        VideoPlayer player = new VideoPlayer(surface, reading);
        player.setStreamEndListener(ended::countDown);

        writer.start();
        player.start();

        assertTrue(ended.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        writer.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        try {
            assertFalse("the writer is still blocked on a pipe nobody reads", writer.isAlive());
            assertNotNull(writeError.get());
        } finally {
            pipe.sink().close();
            pipe.source().close();
        }
    }

    /**
     * Lists an H.264 decoder that passes its input through: the bytes in are the bytes out, which
     * is all the player needs of it. What the player does with them is the surface's business,
     * not this test's.
     */
    private static void listDecoder(String name, boolean softwareOnly) {
        StreamFixtures.listDecoder(name, softwareOnly);
    }

    private static VideoFrame header(int width, int height, int orientation) {
        return new VideoFrame.Builder(VideoFrame.Type.HEADER)
                .width(width)
                .height(height)
                .orientation(orientation)
                .flipped(false)
                .bitRate(1_000_000)
                .frameRate(30)
                .iframeInterval(1)
                .build();
    }

    /** A data frame of this many bytes, with the encoder's buffer flags. */
    private static VideoFrame frame(int size, int flags) {
        return new VideoFrame.Builder(VideoFrame.Type.DATA)
                .data(new byte[size])
                .presentationTimeUs(0)
                .flags(flags)
                .build();
    }

    private static VideoFrame data(byte[] bytes) {
        return new VideoFrame.Builder(VideoFrame.Type.DATA)
                .data(bytes)
                .presentationTimeUs(0)
                .flags(MediaCodec.BUFFER_FLAG_KEY_FRAME)
                .build();
    }

    /** The wire format: each frame length-prefixed, exactly as the recorder writes it. */
    private static InputStream stream(VideoFrame... frames) {
        return new ByteArrayInputStream(bytesOf(frames));
    }

    private static byte[] bytesOf(VideoFrame... frames) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            for (VideoFrame frame : frames) {
                byte[] bytes = frame.asBytes();
                out.write(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
                out.write(bytes);
            }
        } catch (IOException error) {
            throw new AssertionError(error);
        }
        return out.toByteArray();
    }

}
