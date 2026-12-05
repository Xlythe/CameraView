package com.xlythe.view.camera.shadow;

import android.hardware.Camera;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowCamera;

/**
 * A camera that refuses its parameters from {@code unlock()} until a recorder starts with it, as
 * the camera service does: in that gap the camera belongs to no one, and from API 14
 * {@code MediaRecorder.start()} locks it for the app again.
 *
 * <p>Robolectric's own camera answers whether locked or not, which is how reading the camera's
 * frame rates in that gap went unseen. {@link ShadowGeotaggingMediaRecorder} locks it again as
 * it starts.</p>
 */
@Implements(Camera.class)
public class ShadowUnlockedCamera extends ShadowCamera {
    /** Whether the camera is between unlock() and a recorder starting with it. */
    private boolean mUnlocked;

    @Implementation
    @Override
    protected void unlock() {
        super.unlock();
        mUnlocked = true;
    }

    @Implementation
    @Override
    protected void reconnect() {
        super.reconnect();
        mUnlocked = false;
    }

    @Implementation
    @Override
    protected Camera.Parameters getParameters() {
        if (mUnlocked) {
            // What the platform throws when the camera service refuses the call.
            throw new RuntimeException("getParameters failed (empty parameters)");
        }
        return super.getParameters();
    }

    /** Locks the camera for the app again, as a recorder starting with it does. */
    void lockForRecorder() {
        mUnlocked = false;
    }
}
