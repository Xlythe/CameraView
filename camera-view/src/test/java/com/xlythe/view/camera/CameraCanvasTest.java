package com.xlythe.view.camera;

import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.Nullable;

import com.xlythe.view.camera.legacy.LegacyCameraModule;
import com.xlythe.view.camera.stream.VideoRecorder;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** The canvas a module hands its custom surfaces through, as a frame stream uses it. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class CameraCanvasTest {
    /** A surface provider that is never asked for a surface. */
    private static final VideoRecorder.SurfaceProvider PROVIDER =
            new VideoRecorder.SurfaceProvider() {
                @Override
                public Surface getSurface(int width, int height, int orientation,
                        boolean flipped) {
                    throw new AssertionError("not attached");
                }

                @Nullable
                @Override
                public Size getMaxSize() {
                    return null;
                }
            };

    /**
     * A stream stops by interrupting its own thread, then detaches its surface and closes it.
     * The detach returns only once the module has let go of the surface, interrupt or not, and
     * the interrupt is still there after it.
     */
    @Test
    public void anInterruptedDetachWaitsForTheModule() throws Exception {
        AtomicBoolean moduleDetached = new AtomicBoolean();
        ICameraModule module = new LegacyCameraModule(
                new CameraView(RuntimeEnvironment.getApplication())) {
            @Override
            protected void detachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {
                moduleDetached.set(true);
            }
        };
        VideoRecorder.Canvas canvas = module.getCanvas();
        AtomicBoolean returnedAfterTheModule = new AtomicBoolean();
        AtomicBoolean stillInterrupted = new AtomicBoolean();
        Thread stream = new Thread(() -> {
            Thread.currentThread().interrupt();
            canvas.detachSurface(PROVIDER);
            returnedAfterTheModule.set(moduleDetached.get());
            stillInterrupted.set(Thread.currentThread().isInterrupted());
        }, "Stream");
        stream.start();

        // The detach runs on the main looper, which runs here only when told to.
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(5);
        while (stream.isAlive() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle();
            stream.join(10);
        }

        assertTrue("the detach returned before the module let go of the surface",
                returnedAfterTheModule.get());
        assertTrue("the stream's interrupt was lost", stillInterrupted.get());
    }
}
