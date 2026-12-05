package com.xlythe.view.camera.shadow;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Keeps each time a session is asked to stop repeating, on top of everything
 * {@link ShadowCallbackCameraCaptureSession} does.
 *
 * <p>The real call reaches a camera service Robolectric doesn't have. Each stop is kept as the
 * number of one-off requests sent before it, so a test can tell a stop that came before a picture
 * from one after it. Robolectric runs no resetter for a shadow a test names in its own
 * {@code @Config}, so such a test calls {@link #reset} itself.</p>
 */
@Implements(className = "android.hardware.camera2.impl.CameraCaptureSessionImpl",
        isInAndroidSdk = false)
public class ShadowStopCountingCameraCaptureSession extends ShadowCallbackCameraCaptureSession {
    /** For each stop since the last reset, how many one-off requests had been sent before it. */
    private static final List<Integer> sStops = new CopyOnWriteArrayList<>();

    /**
     * For each time a session was asked to stop repeating since the last reset, oldest first, how
     * many one-off requests had been sent before it.
     */
    public static List<Integer> getStops() {
        return sStops;
    }

    /** Forgets the stops kept so far, and everything the session shadow it extends kept. */
    public static void reset() {
        sStops.clear();
        ShadowCallbackCameraCaptureSession.reset();
    }

    @Implementation
    protected void stopRepeating() {
        sStops.add(getCaptures().size());
    }
}
