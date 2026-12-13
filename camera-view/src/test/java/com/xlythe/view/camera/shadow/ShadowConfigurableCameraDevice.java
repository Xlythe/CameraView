package com.xlythe.view.camera.shadow;

import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.Resetter;
import org.robolectric.shadows.ShadowCameraDeviceImpl;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Adds {@code isSessionConfigurationSupported} to Robolectric's camera device shadow.
 *
 * <p>Robolectric shadows {@code createCaptureSession} but not the query that asks whether a
 * configuration would succeed, so a caller that probes before committing has no way to exercise
 * either answer. The real method reaches the camera service and throws off-device, which pushes
 * every test down the "could not be determined" path.</p>
 *
 * <p>The answer defaults to false, matching a device that cannot be asked, and
 * {@link #setSessionConfigurationSupported} makes it true. Every configuration passed to the
 * query is recorded, so a test can assert what was actually probed rather than only what came
 * back. So is every configuration a session was built from.</p>
 */
@Implements(className = "android.hardware.camera2.impl.CameraDeviceImpl", isInAndroidSdk = false)
public class ShadowConfigurableCameraDevice extends ShadowCameraDeviceImpl {
    private static boolean sSupported = false;
    private static final List<SessionConfiguration> sProbed = new ArrayList<>();
    /** Every configuration a session was built from, oldest first. */
    private static final List<SessionConfiguration> sCreated = new ArrayList<>();
    /** Every session built, by either form of createCaptureSession, oldest first. */
    private static final List<Session> sSessions = Collections.synchronizedList(new ArrayList<>());
    /** What the next session asked for fails with, or null for it to be built. */
    private static volatile CameraAccessException sNextFailure;
    /** Holds sessions asked for off the main thread until released, or null to let them by. */
    private static volatile CountDownLatch sHold;
    /** How many sessions are waiting on {@link #sHold}. */
    private static final AtomicInteger sHeld = new AtomicInteger();
    /** How long a held session waits for its release before going ahead anyway. */
    private static final long HOLD_LIMIT_SECONDS = 10;

    /** One session the code under test built: its surfaces, and the profile each streams in. */
    public static final class Session {
        /** The surfaces, in the order given. */
        public final List<Surface> surfaces = new ArrayList<>();
        /** The dynamic range profile of each surface, 1 (STANDARD) for a plain surface. */
        public final List<Long> profiles = new ArrayList<>();
        /** Whether it was asked for on the main thread, which the HAL's wait would hold. */
        public final boolean askedOnMainThread = Looper.myLooper() == Looper.getMainLooper();
    }

    /** Sets what the camera will answer for any configuration it is asked about. */
    public static void setSessionConfigurationSupported(boolean supported) {
        sSupported = supported;
    }

    /** Every configuration the code under test probed, oldest first. */
    public static List<SessionConfiguration> getProbedConfigurations() {
        return new ArrayList<>(sProbed);
    }

    /** Every configuration a session was built from, oldest first. */
    public static List<SessionConfiguration> getCreatedConfigurations() {
        return new ArrayList<>(sCreated);
    }

    /** Every session built, from a configuration or a list of surfaces, oldest first. */
    public static List<Session> getSessions() {
        synchronized (sSessions) {
            return new ArrayList<>(sSessions);
        }
    }

    /** Fails the next session asked for, as a device that throws from createCaptureSession. */
    public static void failNextSession(CameraAccessException failure) {
        sNextFailure = failure;
    }

    /**
     * Holds every session asked for off the main thread until {@link #releaseSessions}, as a HAL
     * that is slow to drain holds createCaptureSession. One asked for on the main thread goes
     * ahead, as holding it would hold the test.
     */
    public static void holdSessionsOffMainThread() {
        sHold = new CountDownLatch(1);
    }

    /** Lets every held session, and any asked for after, go ahead. */
    public static void releaseSessions() {
        CountDownLatch hold = sHold;
        sHold = null;
        if (hold != null) {
            hold.countDown();
        }
    }

    /** How many sessions are waiting on the hold right now. */
    public static int getHeldSessions() {
        return sHeld.get();
    }

    /** Waits on the hold, if there is one and this isn't the main thread. */
    private static void awaitRelease() {
        CountDownLatch hold = sHold;
        if (hold == null || Looper.myLooper() == Looper.getMainLooper()) {
            return;
        }
        sHeld.incrementAndGet();
        try {
            hold.await(HOLD_LIMIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            sHeld.decrementAndGet();
        }
    }

    /** Throws the failure {@link #failNextSession} set, once. */
    private static void throwAnyFailure() throws CameraAccessException {
        CameraAccessException failure = sNextFailure;
        sNextFailure = null;
        if (failure != null) {
            throw failure;
        }
    }

    @Resetter
    public static void reset() {
        sSupported = false;
        sProbed.clear();
        sCreated.clear();
        sSessions.clear();
        sNextFailure = null;
        releaseSessions();
    }

    @Implementation
    @Override
    protected void createCaptureSession(List<Surface> outputs,
            CameraCaptureSession.StateCallback callback, Handler handler)
            throws CameraAccessException {
        awaitRelease();
        throwAnyFailure();
        Session session = new Session();
        for (Surface surface : outputs) {
            session.surfaces.add(surface);
            session.profiles.add(1L);
        }
        sSessions.add(session);
        super.createCaptureSession(outputs, callback, handler);
    }

    @Implementation
    @Override
    protected void createCaptureSession(SessionConfiguration configuration)
            throws CameraAccessException {
        awaitRelease();
        throwAnyFailure();
        sCreated.add(configuration);
        Session session = new Session();
        for (OutputConfiguration output : configuration.getOutputConfigurations()) {
            session.surfaces.add(output.getSurface());
            session.profiles.add(Build.VERSION.SDK_INT >= 33 ? output.getDynamicRangeProfile() : 1L);
        }
        sSessions.add(session);
        super.createCaptureSession(configuration);
    }

    @Implementation
    protected boolean isSessionConfigurationSupported(SessionConfiguration configuration) {
        sProbed.add(configuration);
        return sSupported;
    }
}
