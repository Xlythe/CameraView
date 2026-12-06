package com.xlythe.view.camera.shadow;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Counts the times a session is asked to abort its captures, on top of everything
 * {@link ShadowCallbackCameraCaptureSession} does.
 *
 * <p>The real abort reaches a camera service Robolectric doesn't have, and throws, which the
 * backend catches and logs; so without this a test cannot tell an abort that was asked for from
 * one that wasn't. Robolectric runs no resetter for a shadow a test names in its own
 * {@code @Config}, so such a test calls {@link #reset} itself.</p>
 */
@Implements(className = "android.hardware.camera2.impl.CameraCaptureSessionImpl",
        isInAndroidSdk = false)
public class ShadowAbortCountingCameraCaptureSession extends ShadowCallbackCameraCaptureSession {
    /** How many times any session has been asked to abort its captures. */
    private static final AtomicInteger sAborts = new AtomicInteger();

    /** How many times any session has been asked to abort its captures since the last reset. */
    public static int getAbortCount() {
        return sAborts.get();
    }

    /** Forgets the aborts counted so far, and everything the session shadow it extends kept. */
    public static void reset() {
        sAborts.set(0);
        ShadowCallbackCameraCaptureSession.reset();
    }

    @Implementation
    protected void abortCaptures() {
        sAborts.incrementAndGet();
    }
}
