package com.xlythe.view.camera;

import android.content.Context;
import android.hardware.Camera;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.os.Build;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;

/**
 * Which cameras each backend can open, read from the device without a backend running. Each
 * backend answers {@link CameraView#hasCamera(CameraView.LensFacing)} from here, so
 * {@link CameraView#hasCamera(Context, CameraView.LensFacing)} gives the same answer before
 * there is a view.
 *
 * <p>This class names no androidx.camera type, so it is in the core build too, which leaves
 * CameraX out.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class CameraLists {
    /** Log tag shared with CameraView. */
    private static final String TAG = CameraView.class.getSimpleName();

    private CameraLists() {}

    /**
     * Whether the camera service lists a camera facing this way, which the Camera2 backend can
     * open. A camera plugged into the device reports itself external from API 23.
     */
    @AnyThread
    @RequiresApi(21)
    public static boolean camera2Has(
            @NonNull Context context, @NonNull CameraView.LensFacing lensFacing) {
        return CameraService.has(context, camera2Facing(lensFacing), false);
    }

    /**
     * Whether the camera service lists a camera facing this way that CameraX lists too: cameras
     * 0 and 1, and any other that streams frames, which a depth-only camera doesn't (CameraX's
     * CameraCompatibilityFilter). The CameraX backend answers with this until CameraX has
     * started, and with CameraX's own list after.
     */
    @AnyThread
    @RequiresApi(21)
    public static boolean cameraXHas(
            @NonNull Context context, @NonNull CameraView.LensFacing lensFacing) {
        return CameraService.has(context, camera2Facing(lensFacing), true);
    }

    /** Whether the old camera API lists a camera facing this way. It never lists one plugged in. */
    @AnyThread
    public static boolean legacyHas(@NonNull CameraView.LensFacing lensFacing) {
        if (lensFacing == CameraView.LensFacing.EXTERNAL) {
            return false;
        }
        int facing = lensFacing == CameraView.LensFacing.FRONT
                ? Camera.CameraInfo.CAMERA_FACING_FRONT : Camera.CameraInfo.CAMERA_FACING_BACK;
        int numberOfCameras = Camera.getNumberOfCameras();
        for (int i = 0; i < numberOfCameras; i++) {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(i, info);
            if (info.facing == facing) {
                return true;
            }
        }
        return false;
    }

    /**
     * The Camera2 lens facing for ours. A camera plugged into the device reports
     * LENS_FACING_EXTERNAL from API 23; before it there is no such camera, and -1 matches none.
     */
    @AnyThread
    @RequiresApi(21)
    public static int camera2Facing(@NonNull CameraView.LensFacing lensFacing) {
        switch (lensFacing) {
            case FRONT:
                return CameraCharacteristics.LENS_FACING_FRONT;
            case EXTERNAL:
                return Build.VERSION.SDK_INT >= 23
                        ? CameraCharacteristics.LENS_FACING_EXTERNAL : -1;
            case BACK:
            default:
                return CameraCharacteristics.LENS_FACING_BACK;
        }
    }

    /**
     * The camera service's list. A class of its own, because catching CameraAccessException in
     * CameraLists would stop CameraLists loading below API 19, where the old camera API still
     * needs it.
     */
    @RequiresApi(21)
    private static final class CameraService {
        private CameraService() {}

        /**
         * Whether the camera service lists a camera with this Camera2 lens facing.
         *
         * @param onlyStreaming whether to leave out a camera other than 0 and 1 that doesn't
         *                      stream frames, as CameraX does
         */
        static boolean has(@NonNull Context context, int lensFacing, boolean onlyStreaming) {
            CameraManager manager =
                    (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            if (manager == null) {
                return false;
            }
            String[] cameraIds;
            try {
                cameraIds = manager.getCameraIdList();
            } catch (CameraAccessException | RuntimeException error) {
                Log.w(TAG, "Unable to list the cameras", error);
                return false;
            }
            for (String cameraId : cameraIds) {
                try {
                    CameraCharacteristics characteristics =
                            manager.getCameraCharacteristics(cameraId);
                    Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
                    if (facing != null && facing == lensFacing && (!onlyStreaming
                            || "0".equals(cameraId) || "1".equals(cameraId)
                            || streams(characteristics))) {
                        return true;
                    }
                } catch (CameraAccessException | RuntimeException error) {
                    // One camera that can't be read doesn't hide the others, as the Camera2
                    // backend skips it when it picks a camera.
                    Log.w(TAG, "Unable to inspect camera " + cameraId, error);
                }
            }
            return false;
        }

        /** Whether a camera says it streams frames, as CameraX asks of all but cameras 0 and 1. */
        private static boolean streams(@NonNull CameraCharacteristics characteristics) {
            int[] capabilities =
                    characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
            if (capabilities == null) {
                return false;
            }
            for (int capability : capabilities) {
                if (capability
                        == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE) {
                    return true;
                }
            }
            return false;
        }
    }
}
