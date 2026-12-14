package com.xlythe.view.camera.shadow;

import android.hardware.Camera;
import android.os.Looper;

import androidx.annotation.Nullable;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowCamera;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A camera whose release takes as long as the test says, as a phone's camera service takes a
 * few hundred milliseconds to tear a camera down. Only a release off the main thread is held: one
 * on the main thread is recorded as such and goes through, so the test fails rather than hangs.
 * Every open and finished release is recorded in order, so a test can tell which came first.
 * Pictures are held as {@link ShadowSlowPictureCamera} holds them.
 *
 * <p>Only cameras opened since the last {@link #reset()} count. A camera left over from an earlier
 * test is released again when it is garbage collected, on the finalizer's thread and at any
 * time, which is no event of this test's.</p>
 *
 * <p>Its state is static, as the camera service's is: call {@link #reset()} before each test.</p>
 */
@Implements(Camera.class)
public class ShadowHeldReleaseCamera extends ShadowSlowPictureCamera {
    /** How long a held release waits for the test before failing it. */
    private static final long HOLD_SECONDS = 5;

    /** Holds each release off the main thread until counted down, or null to hold none. */
    @Nullable
    private static volatile CountDownLatch sHold;

    /** What the cameras have done, in order: "open" and the camera's id, or "release". */
    private static final List<String> sEvents = Collections.synchronizedList(new ArrayList<>());

    /** Whether any camera has been released on the main thread. */
    private static volatile boolean sReleasedOnMain;

    /** The cameras opened since the last reset, whose releases count. */
    private static final Set<Camera> sOpened =
            Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));

    /** The camera this shadows. */
    @RealObject
    private Camera mRealCamera;

    /** Holds no release, and forgets every open and release made. */
    public static void reset() {
        ShadowSlowPictureCamera.reset();
        sHold = null;
        sEvents.clear();
        sReleasedOnMain = false;
        sOpened.clear();
    }

    /** Holds every release off the main thread until {@link #letReleasesGo()}. */
    public static void holdReleases() {
        sHold = new CountDownLatch(1);
    }

    /** Lets the releases held go, and holds none from now on. */
    public static void letReleasesGo() {
        CountDownLatch hold = sHold;
        sHold = null;
        if (hold != null) {
            hold.countDown();
        }
    }

    /** What the cameras have done, in order. */
    public static List<String> getEvents() {
        synchronized (sEvents) {
            return new ArrayList<>(sEvents);
        }
    }

    /** Whether any camera has been released on the main thread. */
    public static boolean wasReleasedOnMain() {
        return sReleasedOnMain;
    }

    @Implementation
    protected static Camera open(int cameraId) {
        sEvents.add("open " + cameraId);
        Camera camera = ShadowCamera.open(cameraId);
        sOpened.add(camera);
        return camera;
    }

    @Implementation
    @Override
    protected void release() {
        if (!sOpened.contains(mRealCamera)) {
            super.release();
            return;
        }
        boolean onMain = Looper.getMainLooper().isCurrentThread();
        if (onMain) {
            sReleasedOnMain = true;
        }
        CountDownLatch hold = sHold;
        if (hold != null && !onMain) {
            try {
                if (!hold.await(HOLD_SECONDS, TimeUnit.SECONDS)) {
                    throw new AssertionError("a held release was never let go");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        sEvents.add("release");
        super.release();
    }
}
