package com.xlythe.view.camera.legacy;

import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import com.xlythe.view.camera.gl.CameraTextureProvider;
import com.xlythe.view.camera.gl.FrameRenderThread;
import com.xlythe.view.camera.gl.FrameRenderer;
import com.xlythe.view.camera.gl.GlMath;

import java.io.IOException;

/**
 * Draws the old camera API's frames through GL: the camera writes into the renderer's input, and
 * the renderer draws the preview into the view and a recording into MediaRecorder's surface.
 *
 * <p>From API 21, where MediaRecorder records from a surface. Before then the camera hands its
 * frames to the recorder itself, and nothing can draw on them.</p>
 */
@RequiresApi(21)
final class LegacyEffect {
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
     */
    @MainThread
    void record(@NonNull Surface encoder, @NonNull Size recorded, int previewWidth,
            int previewHeight, @GlMath.Rotation int orientation, boolean mirrored) {
        float[] crop = crop(recorded.getWidth(), recorded.getHeight(), previewWidth,
                previewHeight);
        mRenderer.addEncoderOutput(mRecordingKey, encoder, recorded,
                (surfaceTextureMatrix, into) -> System.arraycopy(GlMath.multiply(
                        GlMath.recordingMatrix(surfaceTextureMatrix, orientation, mirrored),
                        crop), 0, into, 0, into.length),
                orientation, mirrored);
        mRecording = true;
    }

    /** Stops drawing into the recording. */
    @MainThread
    void stopRecording() {
        if (mRecording) {
            mRenderer.removeOutput(mRecordingKey);
            mRecording = false;
        }
    }

    /** Stops the renderer, once the camera no longer writes into it. */
    @MainThread
    void stop() {
        hide();
        stopRecording();
        mRenderer.stop();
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
