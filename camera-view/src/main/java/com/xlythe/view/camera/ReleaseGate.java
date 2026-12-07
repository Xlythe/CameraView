package com.xlythe.view.camera;

import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.WorkerThread;

import java.util.concurrent.TimeUnit;

/**
 * Lets frames reach a model until it is closed, and then releases the model once the frames it
 * was already reading are done, on {@link ModelReleases}' thread. Closing returns at once, so
 * whoever turns an effect off never waits for the model's last frame or its teardown, and the
 * model is never released under a frame it is reading.
 */
final class ReleaseGate {
    /** Log tag shared with CameraView. */
    private static final String TAG = CameraView.class.getSimpleName();

    /**
     * How long a release waits for the frames under way, as long as the slowest frame a model is
     * waited for. A model still busy after that is released all the same, rather than kept for
     * good.
     */
    static final long BUSY_WAIT_MILLIS = 10_000;

    /** How many frames are under way. Guarded by this. */
    private int mWorking;

    /** Whether the gate is closed, after which no frame gets through. Guarded by this. */
    private boolean mClosed;

    /**
     * Lets a frame through, unless the gate is closed. Each true is followed by {@link #exit}
     * once the model is done with the frame.
     */
    @AnyThread
    synchronized boolean enter() {
        if (mClosed) {
            return false;
        }
        mWorking++;
        return true;
    }

    /** Says the model is done with a frame {@link #enter} let through. */
    @AnyThread
    synchronized void exit() {
        mWorking--;
        if (mWorking == 0) {
            notifyAll();
        }
    }

    /** Whether the gate is closed. */
    @AnyThread
    synchronized boolean isClosed() {
        return mClosed;
    }

    /**
     * Closes the gate, after which no frame gets through. Frames under way go on.
     *
     * @return whether this call closed it, rather than finding it closed
     */
    @AnyThread
    synchronized boolean close() {
        if (mClosed) {
            return false;
        }
        mClosed = true;
        return true;
    }

    /**
     * Closes the gate, and hands {@code release} to the release thread, to run once the frames
     * under way are done. Returns at once. Closing again does nothing, so a model is released
     * once.
     */
    @AnyThread
    void closeThenRelease(@NonNull Runnable release) {
        if (!close()) {
            return;
        }
        ModelReleases.release(() -> {
            if (!awaitIdle(BUSY_WAIT_MILLIS)) {
                Log.w(TAG, "A model was still reading a frame " + BUSY_WAIT_MILLIS
                        + " ms after it was closed, and is released all the same");
            }
            release.run();
        });
    }

    /**
     * Waits for the frames under way to be done.
     *
     * @return whether they were done within the wait
     */
    @WorkerThread
    synchronized boolean awaitIdle(long timeoutMillis) {
        // The system's own clock, which runs in a test as it does on a device.
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        boolean interrupted = false;
        try {
            while (mWorking > 0) {
                long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (left <= 0) {
                    return false;
                }
                try {
                    wait(left);
                } catch (InterruptedException error) {
                    interrupted = true;
                }
            }
            return true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
