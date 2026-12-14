package com.xlythe.view.camera.legacy;

import android.hardware.Camera;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.GuardedBy;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Stops and releases old-API cameras one after another on a thread of their own, so that nothing
 * on the main thread waits for the camera service, as the other backends close their cameras.
 *
 * <p>{@link Camera#release} returns only once the camera service has torn the camera down, which
 * takes a phone a few hundred milliseconds. An old device opens one camera at a time, so whatever
 * opens a camera next waits for {@link #runOnceReleased} first, as does the view's texture, which
 * the camera draws into until it is released.</p>
 *
 * <p>Process-wide, as the camera service is: a camera released for one view is waited for by
 * every other.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class LegacyCameraCloser {
    /** The tag a failed release is logged under. */
    private static final String TAG = "LegacyCameraCloser";

    /** Guards {@link #sReleasing} and {@link #sOnceReleased}. */
    private static final Object LOCK = new Object();

    /** The main thread's handler, where what waits for the releases runs. */
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /**
     * Releases cameras, one at a time and in the order handed over. Its thread ends when idle.
     * Null until first used, or a test's own.
     */
    @GuardedBy("LegacyCameraCloser.class")
    @Nullable
    private static Executor sReleaser;

    /** How many cameras have been handed over and are not released yet. */
    @GuardedBy("LOCK")
    private static int sReleasing;

    /**
     * What waits for every camera handed over to be released, in the order it asked, each once
     * however often it asked.
     */
    @GuardedBy("LOCK")
    private static final Set<Runnable> sOnceReleased = new LinkedHashSet<>();

    private LegacyCameraCloser() {}

    /**
     * Stops a camera's preview and releases it on the releasing thread, after any handed over
     * before it, and returns at once. Nothing else may use the camera once it is handed over.
     */
    @AnyThread
    static void release(@NonNull Camera camera) {
        release(camera, null);
    }

    /**
     * Releases a camera as {@link #release(Camera)} does, then runs {@code afterwards} on the
     * releasing thread, before whatever waits for the release: there, tearing down what the
     * camera wrote into waits for nothing on the main thread, and finds the camera writing into
     * it no more.
     */
    @AnyThread
    static void release(@NonNull Camera camera, @Nullable Runnable afterwards) {
        synchronized (LOCK) {
            sReleasing++;
        }
        releaser().execute(() -> {
            releaseNow(camera);
            if (afterwards != null) {
                try {
                    afterwards.run();
                } catch (RuntimeException e) {
                    Log.e(TAG, "Failed to tear down after a camera's release", e);
                }
            }
            List<Runnable> waiting;
            synchronized (LOCK) {
                if (--sReleasing > 0) {
                    return;
                }
                waiting = new ArrayList<>(sOnceReleased);
                sOnceReleased.clear();
            }
            for (Runnable released : waiting) {
                MAIN.post(released);
            }
        });
    }

    /** Whether a camera handed over is still being released. */
    @AnyThread
    static boolean isReleasing() {
        synchronized (LOCK) {
            return sReleasing > 0;
        }
    }

    /**
     * Runs {@code released} once every camera handed over so far is released: now if none is
     * being released, and otherwise on the main thread once the last one is. Asked again before
     * then, it still runs once.
     */
    @MainThread
    static void runOnceReleased(@NonNull Runnable released) {
        synchronized (LOCK) {
            if (sReleasing > 0) {
                sOnceReleased.add(released);
                return;
            }
        }
        released.run();
    }

    /** Sets where cameras are released; tests release on their own thread, or hold it back. */
    @VisibleForTesting
    public static synchronized void setReleaser(@Nullable Executor executor) {
        sReleaser = executor;
    }

    /** Stops and releases a camera, logging rather than throwing at each step. */
    @WorkerThread
    private static void releaseNow(@NonNull Camera camera) {
        try {
            camera.stopPreview();
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to stop a closing camera's preview", e);
        }
        try {
            camera.release();
        } catch (RuntimeException e) {
            Log.e(TAG, "Failed to release a camera", e);
        }
    }

    /** Where cameras are released, starting the thread the first time. */
    @AnyThread
    @NonNull
    private static synchronized Executor releaser() {
        if (sReleaser == null) {
            ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 2, TimeUnit.SECONDS,
                    new LinkedBlockingQueue<Runnable>(), runnable -> {
                        Thread thread = new Thread(runnable, "CameraView-LegacyCloser");
                        thread.setDaemon(true);
                        return thread;
                    });
            executor.allowCoreThreadTimeOut(true);
            sReleaser = executor;
        }
        return sReleaser;
    }
}
