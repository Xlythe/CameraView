package com.xlythe.view.camera.stream;

import android.graphics.SurfaceTexture;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;

import com.xlythe.view.camera.gl.FrameRenderThread;
import com.xlythe.view.camera.gl.GlMath;

/**
 * Draws a camera's frames into a stream's encoder when they are not what the encoder was set up
 * for, as after a lens switch: another size, or a lens turned or mirrored another way.
 *
 * <p>A stream's header, sent once, says how its frames are turned and whether they are mirrored
 * to be shown, so every frame after it has to be shown that way. The bridge draws each of the new
 * lens's frames so that, turned and mirrored as the header says, it shows what the new lens would
 * show turned and mirrored its own way, at the encoder's size, cropped to the stream's shape
 * where the two shapes differ.</p>
 */
@RequiresApi(21)
final class StreamBridge implements VideoRecorder.Bridge {
    /** Draws each camera frame into the encoder. */
    @NonNull private final FrameRenderThread mRenderer;
    /** The surface the camera writes into, over the renderer's texture. */
    @NonNull private final Surface mSurface;
    /** The camera frames this bridge was made for. */
    @NonNull private final VideoRecorder.Geometry mCamera;

    private StreamBridge(@NonNull FrameRenderThread renderer, @NonNull Surface surface,
            @NonNull VideoRecorder.Geometry camera) {
        mRenderer = renderer;
        mSurface = surface;
        mCamera = camera;
    }

    /** Starts bridges with the renderer GL gives, or none where it won't run. */
    static final VideoRecorder.BridgeFactory FACTORY = StreamBridge::start;

    /**
     * Starts drawing a camera's frames into an encoder.
     *
     * @param encoder the encoder's input surface
     * @param stream the encoder's size, and how the stream's header turns and mirrors it
     * @param camera the size the camera writes, and how its frames are turned and mirrored
     * @return the bridge, or null where GL won't run
     */
    @AnyThread
    @Nullable
    static VideoRecorder.Bridge start(@NonNull Surface encoder,
            @NonNull VideoRecorder.Geometry stream, @NonNull VideoRecorder.Geometry camera) {
        FrameRenderThread renderer = new FrameRenderThread("CameraViewStreamBridge");
        if (!renderer.start()) {
            return null;
        }
        SurfaceTexture texture = renderer.getInputSurfaceTexture();
        if (texture == null) {
            renderer.stop();
            return null;
        }
        Size cameraSize = new Size(camera.width, camera.height);
        renderer.setInputBufferSize(cameraSize);
        float[] toCamera = streamToCamera(stream, camera);
        StreamBridge bridge = new StreamBridge(renderer, new Surface(texture), camera);
        renderer.addEncoderOutput(bridge, encoder, new Size(stream.width, stream.height),
                (surfaceTextureMatrix, into) -> System.arraycopy(GlMath.multiply(
                        GlMath.withoutCameraTransform(surfaceTextureMatrix), toCamera),
                        0, into, 0, into.length),
                GlMath.quarterTurn(stream.orientation), stream.flipped);
        return bridge;
    }

    /**
     * Where each point of the encoder's frame reads the camera's, both in texture coordinates of
     * the buffer as it is written, counted up from the bottom as GL counts them.
     *
     * <p>A point of the encoder's frame is where the stream's header shows it; the same place in
     * what the camera shows is cropped about the middle to the stream's shape; and that place is
     * where the camera's own turn and mirror show a point of its buffer.</p>
     */
    @VisibleForTesting
    @NonNull
    static float[] streamToCamera(@NonNull VideoRecorder.Geometry stream,
            @NonNull VideoRecorder.Geometry camera) {
        int streamTurn = GlMath.quarterTurn(stream.orientation);
        int cameraTurn = GlMath.quarterTurn(camera.orientation);
        float[] streamShown = GlMath.asShown(streamTurn, stream.flipped);
        float[] cameraShown = GlMath.asShown(cameraTurn, camera.flipped);
        float streamAspect = shownAspect(stream.width, stream.height, streamTurn);
        float cameraAspect = shownAspect(camera.width, camera.height, cameraTurn);
        float scaleX = cameraAspect > streamAspect ? streamAspect / cameraAspect : 1f;
        float scaleY = cameraAspect > streamAspect ? 1f : cameraAspect / streamAspect;
        float[] crop = GlMath.identity();
        crop[0] = scaleX;
        crop[5] = scaleY;
        crop[12] = (1f - scaleX) / 2f;
        crop[13] = (1f - scaleY) / 2f;
        return GlMath.multiply(GlMath.invertAffine(cameraShown),
                GlMath.multiply(crop, streamShown));
    }

    /** Width over height of a frame as it is shown, turned a quarter or not. */
    private static float shownAspect(int width, int height, int turn) {
        boolean quarterTurned = (turn / 90) % 2 != 0;
        return quarterTurned ? (float) height / width : (float) width / height;
    }

    @NonNull
    @Override
    public Surface getSurface() {
        return mSurface;
    }

    @Override
    public boolean isFor(@NonNull VideoRecorder.Geometry camera) {
        return mCamera.equals(camera);
    }

    @Override
    public void release() {
        mRenderer.stop();
        mSurface.release();
    }
}
