package com.xlythe.view.camera.v2;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.CaptureResultsAccess;

import java.util.HashSet;
import java.util.Set;

/**
 * The render threads Camera2 starts for recordings to have to themselves, counted from when this
 * is made, so that one an earlier test in the same JVM is still letting go of is never taken for
 * the test's own.
 */
final class RecordingRenderers {
    /** The name Camera2Module gives the render thread a recording has to itself. */
    private static final String NAME = "CameraViewCamera2Recorder";

    /** The recording render threads alive when this was made, which belong to earlier tests. */
    @NonNull
    private final Set<Thread> mEarlier = alive();

    /** Whether a recording render thread started since this was made is still alive. */
    boolean isRunning() {
        for (Thread thread : alive()) {
            if (!mEarlier.contains(thread)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Idles until every recording render thread started since this was made has finished, for ten
     * seconds at most. A recording's renderer stops when its session is released, which a
     * retirement posts back to the main looper once the closing thread has stopped the camera
     * session, and its thread finishes after that: so this runs the main looper and the closing
     * thread while it waits, rather than waiting on the clock.
     *
     * @return whether one is still running
     */
    boolean awaitGone() throws Exception {
        CaptureResultsAccess.idleUntil(FakeCamera2::idleMainLooper, () -> !isRunning());
        return isRunning();
    }

    @NonNull
    private static Set<Thread> alive() {
        Set<Thread> alive = new HashSet<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (NAME.equals(thread.getName()) && thread.isAlive()) {
                alive.add(thread);
            }
        }
        return alive;
    }
}
