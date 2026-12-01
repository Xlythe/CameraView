package com.xlythe.view.camera.shadow;

import android.graphics.SurfaceTexture;
import android.util.Size;
import android.view.TextureView;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.CameraView;

/**
 * Resizes a CameraView's TextureView the way a device does, as far as its SurfaceTexture can
 * tell.
 *
 * <p>On a device {@code TextureView.onSizeChanged} sets its SurfaceTexture's buffers to the view's
 * new size and then calls the listener's {@code onSurfaceTextureSizeChanged}. Under Robolectric a
 * TextureView never has a SurfaceTexture of its own, because that needs a hardware layer, so
 * neither happens. This does both, in that order, to the texture the CameraView hands the
 * camera.</p>
 */
public final class TextureViewResizes {
    private TextureViewResizes() {}

    /** Does to {@code texture} what a TextureView resized to {@code size} does to its own. */
    public static void resize(@NonNull CameraView view, @NonNull SurfaceTexture texture,
            @NonNull Size size) {
        TextureView.SurfaceTextureListener listener =
                view.asTextureView().getSurfaceTextureListener();
        if (listener == null) {
            throw new AssertionError("the CameraView should listen to its TextureView");
        }
        texture.setDefaultBufferSize(size.getWidth(), size.getHeight());
        listener.onSurfaceTextureSizeChanged(texture, size.getWidth(), size.getHeight());
    }
}
