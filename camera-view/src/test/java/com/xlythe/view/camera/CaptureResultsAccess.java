package com.xlythe.view.camera;

import androidx.annotation.NonNull;

import org.robolectric.util.ReflectionHelpers;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Waits on the thread that reports captures, for tests in other packages. */
public final class CaptureResultsAccess {
    /** How long a capture is given to be filed and reported, in milliseconds. */
    private static final long REPORT_TIMEOUT_MILLIS = 10_000;

    private CaptureResultsAccess() {}

    /**
     * Waits until everything handed to the reporting thread so far has posted back to the main
     * thread. What waits on a report, such as a lens switch asked for during a recording, runs
     * when the main looper next idles.
     */
    public static void awaitReports() throws Exception {
        ExecutorService executor =
                ReflectionHelpers.getStaticField(CaptureResults.class, "EXECUTOR");
        executor.submit(() -> {}).get(REPORT_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
    }

    /**
     * Idles until {@code done} holds, for ten seconds at most, while a capture of ours is filed
     * and reported on threads of their own, each posting back to the main thread in turn.
     */
    public static void idleUntil(@NonNull Runnable idle, @NonNull BooleanSupplier done)
            throws Exception {
        long deadline = System.currentTimeMillis() + REPORT_TIMEOUT_MILLIS;
        idle.run();
        while (!done.getAsBoolean() && System.currentTimeMillis() < deadline) {
            awaitReports();
            Thread.sleep(5);
            idle.run();
        }
    }
}
