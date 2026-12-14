package com.xlythe.view.camera;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Lets the system's services go of the camera's listeners on a thread of its own, one at a time
 * in the order asked.
 *
 * <p>Unregistering a sensor or location listener is a call into the system server. An idle phone
 * answers it within a millisecond or two, but a system server short of CPU can take a few hundred,
 * and the camera closes on the main thread.</p>
 *
 * <p>A listener let go here can still be called until its turn comes, so whoever lets one go
 * stops listening to it first. A listener registered again straight away is a new one, which the
 * old one's late unregistration cannot touch.</p>
 */
@AnyThread
final class Unregistrations {
    /** Runs the unregistrations. Its thread ends when idle. Null until first used, or a test's. */
    @Nullable
    private static Executor sExecutor;

    private Unregistrations() {}

    /** Runs an unregistration off the caller's thread, after any asked for before it. */
    static void post(@NonNull Runnable unregistration) {
        executor().execute(unregistration);
    }

    /** Sets where unregistrations run; tests hold them back, or run them where they are asked. */
    @VisibleForTesting
    static synchronized void setExecutor(@Nullable Executor executor) {
        sExecutor = executor;
    }

    /**
     * Waits for every unregistration asked for so far to have run. Not for a test that holds
     * them back, whose own executor runs them when it chooses.
     */
    @VisibleForTesting
    static void awaitIdleForTesting() {
        CountDownLatch done = new CountDownLatch(1);
        post(done::countDown);
        try {
            if (!done.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("The unregistrations did not finish");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @NonNull
    private static synchronized Executor executor() {
        if (sExecutor == null) {
            ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 2, TimeUnit.SECONDS,
                    new LinkedBlockingQueue<Runnable>(), runnable -> {
                        Thread thread = new Thread(runnable, "CameraView-Unregister");
                        thread.setDaemon(true);
                        return thread;
                    });
            executor.allowCoreThreadTimeOut(true);
            sExecutor = executor;
        }
        return sExecutor;
    }
}
