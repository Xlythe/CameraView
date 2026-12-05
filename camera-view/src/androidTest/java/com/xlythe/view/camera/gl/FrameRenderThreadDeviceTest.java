package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertTrue;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;

import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The renderer on a real GPU, with an encoder that has stopped taking frames.
 *
 * <p>An encoder that falls behind keeps the buffers it was given. If the renderer waited for one
 * back, everything it draws would stop with it: the preview, and the camera's own buffers, which
 * the renderer frees by drawing them.</p>
 *
 * <p>The stalled encoder is a real one whose output is never read. The platform encoders before
 * Android 10 then stop taking input; the codecs since go on taking it, so there the test passes
 * either way. An {@link ImageReader} that is never read would not do: a reader the app controls
 * lets the writer drop frames rather than wait, which an encoder's input does not. Nor would an
 * encoder that has not started: it holds the renderer whatever the swap interval.</p>
 */
@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 21)
public final class FrameRenderThreadDeviceTest {
    private static final String TAG = "FrameRenderThreadTest";

    /** The size of the camera frames fed in, and of both outputs. */
    private static final Size SIZE = new Size(320, 240);
    /**
     * How many frames are fed in, one a frame interval apart: enough to fill the encoder's
     * buffers several times over.
     */
    private static final int FRAMES = 90;
    /** A frame interval at 30 frames a second. */
    private static final long FRAME_MILLIS = 33;
    /** How long anything here is waited for before the test gives up. */
    private static final long TIMEOUT_SECONDS = 10;
    /** Draws the camera frame as the texture reports it. */
    private static final FrameRenderThread.TextureTransform AS_REPORTED =
            (surfaceTextureMatrix, into) ->
                    System.arraycopy(surfaceTextureMatrix, 0, into, 0, into.length);

    @Test
    public void anEncoderThatStopsTakingFramesHoldsUpNothing() throws Exception {
        FrameRenderThread renderer = new FrameRenderThread("StalledEncoderTest");
        Assume.assumeTrue("this device gives the renderer no GL context", renderer.start());
        HandlerThread previewThread = new HandlerThread("StalledEncoderTest-preview");
        previewThread.start();
        // Stands in for the preview, taking every frame as it comes.
        ImageReader preview = ImageReader.newInstance(
                SIZE.getWidth(), SIZE.getHeight(), PixelFormat.RGBA_8888, 2);
        AtomicInteger shown = new AtomicInteger();
        preview.setOnImageAvailableListener(reader -> {
            Image image;
            while ((image = reader.acquireNextImage()) != null) {
                image.close();
                shown.incrementAndGet();
            }
        }, new Handler(previewThread.getLooper()));
        // An encoder whose output is never read, which stops taking frames once it is full.
        MediaCodec stalled = stalledEncoder();
        Surface encoderInput = stalled.createInputSurface();
        stalled.start();
        Surface camera = null;
        Thread feeder = null;
        try {
            renderer.setInputBufferSize(SIZE);
            renderer.addOutput(preview, preview.getSurface(), SIZE, SIZE,
                    GlMath.ScaleType.FILL_CENTER, AS_REPORTED);
            renderer.addEncoderOutput(stalled, encoderInput, SIZE, AS_REPORTED, 0, false);
            // Stands in for the camera, writing a frame each frame interval.
            camera = new Surface(renderer.getInputSurfaceTexture());
            Surface input = camera;
            CountDownLatch fed = new CountDownLatch(1);
            feeder = new Thread(() -> {
                try {
                    for (int i = 0; i < FRAMES; i++) {
                        Canvas canvas = input.lockCanvas(null);
                        canvas.drawColor(i % 2 == 0 ? Color.RED : Color.BLUE);
                        input.unlockCanvasAndPost(canvas);
                        SystemClock.sleep(FRAME_MILLIS);
                    }
                } catch (RuntimeException released) {
                    // The surface went away while the test gave up waiting on it.
                    Log.w(TAG, "Stopped feeding frames", released);
                }
                fed.countDown();
            }, "StalledEncoderTest-camera");
            feeder.start();

            // A renderer held up by the encoder also stops taking the camera's frames, so the
            // feed stalls with it. Either way, what reached the preview says which happened.
            fed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(1);
            while (shown.get() < FRAMES / 2 && SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(FRAME_MILLIS);
            }
            Log.i(TAG, "The preview showed " + shown.get() + " of " + FRAMES
                    + " frames beside an encoder that stopped taking them");
            assertTrue("the preview stopped at " + shown.get() + " of " + FRAMES
                            + " frames while the encoder took none",
                    shown.get() >= FRAMES / 2);
        } finally {
            // Releasing the encoder frees a renderer that is waiting on it, and with it the feed,
            // so both can be shut down.
            stalled.release();
            encoderInput.release();
            if (feeder != null) {
                feeder.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
            }
            renderer.stop();
            if (camera != null) {
                camera.release();
            }
            preview.close();
            previewThread.quitSafely();
        }
    }

    /** An H.264 encoder that takes its frames from a surface, configured but not started. */
    private static MediaCodec stalledEncoder() throws Exception {
        MediaFormat format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC, SIZE.getWidth(), SIZE.getHeight());
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 1_000_000);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        MediaCodec encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        return encoder;
    }
}
