package com.xlythe.view.camera.x;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;

import com.xlythe.view.camera.stream.VideoRecorder;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Which custom stream surfaces CameraX still holds, and who waits for them to be let go.
 *
 * <p>CameraX lets go of a surface on its own schedule after its use case is unbound, and says so
 * through the {@link androidx.camera.core.SurfaceRequest}'s result. A stream that closed its
 * surface when the unbind returned would have the camera keep filling a closed surface until
 * then.</p>
 */
final class StreamSurfaceReleases {
    /** How many surfaces CameraX was given for each provider and has not yet released. */
    private final Map<VideoRecorder.SurfaceProvider, Integer> mHeld = new HashMap<>();

    /** What runs once each provider's surfaces are all released. */
    private final Map<VideoRecorder.SurfaceProvider, List<Runnable>> mWaiting = new HashMap<>();

    /** CameraX was given one of the provider's surfaces. */
    @MainThread
    void provided(@NonNull VideoRecorder.SurfaceProvider provider) {
        Integer held = mHeld.get(provider);
        mHeld.put(provider, held == null ? 1 : held + 1);
    }

    /** CameraX released one of the provider's surfaces. */
    @MainThread
    void released(@NonNull VideoRecorder.SurfaceProvider provider) {
        Integer held = mHeld.get(provider);
        if (held == null) {
            return;
        }
        if (held > 1) {
            mHeld.put(provider, held - 1);
            return;
        }
        mHeld.remove(provider);
        List<Runnable> waiting = mWaiting.remove(provider);
        if (waiting != null) {
            for (Runnable listener : waiting) {
                listener.run();
            }
        }
    }

    /**
     * Runs {@code listener} once CameraX holds none of the provider's surfaces, which is now if
     * it holds none already.
     */
    @MainThread
    void whenReleased(@NonNull VideoRecorder.SurfaceProvider provider, @NonNull Runnable listener) {
        if (!mHeld.containsKey(provider)) {
            listener.run();
            return;
        }
        List<Runnable> waiting = mWaiting.get(provider);
        if (waiting == null) {
            waiting = new ArrayList<>();
            mWaiting.put(provider, waiting);
        }
        waiting.add(listener);
    }
}
