package com.xlythe.view.camera.stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;

import com.xlythe.view.camera.VideoStream;
import com.xlythe.view.camera.VideoView;
import com.xlythe.view.camera.viewer.ViewerTestActivity;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A live stream from this device's real encoder, played by {@link VideoPlayer} through whichever
 * decoder it settles on, onto a SurfaceTexture as VideoView's TextureView gives it.
 *
 * <p>The camera is replaced by a surface drawn with a mid-grey picture and a moving white square,
 * so no camera is needed and the first decoded picture has a known brightness. A decoder that
 * takes the stream's configuration but not its frames ends the stream at its first frame, which
 * the test sees as no pictures and an early end.</p>
 */
@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 21)
public class VideoPlayerDeviceTest {
    private static final String TAG = "VideoPlayerDeviceTest";

    /** The size the synthetic camera draws at. */
    private static final int WIDTH = 640;
    private static final int HEIGHT = 480;

    /** The rate it draws at. */
    private static final int FPS = 30;

    /** Pictures the player has to show for the stream to count as playing: a second's worth. */
    private static final int FRAMES = FPS;

    /** How long a slow emulator gets to show them. */
    private static final long TIMEOUT_SECONDS = 15;

    @Test
    public void aLiveStreamPlays() throws Exception {
        Screen screen = new Screen();
        Surface surface = screen.start();

        PipedInputStream pipe = new PipedInputStream(1024 * 1024);
        VideoRecorder recorder = new VideoRecorder(new GreyCamera(),
                new LossyPipedOutputStream(pipe, 256 * 1024));
        recorder.setBitRate(1_000_000);
        recorder.setFrameRate(FPS);
        recorder.setIFrameInterval(1);

        VideoPlayer player = new VideoPlayer(surface, pipe);
        CountDownLatch ended = new CountDownLatch(1);
        player.setStreamEndListener(ended::countDown);
        player.start();
        recorder.start();
        boolean played;
        boolean endedEarly;
        try {
            played = screen.shown.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            endedEarly = ended.getCount() == 0;
        } finally {
            recorder.stop();
            player.stop();
            screen.stop();
        }

        String result = String.format(Locale.US, "%d pictures shown, first luma %d, %s",
                screen.frames.get(), screen.firstLuma.get(),
                endedEarly ? "the stream ended early" : "the stream played until stopped");
        Log.i(TAG, result);
        assertFalse("the player ended the stream before it was stopped: " + result, endedEarly);
        assertTrue("the player showed too few pictures: " + result, played);
        // Mid-grey is 128 of 255; black would be 0, and green is what an unwritten buffer shows.
        assertNear("the first picture is the grey that was drawn: " + result, 128,
                screen.firstLuma.get(), 40);
    }

    /**
     * A player with no surface yet reads a live stream all the same, so the encoder writing it is
     * never held up. Once a surface comes, it plays from the frames it held: a clean picture, as
     * a decoder that began at a key frame shows, not one fed frames whose reference it never saw.
     */
    @Test
    public void aStreamReadBeforeItsSurfaceComesPlaysOnceItDoes() throws Exception {
        Screen screen = new Screen();
        Surface surface = screen.start();

        // A grey picture encodes to a few hundred bytes a frame, so the pipe is smaller than three
        // seconds of stream by far, and an encoder nobody reads from blocks as soon as it fills.
        int pipeBytes = 1024;
        PipedInputStream pipe = new PipedInputStream(pipeBytes);
        CountingInputStream reading = new CountingInputStream(pipe);
        VideoRecorder recorder = new VideoRecorder(new GreyCamera(), new PipedOutputStream(pipe));
        recorder.setBitRate(1_000_000);
        recorder.setFrameRate(FPS);
        recorder.setIFrameInterval(1);

        VideoPlayer player = new VideoPlayer(reading);
        CountDownLatch ended = new CountDownLatch(1);
        player.setStreamEndListener(ended::countDown);
        player.start();
        recorder.start();
        long readWithoutASurface;
        int shownWithoutASurface;
        boolean played;
        boolean endedEarly;
        try {
            SystemClock.sleep(3_000);
            readWithoutASurface = reading.read.get();
            shownWithoutASurface = screen.frames.get();
            player.setSurface(surface);
            played = screen.shown.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            endedEarly = ended.getCount() == 0;
        } finally {
            recorder.stop();
            player.stop();
            screen.stop();
        }

        String result = String.format(Locale.US,
                "%d bytes read in 3 s without a surface, then %d pictures shown, first luma %d, %s",
                readWithoutASurface, screen.frames.get(), screen.firstLuma.get(),
                endedEarly ? "the stream ended early" : "the stream played until stopped");
        Log.i(TAG, result);
        assertTrue("the player did not read the stream without a surface: " + result,
                readWithoutASurface > 4L * pipeBytes);
        assertEquals("nothing is shown without a surface", 0, shownWithoutASurface);
        assertFalse("the player ended the stream before it was stopped: " + result, endedEarly);
        assertTrue("the player showed too few pictures: " + result, played);
        assertNear("the first picture is the grey that was drawn: " + result, 128,
                screen.firstLuma.get(), 40);
    }

    /**
     * A VideoView given a stream while its parent holds back layout, as MotionLayout does during
     * a transition, still gets a surface and shows the stream.
     */
    @Test
    public void aVideoViewShowsAStreamSetWhileItsParentHoldsBackLayout() throws Exception {
        try (ActivityScenario<ViewerTestActivity> scenario =
                ActivityScenario.launch(ViewerTestActivity.class)) {
            AtomicReference<LayoutHoldingFrame> parent = new AtomicReference<>();
            AtomicReference<VideoView> view = new AtomicReference<>();
            scenario.onActivity(activity -> {
                LayoutHoldingFrame frame = new LayoutHoldingFrame(activity);
                VideoView videoView = new VideoView(activity);
                frame.addView(videoView, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                ((ViewGroup) activity.findViewById(android.R.id.content)).addView(frame,
                        new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT));
                parent.set(frame);
                view.set(videoView);
            });
            long deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(5);
            AtomicInteger width = new AtomicInteger();
            while (width.get() == 0 && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(20);
                scenario.onActivity(activity -> width.set(view.get().getWidth()));
            }
            assertTrue("the view was never laid out", width.get() > 0);

            PipedInputStream pipe = new PipedInputStream(1024 * 1024);
            VideoRecorder recorder = new VideoRecorder(new GreyCamera(),
                    new LossyPipedOutputStream(pipe, 256 * 1024));
            recorder.setBitRate(1_000_000);
            recorder.setFrameRate(FPS);
            recorder.setIFrameInterval(1);
            scenario.onActivity(activity -> {
                parent.get().holding = true;
                view.get().setStream(new VideoStream.Builder().withVideoStream(pipe).build());
                view.get().play();
            });
            recorder.start();
            int frames = 0;
            boolean available = false;
            int luma = -1;
            try {
                long last = 0;
                AtomicReference<TextureView> texture = new AtomicReference<>();
                AtomicLong timestamp = new AtomicLong();
                deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
                while (frames < FRAMES && SystemClock.elapsedRealtime() < deadline) {
                    scenario.onActivity(activity -> {
                        texture.set(textureOf(view.get()));
                        SurfaceTexture surfaceTexture = texture.get() == null
                                ? null : texture.get().getSurfaceTexture();
                        timestamp.set(surfaceTexture == null ? -1 : surfaceTexture.getTimestamp());
                    });
                    available |= timestamp.get() >= 0;
                    if (timestamp.get() > 0 && timestamp.get() != last) {
                        frames++;
                        last = timestamp.get();
                    }
                    SystemClock.sleep(5);
                }
                AtomicInteger shownLuma = new AtomicInteger(-1);
                scenario.onActivity(activity -> {
                    TextureView textureView = textureOf(view.get());
                    Bitmap bitmap = textureView == null || !textureView.isAvailable()
                            ? null : textureView.getBitmap(64, 48);
                    shownLuma.set(bitmap == null ? -1 : averageLuma(bitmap));
                });
                luma = shownLuma.get();
            } finally {
                recorder.stop();
                scenario.onActivity(activity -> {
                    parent.get().holding = false;
                    ((ViewGroup) parent.get().getParent()).removeView(parent.get());
                });
            }

            String result = String.format(Locale.US, "surface %b, %d frames shown, luma %d",
                    available, frames, luma);
            Log.i(TAG, result);
            assertTrue("the view's TextureView never got a surface: " + result, available);
            assertTrue("the view showed too few frames: " + result, frames >= FRAMES);
            assertNear("the view shows the grey that was drawn: " + result, 128, luma, 40);
        }
    }

    /** The view's TextureView, or null if it has none. */
    @Nullable
    private static TextureView textureOf(VideoView view) {
        for (int i = 0; i < view.getChildCount(); i++) {
            if (view.getChildAt(i) instanceof TextureView) {
                return (TextureView) view.getChildAt(i);
            }
        }
        return null;
    }

    /** The average luma of a picture, 0 to 255. */
    private static int averageLuma(Bitmap bitmap) {
        long sum = 0;
        for (int y = 0; y < bitmap.getHeight(); y++) {
            for (int x = 0; x < bitmap.getWidth(); x++) {
                int pixel = bitmap.getPixel(x, y);
                sum += (299 * ((pixel >> 16) & 0xff) + 587 * ((pixel >> 8) & 0xff)
                        + 114 * (pixel & 0xff)) / 1000;
            }
        }
        return (int) (sum / ((long) bitmap.getWidth() * bitmap.getHeight()));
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

    /** Counts what is read through it. */
    private static final class CountingInputStream extends FilterInputStream {
        /** The bytes read so far. */
        final AtomicLong read = new AtomicLong();

        CountingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0) {
                read.incrementAndGet();
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int count = super.read(buffer, offset, length);
            if (count > 0) {
                read.addAndGet(count);
            }
            return count;
        }
    }

    /** Asserts a value is within a tolerance of what was expected. */
    private static void assertNear(String message, int expected, int actual, int tolerance) {
        assertTrue(message, Math.abs(expected - actual) <= tolerance);
    }

    /**
     * Where the player draws: a SurfaceTexture, read on its own GL thread. It counts the pictures
     * and keeps the first one's brightness, sampled through the GPU the way a view draws it, so
     * whatever buffer format the decoder picks can be read.
     */
    private static final class Screen implements SurfaceTexture.OnFrameAvailableListener {
        /** The size the first picture is drawn at to be read back. */
        private static final int READ_WIDTH = 64;
        private static final int READ_HEIGHT = 48;

        private static final String VERTEX =
                "attribute vec4 aPosition;\n"
                + "uniform mat4 uTexMatrix;\n"
                + "varying vec2 vTexCoord;\n"
                + "void main() {\n"
                + "  gl_Position = aPosition;\n"
                + "  vTexCoord = (uTexMatrix * vec4((aPosition.xy + 1.0) * 0.5, 0.0, 1.0)).xy;\n"
                + "}\n";

        private static final String FRAGMENT =
                "#extension GL_OES_EGL_image_external : require\n"
                + "precision mediump float;\n"
                + "uniform samplerExternalOES uTexture;\n"
                + "varying vec2 vTexCoord;\n"
                + "void main() {\n"
                + "  gl_FragColor = vec4(texture2D(uTexture, vTexCoord).rgb, 1.0);\n"
                + "}\n";

        /** Pictures still to show before the stream counts as playing. */
        final CountDownLatch shown = new CountDownLatch(FRAMES);

        /** Pictures shown so far. */
        final AtomicInteger frames = new AtomicInteger();

        /** The first picture's average luma, 0 to 255, or -1 before it arrives. */
        final AtomicInteger firstLuma = new AtomicInteger(-1);

        /** The thread the GL context is current on, which also hears of each picture. */
        private final HandlerThread mThread = new HandlerThread("Screen");

        /** The GL objects, made and used only on {@link #mThread}. */
        private EGLDisplay mDisplay;
        private EGLContext mContext;
        private EGLSurface mPbuffer;
        private int mTexture;
        private SurfaceTexture mSurfaceTexture;

        /** Whether the texture has been released, after which pictures still queued are ignored. */
        private boolean mReleased;

        /** Sets up the GL context and the texture, and returns the surface to draw to. */
        Surface start() throws InterruptedException {
            mThread.start();
            Handler handler = new Handler(mThread.getLooper());
            CountDownLatch ready = new CountDownLatch(1);
            handler.post(() -> {
                setUp();
                mSurfaceTexture = new SurfaceTexture(mTexture);
                mSurfaceTexture.setDefaultBufferSize(WIDTH, HEIGHT);
                mSurfaceTexture.setOnFrameAvailableListener(this, handler);
                ready.countDown();
            });
            assertTrue("the GL thread did not start", ready.await(5, TimeUnit.SECONDS));
            return new Surface(mSurfaceTexture);
        }

        @Override
        public void onFrameAvailable(SurfaceTexture surfaceTexture) {
            if (mReleased) {
                return;
            }
            surfaceTexture.updateTexImage();
            if (frames.getAndIncrement() == 0) {
                firstLuma.set(readLuma(surfaceTexture));
            }
            shown.countDown();
        }

        /** Releases the texture and the GL context. */
        void stop() throws InterruptedException {
            Handler handler = new Handler(mThread.getLooper());
            CountDownLatch done = new CountDownLatch(1);
            handler.post(() -> {
                mReleased = true;
                mSurfaceTexture.release();
                EGL14.eglMakeCurrent(mDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT);
                EGL14.eglDestroySurface(mDisplay, mPbuffer);
                EGL14.eglDestroyContext(mDisplay, mContext);
                EGL14.eglReleaseThread();
                done.countDown();
            });
            done.await(5, TimeUnit.SECONDS);
            mThread.quitSafely();
        }

        private void setUp() {
            mDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] version = new int[2];
            EGL14.eglInitialize(mDisplay, version, 0, version, 1);
            EGLConfig[] configs = new EGLConfig[1];
            int[] count = new int[1];
            EGL14.eglChooseConfig(mDisplay, new int[] {
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE}, 0, configs, 0,
                    1, count, 0);
            mContext = EGL14.eglCreateContext(mDisplay, configs[0], EGL14.EGL_NO_CONTEXT,
                    new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            mPbuffer = EGL14.eglCreatePbufferSurface(mDisplay, configs[0], new int[] {
                    EGL14.EGL_WIDTH, READ_WIDTH, EGL14.EGL_HEIGHT, READ_HEIGHT, EGL14.EGL_NONE}, 0);
            EGL14.eglMakeCurrent(mDisplay, mPbuffer, mPbuffer, mContext);
            int[] names = new int[1];
            GLES20.glGenTextures(1, names, 0);
            mTexture = names[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTexture);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        }

        /** Draws the current picture small and returns its average luma, 0 to 255. */
        private int readLuma(SurfaceTexture surfaceTexture) {
            float[] texMatrix = new float[16];
            surfaceTexture.getTransformMatrix(texMatrix);
            int program = link();
            GLES20.glViewport(0, 0, READ_WIDTH, READ_HEIGHT);
            GLES20.glUseProgram(program);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTexMatrix"), 1,
                    false, texMatrix, 0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTexture);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uTexture"), 0);
            FloatBuffer quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder())
                    .asFloatBuffer().put(new float[] {-1, -1, 1, -1, -1, 1, 1, 1});
            quad.position(0);
            int position = GLES20.glGetAttribLocation(program, "aPosition");
            GLES20.glEnableVertexAttribArray(position);
            GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 8, quad);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(position);
            ByteBuffer pixels = ByteBuffer.allocateDirect(READ_WIDTH * READ_HEIGHT * 4);
            GLES20.glReadPixels(0, 0, READ_WIDTH, READ_HEIGHT, GLES20.GL_RGBA,
                    GLES20.GL_UNSIGNED_BYTE, pixels);
            GLES20.glDeleteProgram(program);
            long sum = 0;
            for (int i = 0; i < READ_WIDTH * READ_HEIGHT; i++) {
                int r = pixels.get(i * 4) & 0xff;
                int g = pixels.get(i * 4 + 1) & 0xff;
                int b = pixels.get(i * 4 + 2) & 0xff;
                sum += (299 * r + 587 * g + 114 * b) / 1000;
            }
            return (int) (sum / (READ_WIDTH * READ_HEIGHT));
        }

        private static int link() {
            int program = GLES20.glCreateProgram();
            GLES20.glAttachShader(program, compile(GLES20.GL_VERTEX_SHADER, VERTEX));
            GLES20.glAttachShader(program, compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT));
            GLES20.glLinkProgram(program);
            int[] linked = new int[1];
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
            if (linked[0] != GLES20.GL_TRUE) {
                Log.e(TAG, "Unable to link: " + GLES20.glGetProgramInfoLog(program));
            }
            return program;
        }

        private static int compile(int type, String source) {
            int shader = GLES20.glCreateShader(type);
            GLES20.glShaderSource(shader, source);
            GLES20.glCompileShader(shader);
            int[] compiled = new int[1];
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
            if (compiled[0] != GLES20.GL_TRUE) {
                Log.e(TAG, "Unable to compile: " + GLES20.glGetShaderInfoLog(shader));
            }
            return shader;
        }
    }

    /**
     * Stands in for a camera: a mid-grey picture with a white square moving across it, drawn at
     * {@link #FPS} with its own EGL context, as a camera backend's renderer does.
     */
    private static final class GreyCamera implements VideoRecorder.Canvas {
        /** The square's side, in pixels. */
        private static final int SQUARE = 32;

        /** The thread drawing, while a surface is attached. */
        private volatile Thread mThread;

        /** Whether to keep drawing. */
        private volatile boolean mRunning;

        @Override
        public void attachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {
            mRunning = true;
            Thread thread = new Thread(() -> draw(surfaceProvider), "GreyCamera");
            mThread = thread;
            thread.start();
        }

        private void draw(VideoRecorder.SurfaceProvider surfaceProvider) {
            Surface surface;
            try {
                surface = surfaceProvider.getSurface(WIDTH, HEIGHT, 0, false);
            } catch (RuntimeException e) {
                Log.w(TAG, "No surface", e);
                return;
            }
            EGLDisplay display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] version = new int[2];
            EGL14.eglInitialize(display, version, 0, version, 1);
            int[] attributes = {
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] count = new int[1];
            EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0);
            EGLContext context = EGL14.eglCreateContext(display, configs[0],
                    EGL14.EGL_NO_CONTEXT, new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                            EGL14.EGL_NONE}, 0);
            EGLSurface window = EGL14.eglCreateWindowSurface(display, configs[0], surface,
                    new int[] {EGL14.EGL_NONE}, 0);
            EGL14.eglMakeCurrent(display, window, window, context);
            long frame = 0;
            long start = SystemClock.elapsedRealtime();
            try {
                while (mRunning) {
                    GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
                    GLES20.glClearColor(0.5f, 0.5f, 0.5f, 1);
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                    GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
                    GLES20.glScissor((int) (frame * 8 % (WIDTH - SQUARE)), HEIGHT / 2, SQUARE,
                            SQUARE);
                    GLES20.glClearColor(1, 1, 1, 1);
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                    EGLExt.eglPresentationTimeANDROID(display, window,
                            SystemClock.elapsedRealtimeNanos());
                    if (!EGL14.eglSwapBuffers(display, window)) {
                        // The encoder behind the surface has gone.
                        return;
                    }
                    frame++;
                    long wait = start + frame * 1000 / FPS - SystemClock.elapsedRealtime();
                    if (wait > 0) {
                        SystemClock.sleep(wait);
                    }
                }
            } finally {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT);
                EGL14.eglDestroySurface(display, window);
                EGL14.eglDestroyContext(display, context);
                EGL14.eglReleaseThread();
            }
        }

        @Override
        public void detachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {
            mRunning = false;
            Thread thread = mThread;
            if (thread != null) {
                try {
                    thread.join(2_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
