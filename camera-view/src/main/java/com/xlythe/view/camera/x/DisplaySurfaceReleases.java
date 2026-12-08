package com.xlythe.view.camera.x;

import android.view.Surface;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Which preview surfaces CameraX still holds, and who waits for the ones it holds at a given
 * moment to be let go of.
 *
 * <p>CameraX lets go of a preview surface on its own schedule after its use case is unbound, and
 * says so through the {@link androidx.camera.core.SurfaceRequest}'s result. A capture session it
 * was still configuring when the camera closed goes on configuring with the surface until then,
 * so the texture under it has to outlive that.</p>
 */
final class DisplaySurfaceReleases {
    /** The surfaces CameraX was given and has not yet released. */
    private final Set<Surface> mHeld = new HashSet<>();

    /** What waits, each with the surfaces it is still waiting for. */
    private final List<Waiting> mWaiting = new ArrayList<>();

    /** CameraX was given the surface. */
    @MainThread
    void provided(@NonNull Surface surface) {
        mHeld.add(surface);
    }

    /** CameraX released the surface. */
    @MainThread
    void released(@NonNull Surface surface) {
        if (!mHeld.remove(surface)) {
            return;
        }
        List<Runnable> ready = new ArrayList<>();
        for (int i = mWaiting.size() - 1; i >= 0; i--) {
            Waiting waiting = mWaiting.get(i);
            waiting.mSurfaces.remove(surface);
            if (waiting.mSurfaces.isEmpty()) {
                mWaiting.remove(i);
                ready.add(0, waiting.mListener);
            }
        }
        for (Runnable listener : ready) {
            listener.run();
        }
    }

    /**
     * Runs {@code listener} once CameraX has released every surface it holds now, which is now if
     * it holds none. A surface given to CameraX afterwards is not waited for.
     */
    @MainThread
    void whenReleased(@NonNull Runnable listener) {
        if (mHeld.isEmpty()) {
            listener.run();
            return;
        }
        mWaiting.add(new Waiting(new HashSet<>(mHeld), listener));
    }

    /** A listener and the surfaces it waits for. */
    private static final class Waiting {
        /** The surfaces held when the listener was added that CameraX has not yet released. */
        @NonNull
        final Set<Surface> mSurfaces;
        /** What runs once they are all released. */
        @NonNull
        final Runnable mListener;

        Waiting(@NonNull Set<Surface> surfaces, @NonNull Runnable listener) {
            mSurfaces = surfaces;
            mListener = listener;
        }
    }
}
