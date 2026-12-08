package com.xlythe.view.camera.stream;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.graphics.ImageFormat;
import android.media.Image;
import android.media.ImageReader;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.PipedInputStream;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A live stream from this device's real encoder, played by {@link VideoPlayer} through whichever
 * decoder it settles on, onto a surface the test reads back.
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
        HandlerThread readerThread = new HandlerThread("VideoPlayerDeviceTest");
        readerThread.start();
        ImageReader reader = ImageReader.newInstance(WIDTH, HEIGHT, ImageFormat.YUV_420_888, 4);
        CountDownLatch shown = new CountDownLatch(FRAMES);
        AtomicInteger frames = new AtomicInteger();
        AtomicInteger firstLuma = new AtomicInteger(-1);
        reader.setOnImageAvailableListener(r -> {
            Image image = r.acquireLatestImage();
            if (image == null) {
                return;
            }
            try {
                if (frames.getAndIncrement() == 0) {
                    firstLuma.set(meanLuma(image));
                }
                shown.countDown();
            } finally {
                image.close();
            }
        }, new Handler(readerThread.getLooper()));

        PipedInputStream pipe = new PipedInputStream(1024 * 1024);
        VideoRecorder recorder = new VideoRecorder(new GreyCamera(),
                new LossyPipedOutputStream(pipe, 256 * 1024));
        recorder.setBitRate(1_000_000);
        recorder.setFrameRate(FPS);
        recorder.setIFrameInterval(1);

        VideoPlayer player = new VideoPlayer(reader.getSurface(), pipe);
        CountDownLatch ended = new CountDownLatch(1);
        player.setStreamEndListener(ended::countDown);
        player.start();
        recorder.start();
        boolean played;
        boolean endedEarly;
        try {
            played = shown.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            endedEarly = ended.getCount() == 0;
        } finally {
            recorder.stop();
            player.stop();
            reader.close();
            readerThread.quitSafely();
        }

        String result = String.format(Locale.US, "%d pictures shown, first luma %d, %s",
                frames.get(), firstLuma.get(),
                endedEarly ? "the stream ended early" : "the stream played until stopped");
        Log.i(TAG, result);
        assertFalse("the player ended the stream before it was stopped: " + result, endedEarly);
        assertTrue("the player showed too few pictures: " + result, played);
        // Mid-grey is luma 126 in video range; black would be 16, and a buffer the decoder never
        // wrote is usually 0.
        assertNear("the first picture is the grey that was drawn: " + result, 126,
                firstLuma.get(), 40);
    }

    /** The average luma of a picture, sampled every fourth pixel of every fourth row. */
    private static int meanLuma(Image image) {
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        long sum = 0;
        int count = 0;
        for (int y = 0; y < image.getHeight(); y += 4) {
            for (int x = 0; x < image.getWidth(); x += 4) {
                int offset = y * rowStride + x * pixelStride;
                if (offset < buffer.limit()) {
                    sum += buffer.get(offset) & 0xff;
                    count++;
                }
            }
        }
        return count == 0 ? -1 : (int) (sum / count);
    }

    /** Asserts a value is within a tolerance of what was expected. */
    private static void assertNear(String message, int expected, int actual, int tolerance) {
        assertTrue(message, Math.abs(expected - actual) <= tolerance);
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
