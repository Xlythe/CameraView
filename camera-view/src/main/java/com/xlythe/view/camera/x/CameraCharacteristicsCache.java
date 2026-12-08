package com.xlythe.view.camera.x;

import android.content.Context;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.WorkerThread;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Each camera's characteristics, whole, by camera id.
 *
 * <p>Asking the camera service for them is a binder call, which a busy or paused camera HAL
 * holds for as long as it takes to answer: seconds, on a cold start. They don't change for an
 * id, so each is fetched once, off the main thread, and the main thread only reads what has
 * been fetched.</p>
 */
@RequiresApi(21)
final class CameraCharacteristicsCache {
    private static final String TAG = "CameraXCharacteristics";

    /** The application, whose camera service the characteristics come from. */
    @NonNull private final Context mContext;
    /** The characteristics fetched so far, by camera id, physical cameras' among them. */
    private final Map<String, CameraCharacteristics> mCharacteristics = new ConcurrentHashMap<>();

    CameraCharacteristicsCache(@NonNull Context context) {
        mContext = context.getApplicationContext();
    }

    /** A camera's characteristics if they have been fetched, or null. Never asks the service. */
    @AnyThread
    @Nullable
    CameraCharacteristics peek(@NonNull String cameraId) {
        return mCharacteristics.get(cameraId);
    }

    /**
     * A camera's characteristics, asking the camera service for them if they haven't been
     * fetched. That is a binder call, which a busy HAL holds: the main thread makes it only
     * where it can't be held, before any camera is open.
     *
     * @return null where the camera can't report them
     */
    @AnyThread
    @Nullable
    CameraCharacteristics get(@NonNull String cameraId) {
        CameraCharacteristics characteristics = mCharacteristics.get(cameraId);
        if (characteristics != null) {
            return characteristics;
        }
        CameraManager manager = cameraManager();
        if (manager == null) {
            return null;
        }
        try {
            characteristics = manager.getCameraCharacteristics(cameraId);
        } catch (CameraAccessException | RuntimeException error) {
            Log.w(TAG, "Camera " + cameraId + " cannot report its characteristics", error);
            return null;
        }
        mCharacteristics.put(cameraId, characteristics);
        return characteristics;
    }

    /**
     * Fetches every camera the camera service lists, and each physical camera behind one, so
     * that what the main thread reads later is already here.
     */
    @WorkerThread
    void fetchAll() {
        CameraManager manager = cameraManager();
        if (manager == null) {
            return;
        }
        String[] cameraIds;
        try {
            cameraIds = manager.getCameraIdList();
        } catch (CameraAccessException | RuntimeException error) {
            Log.w(TAG, "Unable to list the cameras", error);
            return;
        }
        for (String cameraId : cameraIds) {
            CameraCharacteristics characteristics = get(cameraId);
            if (characteristics != null && Build.VERSION.SDK_INT >= 28) {
                for (String physicalId : characteristics.getPhysicalCameraIds()) {
                    get(physicalId);
                }
            }
        }
    }

    @Nullable
    private CameraManager cameraManager() {
        return (CameraManager) mContext.getSystemService(Context.CAMERA_SERVICE);
    }
}
