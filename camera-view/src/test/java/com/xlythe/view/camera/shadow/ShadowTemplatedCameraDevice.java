package com.xlythe.view.camera.shadow;

import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CaptureRequest;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowCameraDeviceImpl;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Builds requests that carry their template's capture intent, as a real camera's templates do,
 * and keeps the templates asked for.
 *
 * <p>Robolectric's own requests start empty, so a test cannot tell which template a request was
 * built from, nor whether the backend overrode the intent a template sets. Robolectric runs no
 * resetter for a shadow a test names in its own {@code @Config}, so such a test calls
 * {@link #reset} itself.</p>
 */
@Implements(className = "android.hardware.camera2.impl.CameraDeviceImpl", isInAndroidSdk = false)
public class ShadowTemplatedCameraDevice extends ShadowCameraDeviceImpl {
    /** Every template a request was built from, oldest first. */
    private static final List<Integer> sTemplates = new CopyOnWriteArrayList<>();

    /** Every template a request was built from since the last reset, oldest first. */
    public static List<Integer> getTemplates() {
        return sTemplates;
    }

    /** Forgets the templates asked for so far. */
    public static void reset() {
        sTemplates.clear();
    }

    @Implementation
    @Override
    protected CaptureRequest.Builder createCaptureRequest(int templateType) {
        CaptureRequest.Builder builder = super.createCaptureRequest(templateType);
        sTemplates.add(templateType);
        Integer intent = intentOf(templateType);
        if (intent != null) {
            builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT, intent);
        }
        return builder;
    }

    /** The capture intent a template sets, by its documentation. */
    private static Integer intentOf(int templateType) {
        switch (templateType) {
            case CameraDevice.TEMPLATE_PREVIEW:
                return CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW;
            case CameraDevice.TEMPLATE_STILL_CAPTURE:
                return CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE;
            case CameraDevice.TEMPLATE_RECORD:
                return CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD;
            case CameraDevice.TEMPLATE_VIDEO_SNAPSHOT:
                return CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_SNAPSHOT;
            case CameraDevice.TEMPLATE_ZERO_SHUTTER_LAG:
                return CaptureRequest.CONTROL_CAPTURE_INTENT_ZERO_SHUTTER_LAG;
            case CameraDevice.TEMPLATE_MANUAL:
                return CaptureRequest.CONTROL_CAPTURE_INTENT_MANUAL;
            default:
                return null;
        }
    }
}
