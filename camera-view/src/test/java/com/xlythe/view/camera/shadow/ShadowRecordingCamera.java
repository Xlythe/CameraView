package com.xlythe.view.camera.shadow;

import android.hardware.Camera;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowCamera;

/**
 * A camera that stops handing out preview frames once a recording has had it, as the camera
 * service does: starting a recording turns the preview callback off, and stopping it leaves it
 * off, though the callback is still set on the app's side. Setting a callback again turns it back
 * on.
 *
 * <p>Robolectric's MediaRecorder never touches the camera, so the camera being unlocked for one
 * stands in for the recording starting.</p>
 */
@Implements(Camera.class)
public class ShadowRecordingCamera extends ShadowCamera {
    /** Whether the camera would send its next preview frame to the callback. */
    private boolean mCallbackOn;

    @Implementation
    @Override
    protected void setPreviewCallback(Camera.PreviewCallback cb) {
        super.setPreviewCallback(cb);
        mCallbackOn = cb != null;
    }

    @Implementation
    @Override
    protected void setPreviewCallbackWithBuffer(Camera.PreviewCallback cb) {
        super.setPreviewCallbackWithBuffer(cb);
        mCallbackOn = cb != null;
    }

    @Implementation
    @Override
    protected void unlock() {
        super.unlock();
        mCallbackOn = false;
    }

    /** Hands a preview frame to the callback, if the camera would still send it one. */
    public void deliverPreviewFrame(byte[] data) {
        if (mCallbackOn) {
            invokePreviewCallback(data);
        }
    }
}
