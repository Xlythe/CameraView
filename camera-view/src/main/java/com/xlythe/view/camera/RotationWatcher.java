package com.xlythe.view.camera;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.view.Display;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;

/**
 * Hears the device's own screen turn, for a preview whose layout doesn't change when it does.
 *
 * <p>A half turn, from one landscape to the other or one portrait to the other, changes neither
 * the view's size nor the activity's configuration, so no layout pass and no recreated activity
 * says the preview has to turn with it. The device's screen is the one the camera's frames are
 * turned by, wherever the view is shown (see {@link CameraView#getDisplayRotation}), so it is the
 * only display listened to.</p>
 */
@RequiresApi(17)
final class RotationWatcher implements DisplayManager.DisplayListener {
    /** Where displays are listed and listened to. */
    @NonNull private final DisplayManager mDisplays;
    /** Called on the main thread each time the device's screen turns. */
    @NonNull private final Runnable mOnTurned;
    /** The device screen's rotation last seen, one of Surface's ROTATION_ constants. */
    private int mRotation;
    /** Whether the listener is registered. */
    private boolean mWatching;

    RotationWatcher(@NonNull Context context, @NonNull Runnable onTurned) {
        mDisplays = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        mOnTurned = onTurned;
    }

    /** Starts listening, from the rotation the screen has now. */
    @MainThread
    void start(@NonNull Handler handler) {
        if (mWatching) {
            return;
        }
        mRotation = currentRotation(0);
        mDisplays.registerDisplayListener(this, handler);
        mWatching = true;
    }

    /** Stops listening. */
    @MainThread
    void stop() {
        if (!mWatching) {
            return;
        }
        mDisplays.unregisterDisplayListener(this);
        mWatching = false;
    }

    @Override
    public void onDisplayAdded(int displayId) {}

    @Override
    public void onDisplayRemoved(int displayId) {}

    @Override
    public void onDisplayChanged(int displayId) {
        if (displayId != Display.DEFAULT_DISPLAY || !mWatching) {
            return;
        }
        int rotation = currentRotation(mRotation);
        if (rotation != mRotation) {
            mRotation = rotation;
            mOnTurned.run();
        }
    }

    /** The device screen's rotation, or the fallback where it can't be read. */
    private int currentRotation(int fallback) {
        Display display = mDisplays.getDisplay(Display.DEFAULT_DISPLAY);
        return display == null ? fallback : display.getRotation();
    }
}
