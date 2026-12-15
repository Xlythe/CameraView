package androidx.camera.core.processing;

import android.graphics.SurfaceTexture;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.camera.core.SurfaceOutput;
import androidx.camera.core.SurfaceRequest;
import androidx.core.util.Consumer;

import java.util.concurrent.Executor;

/**
 * Stands in for the GL copy CameraX makes when it shares one camera stream between use cases,
 * which it does where the camera holds no stream more for one, such as frames analyzed beside a
 * recording and its still. Robolectric runs no GL, so the copy fails as it starts; this one hands
 * the camera a surface and lets go of the outputs when CameraX says to, drawing nothing.
 *
 * <p>In CameraX's own package, which is the one that can put its copy back.</p>
 */
public final class FakeSurfaceProcessors {
    private FakeSurfaceProcessors() {}

    /** Has CameraX share streams through a processor that draws nothing, until {@link #reset}. */
    public static void install() {
        DefaultSurfaceProcessor.Factory.setSupplier(range -> new Processor());
    }

    /**
     * Has CameraX refuse to share streams, as it does on a camera whose recording is cropped
     * apart from its preview, until {@link #reset}.
     */
    public static void refuse() {
        DefaultSurfaceProcessor.Factory.setSupplier(range -> {
            throw new IllegalArgumentException("The provider's size must match the parent");
        });
    }

    /** Puts CameraX's own GL copy back. */
    public static void reset() {
        DefaultSurfaceProcessor.Factory.setSupplier(DefaultSurfaceProcessor::new);
    }

    /** Takes the camera's frames into a texture of its own and writes none of them out. */
    private static final class Processor implements SurfaceProcessorInternal {
        /** Runs CameraX's callbacks where they are made. */
        private static final Executor DIRECT = Runnable::run;

        @Override
        public void onInputSurface(@NonNull SurfaceRequest request) {
            SurfaceTexture texture = new SurfaceTexture(0);
            texture.setDefaultBufferSize(request.getResolution().getWidth(),
                    request.getResolution().getHeight());
            Surface surface = new Surface(texture);
            request.provideSurface(surface, DIRECT, result -> {
                surface.release();
                texture.release();
            });
        }

        @Override
        public void onOutputSurface(@NonNull SurfaceOutput output) {
            Consumer<SurfaceOutput.Event> closed = event -> output.close();
            output.getSurface(DIRECT, closed);
        }

        @Override
        public void release() {
            // Nothing is held past the surfaces, which CameraX lets go of itself.
        }
    }
}
