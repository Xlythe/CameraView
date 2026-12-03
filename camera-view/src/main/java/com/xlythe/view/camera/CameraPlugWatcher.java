package com.xlythe.view.camera;

import android.content.Context;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.UiThread;

import java.util.Arrays;

/**
 * Notices cameras being plugged in or out, a USB camera say, while {@link CameraView} is open.
 *
 * <p>The camera service's availability callback also fires as any app opens or closes a camera,
 * this one included, which changes nothing about which cameras there are. So the list of camera
 * ids is compared before and after each callback, and only a change in it is reported.</p>
 *
 * <p>Whichever backend drives the view, the cameras are the camera service's, so one watcher
 * serves them all.</p>
 */
@RequiresApi(21)
@UiThread
final class CameraPlugWatcher {
    /** Log tag shared with CameraView. */
    private static final String TAG = CameraView.class.getSimpleName();

    /** Hears a change in which cameras there are. */
    interface Listener {
        /** Called on the main thread once a camera has been plugged in or out. */
        @UiThread
        void onCamerasChanged();
    }

    /** The camera service. */
    private final CameraManager mCameraManager;
    /** Hears the changes. */
    private final Listener mListener;
    /** Where the camera service calls back. */
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    /** The camera ids at the last look, sorted, or null while not watching. */
    @Nullable
    private String[] mCameraIds;

    /** Hears the camera service, for as long as {@link #start} to {@link #stop}. */
    private final CameraManager.AvailabilityCallback mCallback =
            new CameraManager.AvailabilityCallback() {
                @Override
                public void onCameraAvailable(@NonNull String cameraId) {
                    check();
                }

                @Override
                public void onCameraUnavailable(@NonNull String cameraId) {
                    check();
                }
            };

    CameraPlugWatcher(@NonNull Context context, @NonNull Listener listener) {
        mCameraManager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        mListener = listener;
    }

    /** Starts watching. Does nothing if already watching. */
    void start() {
        if (mCameraIds != null || mCameraManager == null) {
            return;
        }
        mCameraIds = cameraIds();
        mCameraManager.registerAvailabilityCallback(mCallback, mHandler);
    }

    /** Stops watching. Does nothing if not watching. */
    void stop() {
        if (mCameraIds == null) {
            return;
        }
        mCameraIds = null;
        mCameraManager.unregisterAvailabilityCallback(mCallback);
    }

    /** Reports a change in the camera ids since the last look. */
    private void check() {
        String[] before = mCameraIds;
        if (before == null) {
            // A callback already on its way when watching stopped.
            return;
        }
        String[] now = cameraIds();
        if (Arrays.equals(before, now)) {
            return;
        }
        mCameraIds = now;
        mListener.onCamerasChanged();
    }

    /** The camera ids there are now, sorted, so that only a change in the set counts. */
    @NonNull
    private String[] cameraIds() {
        try {
            String[] ids = mCameraManager.getCameraIdList().clone();
            Arrays.sort(ids);
            return ids;
        } catch (CameraAccessException | RuntimeException error) {
            Log.w(TAG, "Unable to list the cameras", error);
            return new String[0];
        }
    }
}
