package com.xlythe.view.camera;

import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Lets the models behind the camera's effects go off the main thread: a face landmarker, a
 * segmenter. Closing one waits for a frame it is reading and for its native teardown, which
 * together held the main thread for a tenth of a second to half a second, so an effect turned off
 * hands its model here and the camera's own frames show again at once.
 *
 * <p>One thread runs the releases, one at a time and in the order they were handed over, and
 * {@link #awaitReleased} waits for every release handed over before it. A model loaded for an
 * effect started again waits there first, so it never loads beside the one going, nor races its
 * teardown.</p>
 */
final class ModelReleases {
    /** Log tag shared with CameraView. */
    private static final String TAG = CameraView.class.getSimpleName();

    /** How long the release thread waits for more work before it ends. */
    private static final long IDLE_SECONDS = 2;

    /** Where releases run, made on first use; a test's executor in its place. */
    @Nullable
    private static Executor sReleaser;

    private ModelReleases() {}

    /** Hands a release to the release thread, to run after every one handed over before it. */
    @AnyThread
    static void release(@NonNull Runnable release) {
        releaser().execute(() -> {
            try {
                release.run();
            } catch (RuntimeException | LinkageError error) {
                // Logged rather than thrown: the effect is already off, and a model that failed
                // to tear down must not take the app with it, nor stop the releases after it.
                Log.w(TAG, "Unable to release a model", error);
            }
        });
    }

    /**
     * Waits until every release handed over before this call has run.
     *
     * @return whether they ran within the wait
     */
    @WorkerThread
    static boolean awaitReleased(long timeout, @NonNull TimeUnit unit)
            throws InterruptedException {
        CountDownLatch released = new CountDownLatch(1);
        releaser().execute(released::countDown);
        return released.await(timeout, unit);
    }

    /** Sets where releases run; tests run them in place, or hold them back. */
    @VisibleForTesting
    static synchronized void setReleaser(@Nullable Executor executor) {
        sReleaser = executor;
    }

    @NonNull
    private static synchronized Executor releaser() {
        if (sReleaser == null) {
            ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, IDLE_SECONDS,
                    TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(), runnable -> {
                        Thread thread = new Thread(runnable, "CameraView-ModelRelease");
                        thread.setDaemon(true);
                        return thread;
                    });
            executor.allowCoreThreadTimeOut(true);
            sReleaser = executor;
        }
        return sReleaser;
    }
}
