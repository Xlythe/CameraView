package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.content.Context;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.view.TextureView;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.annotation.Nullable;

import com.xlythe.view.camera.shadow.ShadowInputRefusingMediaCodec;
import com.xlythe.view.camera.stream.StreamFixtures;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowMediaCodec;
import org.robolectric.shadows.ShadowMediaCodecList;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.Pipe;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * VideoView playing a stream while its TextureView has no surface.
 *
 * <p>Off a device a TextureView never gets a surface, just as on a device one that nothing lays
 * out never does. A stream that nothing reads holds up whatever writes it, and a transport
 * behind it stops sending anything else.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class VideoViewWithoutASurfaceTest {
    /** How long the view gets to read what was written. */
    private static final long TIMEOUT_SECONDS = 5;

    /** The size the view is laid out at. */
    private static final int WIDTH = 640;
    private static final int HEIGHT = 480;

    /** More than any pipe buffers, and more than a player holds, so only reading gets it through. */
    private static final int STREAM_BYTES = 16 * 1024 * 1024;

    /** The decoder the device lists. */
    private static final String DECODER = "c2.vendor.avc.decoder";

    /** The window the view is put in. */
    private Activity activity;

    /** The view under test, once the test has made it. */
    @Nullable private VideoView videoView;

    @Before
    public void setUp() {
        ShadowInputRefusingMediaCodec.reset();
        ShadowMediaCodecList.reset();
        activity = Robolectric.buildActivity(Activity.class).setup().get();
    }

    @After
    public void tearDown() {
        if (videoView != null) {
            // Detaching releases the players and closes the stream they read.
            ((ViewGroup) videoView.getParent()).removeView(videoView);
            idle();
        }
        ShadowMediaCodec.clearCodecs();
        ShadowMediaCodecList.reset();
    }

    /**
     * A stream played while the view has no surface is read all the same, so what writes it is
     * not held up waiting for a surface that may never come.
     */
    @Test
    public void aStreamPlayedWithoutASurfaceIsStillRead() throws Exception {
        videoView = new VideoView(activity);
        activity.setContentView(videoView, new ViewGroup.LayoutParams(WIDTH, HEIGHT));
        idle();
        Pipe pipe = Pipe.open();
        AtomicReference<IOException> writeError = new AtomicReference<>();
        Thread writer = new Thread(() -> {
            try (OutputStream out = Channels.newOutputStream(pipe.sink())) {
                out.write(StreamFixtures.header(WIDTH, HEIGHT));
                out.write(StreamFixtures.frame(1_000, MediaCodec.BUFFER_FLAG_KEY_FRAME));
                byte[] delta = StreamFixtures.frame(64 * 1024, 0);
                for (int written = 0; written < STREAM_BYTES; written += delta.length) {
                    out.write(delta);
                }
            } catch (IOException e) {
                writeError.set(e);
            }
        }, "Transport");
        // A writer that is never released must not keep the test run alive.
        writer.setDaemon(true);
        writer.start();

        videoView.setStream(new VideoStream.Builder()
                .withVideoStream(Channels.newInputStream(pipe.source()))
                .build());
        videoView.play();
        idle();
        writer.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));

        try {
            assertFalse("the view has no surface", textureOf(videoView).isAvailable());
            assertFalse("nothing read the stream, so its writer is still blocked",
                    writer.isAlive());
            assertNull(writeError.get());
        } finally {
            pipe.sink().close();
            pipe.source().close();
        }
    }

    /**
     * A stream set while the parent holds back layout, as MotionLayout does during a transition,
     * gets a TextureView the size of the view. A device draws it and gives it a surface; one with
     * no size is never drawn, and never gets one.
     */
    @Test
    public void aStreamSetWhileTheParentHoldsBackLayoutGetsATextureTheSizeOfTheView() {
        LayoutHoldingFrame parent = new LayoutHoldingFrame(activity);
        videoView = new VideoView(activity);
        videoView.setPadding(10, 20, 30, 40);
        parent.addView(videoView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        activity.setContentView(parent, new ViewGroup.LayoutParams(WIDTH, HEIGHT));
        idle();
        assertEquals("the view is laid out", WIDTH, videoView.getWidth());

        parent.holding = true;
        videoView.setStream(new VideoStream.Builder()
                .withVideoStream(new ByteArrayInputStream(new byte[0]))
                .build());
        idle();

        TextureView texture = textureOf(videoView);
        assertEquals("inside the padding, as the next layout pass would put it",
                Arrays.asList(10, 20, WIDTH - 30, HEIGHT - 40),
                Arrays.asList(texture.getLeft(), texture.getTop(), texture.getRight(),
                        texture.getBottom()));
    }

    /** The surface that comes after play() is the one the stream is decoded onto. */
    @Test
    @Config(shadows = ShadowInputRefusingMediaCodec.class)
    public void aSurfaceThatComesAfterPlayIsDecodedOnto() throws Exception {
        StreamFixtures.listDecoder(DECODER, /* softwareOnly= */ false);
        videoView = new VideoView(activity);
        activity.setContentView(videoView, new ViewGroup.LayoutParams(WIDTH, HEIGHT));
        idle();
        Pipe pipe = Pipe.open();
        OutputStream out = Channels.newOutputStream(pipe.sink());
        videoView.setStream(new VideoStream.Builder()
                .withVideoStream(Channels.newInputStream(pipe.source()))
                .build());
        videoView.play();
        out.write(StreamFixtures.header(WIDTH, HEIGHT));
        out.write(StreamFixtures.frame(6, MediaCodec.BUFFER_FLAG_CODEC_CONFIG));
        out.write(StreamFixtures.frame(10, MediaCodec.BUFFER_FLAG_KEY_FRAME));
        SurfaceTexture surfaceTexture = new SurfaceTexture(0);
        try {
            videoView.onSurfaceTextureAvailable(surfaceTexture, WIDTH, HEIGHT);
            out.write(StreamFixtures.frame(4, 0));
            out.close();
            awaitEvent(DECODER + " released");

            assertEquals("the configuration first, then every frame, none lost waiting",
                    Arrays.asList(DECODER + " created", DECODER + " queued 6",
                            DECODER + " queued 10", DECODER + " queued 4",
                            DECODER + " released"),
                    ShadowInputRefusingMediaCodec.getEvents());
        } finally {
            pipe.source().close();
            surfaceTexture.release();
        }
    }

    /** Waits, idling the main looper, until a codec has done this. */
    private static void awaitEvent(String event) throws InterruptedException {
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (!ShadowInputRefusingMediaCodec.getEvents().contains(event)) {
            assertTrue("no " + event + " in " + ShadowInputRefusingMediaCodec.getEvents(),
                    System.currentTimeMillis() < deadline);
            idle();
            Thread.sleep(10);
        }
    }

    /** The view's TextureView. */
    private static TextureView textureOf(VideoView view) {
        for (int i = 0; i < view.getChildCount(); i++) {
            if (view.getChildAt(i) instanceof TextureView) {
                return (TextureView) view.getChildAt(i);
            }
        }
        throw new AssertionError("the view made no TextureView");
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }

    /** A parent that drops layout requests while it holds, as MotionLayout does in a transition. */
    private static final class LayoutHoldingFrame extends FrameLayout {
        /** Whether layout requests are dropped. */
        boolean holding;

        LayoutHoldingFrame(Context context) {
            super(context);
        }

        @Override
        public void requestLayout() {
            if (!holding) {
                super.requestLayout();
            }
        }
    }
}
