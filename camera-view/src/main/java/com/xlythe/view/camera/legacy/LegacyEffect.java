package com.xlythe.view.camera.legacy;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.PixelFormat;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.Looper;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.AnyThread;
import androidx.annotation.GuardedBy;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.DrawnPictures;
import com.xlythe.view.camera.gl.CameraTextureProvider;
import com.xlythe.view.camera.gl.FrameRenderThread;
import com.xlythe.view.camera.gl.FrameRenderer;
import com.xlythe.view.camera.gl.GlMath;
import com.xlythe.view.camera.gl.HdrEglSurface;
import com.xlythe.view.camera.gl.TimeLapse;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Draws the old camera API's frames through GL: the camera writes into the renderer's input, and
 * the renderer draws the preview into the view and a recording into MediaRecorder's surface.
 *
 * <p>From API 21, where MediaRecorder records from a surface. Before then the camera hands its
 * frames to the recorder itself, and nothing can draw on them.</p>
 */
@RequiresApi(21)
final class LegacyEffect {
    /** How long the renderer may take to draw a picture. */
    private static final long DRAW_TIMEOUT_MILLIS = 10_000;
    /** How long the drawing may take to reach its reader once drawn. */
    private static final long READBACK_TIMEOUT_MILLIS = 1_000;

    /** The thread with the GL context that draws every frame. */
    private final FrameRenderThread mRenderer;
    /** Identifies the preview output to the renderer. */
    private final Object mPreviewKey = new Object();
    /** Identifies the recording output to the renderer. */
    private final Object mRecordingKey = new Object();
    /** The texture the camera writes into, which the renderer was started with. */
    @Nullable private final CameraTextureProvider mProvider;
    /** Whether the renderer draws into the view now. */
    private boolean mShowing;
    /** Whether the renderer draws into a recording now. */
    private boolean mRecording;
    /** Pictures taken and not yet drawn, which keep the renderer running past a stop. */
    @GuardedBy("this")
    private int mPicturesPending;
    /** Whether a stop waits for {@link #mPicturesPending} to be drawn. */
    @GuardedBy("this")
    private boolean mStopPending;

    private LegacyEffect(@NonNull FrameRenderThread renderer,
            @Nullable CameraTextureProvider provider) {
        mRenderer = renderer;
        mProvider = provider;
    }

    /**
     * Starts a renderer drawing with these.
     *
     * @return the effect, or null where GL will not run
     */
    @MainThread
    @Nullable
    static LegacyEffect start(@Nullable FrameRenderer renderer,
            @Nullable CameraTextureProvider provider) {
        FrameRenderThread thread = new FrameRenderThread("CameraViewLegacyRenderer");
        thread.setFrameRenderer(renderer);
        thread.setCameraTextureProvider(provider);
        if (!thread.start()) {
            return null;
        }
        if (thread.getInputSurfaceTexture() == null) {
            thread.stop();
            return null;
        }
        return new LegacyEffect(thread, provider);
    }

    /** The texture provider the renderer was started with, which it keeps. */
    @Nullable
    CameraTextureProvider getCameraTextureProvider() {
        return mProvider;
    }

    /** Draws with this renderer from the next frame. */
    @MainThread
    void setFrameRenderer(@Nullable FrameRenderer renderer) {
        mRenderer.setFrameRenderer(renderer);
    }

    /**
     * Points the camera at the renderer and the renderer at the view, at the camera's preview
     * size. The frame is drawn with the transform the camera reports, which holds the display
     * orientation it was given, so the view's own transform places it as it placed the camera's.
     *
     * @param rotationDegrees how far the frame is turned to be shown, for the renderer's drawing
     * @param mirrored whether it is then shown mirrored
     */
    @MainThread
    void show(@NonNull Camera camera, @NonNull SurfaceTexture view, int previewWidth,
            int previewHeight, @GlMath.Rotation int rotationDegrees, boolean mirrored)
            throws IOException {
        Size size = new Size(previewWidth, previewHeight);
        mRenderer.setInputBufferSize(size);
        mRenderer.setShownOrientation(rotationDegrees, mirrored);
        hide();
        mRenderer.addOutput(mPreviewKey, new Surface(view), size, size,
                GlMath.ScaleType.FILL_CENTER,
                (surfaceTextureMatrix, into) ->
                        System.arraycopy(surfaceTextureMatrix, 0, into, 0, into.length));
        mShowing = true;
        camera.setPreviewTexture(mRenderer.getInputSurfaceTexture());
    }

    /** Turns how the frame is shown, as the view's transform turns. */
    @MainThread
    void setShownOrientation(@GlMath.Rotation int rotationDegrees, boolean mirrored) {
        mRenderer.setShownOrientation(rotationDegrees, mirrored);
    }

    /** Stops drawing into the view, which releases the surface drawn into. */
    @MainThread
    void hide() {
        if (mShowing) {
            mRenderer.removeOutput(mPreviewKey);
            mShowing = false;
        }
    }

    /**
     * Draws a recording into the recorder's surface: the frame as the camera wrote it, in the
     * sensor's orientation, since the file is tagged with the turn that shows it, mirrored as the
     * preview shows it, and its middle kept where the recording is another shape.
     *
     * @param encoder the prepared recorder's surface
     * @param recorded the size the recorder was set to
     * @param previewWidth the camera's buffer width
     * @param previewHeight the camera's buffer height
     * @param orientation the turn the file is tagged with
     * @param mirrored whether the preview shows the frame mirrored
     * @param timeLapse which frames a time-lapse keeps and when each plays, or null to keep every
     *     frame as it was taken
     */
    @MainThread
    void record(@NonNull Surface encoder, @NonNull Size recorded, int previewWidth,
            int previewHeight, @GlMath.Rotation int orientation, boolean mirrored,
            @Nullable TimeLapse timeLapse) {
        float[] crop = crop(recorded.getWidth(), recorded.getHeight(), previewWidth,
                previewHeight);
        mRenderer.addEncoderOutput(mRecordingKey, encoder, recorded,
                (surfaceTextureMatrix, into) -> System.arraycopy(GlMath.multiply(
                        GlMath.recordingMatrix(surfaceTextureMatrix, orientation, mirrored),
                        crop), 0, into, 0, into.length),
                orientation, mirrored, HdrEglSurface.NONE, timeLapse);
        mRecording = true;
    }

    /**
     * Draws the recording from the camera a lens switch opened, into the same surface: each frame
     * turned to the tag the file started with and mirrored as this camera's preview shows it, and
     * its middle kept where this camera's frame is another shape.
     *
     * @param recorded the size the recorder was set to
     * @param previewWidth this camera's buffer width
     * @param previewHeight this camera's buffer height
     * @param fileOrientation the turn the file is tagged with
     * @param cameraOrientation the turn this camera's own recording would have been tagged with
     * @param mirrored whether this camera's preview shows the frame mirrored
     */
    @MainThread
    void carryRecording(@NonNull Size recorded, int previewWidth, int previewHeight,
            @GlMath.Rotation int fileOrientation, @GlMath.Rotation int cameraOrientation,
            boolean mirrored) {
        if (!mRecording) {
            return;
        }
        // As record() does, the whole buffer is cut to the recording's shape: the old API's
        // preview shows its buffer's middle, so that is the part it shows.
        float[] crop = GlMath.carriedCrop(recorded, new Size(previewWidth, previewHeight), null,
                fileOrientation, cameraOrientation);
        mRenderer.carryEncoderOutput(mRecordingKey,
                (surfaceTextureMatrix, into) -> System.arraycopy(GlMath.multiply(
                        GlMath.carriedRecordingMatrix(surfaceTextureMatrix, fileOrientation,
                                cameraOrientation, mirrored),
                        crop), 0, into, 0, into.length),
                cameraOrientation, mirrored);
    }

    /** Stops drawing into the recording. */
    @MainThread
    void stopRecording() {
        if (mRecording) {
            mRenderer.removeOutput(mRecordingKey);
            mRecording = false;
        }
    }

    /**
     * Stops the renderer, once the camera no longer writes into it, or once the pictures the
     * camera has taken are drawn, since a picture past its shutter is still to be drawn.
     */
    @MainThread
    void stop() {
        Runnable stop = stopDrawing();
        if (stop != null) {
            stop.run();
        }
    }

    /**
     * Stops drawing for the view and the recorder, and returns the renderer's own stop, which
     * blocks until its GL thread has let everything go, to run once the camera no longer writes
     * into it. Null where a picture past its shutter is still to be drawn: the renderer then
     * stops once it is.
     */
    @MainThread
    @Nullable
    Runnable stopDrawing() {
        hide();
        stopRecording();
        synchronized (this) {
            if (mPicturesPending > 0) {
                mStopPending = true;
                return null;
            }
        }
        return mRenderer::stop;
    }

    /** Keeps the renderer running for a picture being taken, until {@link #releasePicture}. */
    @AnyThread
    synchronized void holdForPicture() {
        mPicturesPending++;
    }

    /** Lets go of a picture's hold, stopping the renderer if a stop waited for it. */
    @AnyThread
    void releasePicture() {
        boolean stop;
        synchronized (this) {
            mPicturesPending--;
            stop = mPicturesPending == 0 && mStopPending;
            if (stop) {
                mStopPending = false;
            }
        }
        if (stop) {
            mRenderer.stop();
        }
    }

    /**
     * Draws a picture the camera wrote through the renderer, as Camera2 draws the still its
     * camera writes into the renderer: the camera's frame in, neither turned nor mirrored, drawn
     * the right way up, and read back. So a renderer is handed a picture as it is handed every
     * preview frame, and draws on it what it draws on them.
     *
     * @param jpeg the camera's picture, as it wrote it
     * @param rotationDegrees how far the picture is turned clockwise to be shown
     * @param mirrored whether it is then shown mirrored, as a front camera's preview is
     * @return the drawing, upright
     */
    @WorkerThread
    @NonNull
    Bitmap drawPicture(@NonNull File jpeg, @GlMath.Rotation int rotationDegrees,
            boolean mirrored) throws IOException, InterruptedException {
        Bitmap frame = BitmapFactory.decodeFile(jpeg.getPath());
        if (frame == null) {
            throw new IOException("The camera's JPEG does not decode");
        }
        Size size = new Size(frame.getWidth(), frame.getHeight());
        Size shown = rotationDegrees % 180 == 0
                ? size : new Size(size.getHeight(), size.getWidth());
        ImageReader reader = ImageReader.newInstance(
                shown.getWidth(), shown.getHeight(), PixelFormat.RGBA_8888, 1);
        try {
            // Heard on the main thread, because this one has no looper to hear it on.
            CountDownLatch readable = new CountDownLatch(1);
            reader.setOnImageAvailableListener(available -> readable.countDown(),
                    new Handler(Looper.getMainLooper()));
            CountDownLatch drawn = new CountDownLatch(1);
            try {
                putStill(frame, size, shown, rotationDegrees, mirrored, reader.getSurface(),
                        drawn);
            } finally {
                // In the renderer's input now, or never going there.
                frame.recycle();
            }
            if (!drawn.await(DRAW_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                throw new IOException("The renderer never drew the picture");
            }
            if (!readable.await(READBACK_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                throw new IOException("The drawing never reached its reader");
            }
            Image image = reader.acquireLatestImage();
            if (image == null) {
                throw new IOException("The drawing never reached its reader");
            }
            try {
                return DrawnPictures.toBitmap(image);
            } finally {
                image.close();
            }
        } finally {
            reader.close();
        }
    }

    /**
     * Draws the next frame the camera writes into a picture, and reads it back: upright and
     * mirrored as the preview shows it, with its middle kept where the picture is another shape.
     *
     * <p>For a picture taken during a recording drawn here. To the camera there is no recording,
     * so a still of its own would stop the frames, and the recording with them, until it is
     * taken.</p>
     *
     * @param buffer the camera's preview size, in the sensor's orientation
     * @param picture the picture's size, upright
     * @param rotationDegrees how far the frame is turned clockwise to be shown
     * @param mirrored whether it is then shown mirrored, as a front camera's preview is
     * @param onDrawn run on the render thread once the frame is drawn, which is the shutter
     * @return the drawing, upright
     */
    @WorkerThread
    @NonNull
    Bitmap drawNextFrame(@NonNull Size buffer, @NonNull Size picture,
            @GlMath.Rotation int rotationDegrees, boolean mirrored, @NonNull Runnable onDrawn)
            throws IOException, InterruptedException {
        boolean quarterTurned = rotationDegrees % 180 != 0;
        float[] crop = crop(picture.getWidth(), picture.getHeight(),
                quarterTurned ? buffer.getHeight() : buffer.getWidth(),
                quarterTurned ? buffer.getWidth() : buffer.getHeight());
        ImageReader reader = ImageReader.newInstance(
                picture.getWidth(), picture.getHeight(), PixelFormat.RGBA_8888, 1);
        try {
            // Heard on the main thread, because this one has no looper to hear it on.
            CountDownLatch readable = new CountDownLatch(1);
            reader.setOnImageAvailableListener(available -> readable.countDown(),
                    new Handler(Looper.getMainLooper()));
            CountDownLatch drawn = new CountDownLatch(1);
            if (!mRenderer.drawNextFrameInto(reader.getSurface(), picture,
                    GlMath.ScaleType.FILL_CENTER,
                    (surfaceTextureMatrix, matrix) -> System.arraycopy(GlMath.multiply(
                            GlMath.uprightMatrix(surfaceTextureMatrix, rotationDegrees, mirrored),
                            crop), 0, matrix, 0, matrix.length),
                    () -> {
                        drawn.countDown();
                        onDrawn.run();
                    })) {
                throw new IOException("The renderer has stopped");
            }
            if (!drawn.await(DRAW_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                mRenderer.cancelStill();
                throw new IOException("The renderer never drew the picture");
            }
            if (!readable.await(READBACK_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                throw new IOException("The drawing never reached its reader");
            }
            Image image = reader.acquireLatestImage();
            if (image == null) {
                throw new IOException("The drawing never reached its reader");
            }
            try {
                return DrawnPictures.toBitmap(image);
            } finally {
                image.close();
            }
        } finally {
            reader.close();
        }
    }

    /** Arms the renderer to draw its next still into {@code into}, then hands it the frame. */
    @WorkerThread
    private void putStill(@NonNull Bitmap frame, @NonNull Size size, @NonNull Size shown,
            @GlMath.Rotation int rotationDegrees, boolean mirrored, @NonNull Surface into,
            @NonNull CountDownLatch drawn) throws IOException {
        Surface input = mRenderer.createStillInput(size);
        if (input == null || !mRenderer.drawStillInto(into, shown,
                GlMath.ScaleType.FILL_CENTER,
                (surfaceTextureMatrix, matrix) -> System.arraycopy(
                        GlMath.uprightMatrix(surfaceTextureMatrix, rotationDegrees, mirrored), 0,
                        matrix, 0, matrix.length),
                drawn::countDown)) {
            throw new IOException("The renderer has stopped");
        }
        Canvas canvas;
        try {
            canvas = input.lockCanvas(null);
        } catch (IllegalArgumentException | IllegalStateException
                | Surface.OutOfResourcesException error) {
            mRenderer.cancelStill();
            throw new IOException("The renderer's still input would not take the picture", error);
        }
        try {
            canvas.drawBitmap(frame, 0f, 0f, null);
        } finally {
            input.unlockCanvasAndPost(canvas);
        }
    }

    /**
     * The middle of a camera buffer that has a recording's shape, as the share of its width and
     * height kept.
     */
    @NonNull
    static float[] crop(int recordedWidth, int recordedHeight, int bufferWidth,
            int bufferHeight) {
        float recorded = (float) recordedWidth / recordedHeight;
        float buffer = (float) bufferWidth / bufferHeight;
        return recorded > buffer
                ? GlMath.centerCrop(1f, buffer / recorded)
                : GlMath.centerCrop(recorded / buffer, 1f);
    }
}
