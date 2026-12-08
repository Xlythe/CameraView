package com.xlythe.view.camera.shadow;

import android.hardware.Camera;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * A camera that stops calling the app back from {@code unlock()} until the app reconnects, as the
 * camera service does: unlocking forgets the app's callbacks, and {@code lock()} takes the camera
 * back without them, so a picture taken after it is never reported. A recorder that starts with
 * the camera reconnects it for the app.
 *
 * <p>Robolectric's camera calls back whatever was done to it, which is how a picture after a
 * refused recording waiting forever went unseen. Pictures are delivered as by
 * {@link ShadowSlowPictureCamera}: call its {@code reset()} before each test.</p>
 */
@Implements(Camera.class)
public class ShadowCallbackDroppingCamera extends ShadowSlowPictureCamera {
    /** Whether the camera service has forgotten the app's callbacks. */
    private boolean mCallbacksDropped;

    @Implementation
    @Override
    protected void unlock() {
        super.unlock();
        mCallbacksDropped = true;
    }

    @Implementation
    @Override
    protected void reconnect() {
        super.reconnect();
        mCallbacksDropped = false;
    }

    @Implementation
    @Override
    protected void takePicture(Camera.ShutterCallback shutter, Camera.PictureCallback raw,
            Camera.PictureCallback jpeg) {
        if (mCallbacksDropped) {
            // The camera takes it, but neither the shutter nor the picture reaches the app.
            return;
        }
        super.takePicture(shutter, raw, jpeg);
    }
}
