package com.xlythe.view.camera.shadow;

import android.os.Looper;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Keeps each time a session is stopped, aborted or closed, and on which thread, on top of
 * everything {@link ShadowCallbackCameraCaptureSession} does; and holds an abort back for a test
 * that stands in for a HAL slow to flush, or a stop off the main thread for one slow to stop.
 *
 * <p>Robolectric runs no resetter for a shadow a test names in its own {@code @Config}, so such
 * a test calls {@link #reset} itself.</p>
 */
@Implements(className = "android.hardware.camera2.impl.CameraCaptureSessionImpl",
        isInAndroidSdk = false)
public class ShadowRetiringCameraCaptureSession extends ShadowCallbackCameraCaptureSession {
    /** How long a held step waits at most, so a test that forgets to let it go still ends. */
    private static final long HOLD_SECONDS = 10;

    /** Each step since the last reset, oldest first, with where it ran. */
    private static final List<String> sEvents = new CopyOnWriteArrayList<>();

    /** What a held abort waits on, or null while aborts return at once. */
    private static volatile CountDownLatch sAbortHold;

    /** What a held stop off the main thread waits on, or null while stops return at once. */
    private static volatile CountDownLatch sStopHold;

    /** Whether a close reports onClosed only once {@link #releaseCloses} is called. */
    private static volatile boolean sHoldCloses;

    /** The reports of each close held back, oldest first. */
    private static final List<Runnable> sHeldCloses = new CopyOnWriteArrayList<>();

    /**
     * Each stop, abort and close since the last reset, oldest first, as "abortCaptures off main",
     * say, and whatever a test added with {@link #record}.
     */
    public static List<String> getEvents() {
        return new ArrayList<>(sEvents);
    }

    /** Keeps a step of a test's own beside the session's, with where it ran. */
    public static void record(String event) {
        boolean main = Thread.currentThread() == Looper.getMainLooper().getThread();
        sEvents.add(event + (main ? " on main" : " off main"));
    }

    /** Has every abort from now on wait until {@link #releaseAborts}. */
    public static void holdAborts() {
        sAbortHold = new CountDownLatch(1);
    }

    /** Lets every held abort return. */
    public static void releaseAborts() {
        CountDownLatch hold = sAbortHold;
        sAbortHold = null;
        if (hold != null) {
            hold.countDown();
        }
    }

    /**
     * Has every stop of the repeating request off the main thread from now on wait until
     * {@link #releaseStops}. One on the main thread goes ahead, as holding it would hold the test.
     */
    public static void holdStops() {
        sStopHold = new CountDownLatch(1);
    }

    /** Lets every held stop return. */
    public static void releaseStops() {
        CountDownLatch hold = sStopHold;
        sStopHold = null;
        if (hold != null) {
            hold.countDown();
        }
    }

    /**
     * Has every close from now on report onClosed only once {@link #releaseCloses} is called, as
     * a camera that hands its last requests back after the abort does.
     */
    public static void holdCloses() {
        sHoldCloses = true;
    }

    /** Reports every held close, and each one after at once. */
    public static void releaseCloses() {
        sHoldCloses = false;
        List<Runnable> held = new ArrayList<>(sHeldCloses);
        sHeldCloses.clear();
        for (Runnable report : held) {
            report.run();
        }
    }

    /** Lets held aborts go and forgets the steps kept, and everything the shadow it extends kept. */
    public static void reset() {
        releaseAborts();
        releaseStops();
        sHoldCloses = false;
        sHeldCloses.clear();
        sEvents.clear();
        ShadowCallbackCameraCaptureSession.reset();
    }

    @Implementation
    protected void stopRepeating() {
        record("stopRepeating");
        CountDownLatch hold = sStopHold;
        if (hold != null && Thread.currentThread() != Looper.getMainLooper().getThread()) {
            await(hold);
        }
    }

    @Implementation
    protected void abortCaptures() {
        record("abortCaptures");
        CountDownLatch hold = sAbortHold;
        if (hold != null) {
            await(hold);
        }
    }

    /** Waits for a hold to be let go, or for {@link #HOLD_SECONDS}. */
    private static void await(CountDownLatch hold) {
        try {
            hold.await(HOLD_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Implementation
    @Override
    protected void close() {
        record("close");
        if (sHoldCloses) {
            sHeldCloses.add(super::close);
            return;
        }
        super.close();
    }

    /**
     * Does nothing. The platform's finalizer closes the session, which here would keep a close
     * among the steps whenever the garbage collector reached a dropped session: on the
     * collector's thread, from this test or an earlier one, between any two of a test's steps.
     */
    @Implementation
    protected void finalize() {}
}
