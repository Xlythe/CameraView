package com.xlythe.view.camera.shadow;

import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.media.MediaRecorder;
import android.view.Surface;

import androidx.annotation.Nullable;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowMediaRecorder;

/**
 * Remembers where a recording was told it was made.
 *
 * <p>MediaRecorder hands the location straight to the native recorder, and Robolectric's shadow
 * keeps no record of it, so without this a recording's location cannot be seen at all.</p>
 *
 * <p>Its input surface is a new Surface object on every call, as the platform's is, so code that
 * tells surfaces apart by the object it was given is tested against that.</p>
 *
 * <p>Starting locks a {@link ShadowUnlockedCamera} it was given for the app again, as
 * {@code start()} does from API 14.</p>
 */
@Implements(MediaRecorder.class)
public class ShadowGeotaggingMediaRecorder extends ShadowMediaRecorder {
    /** The latitude and longitude of the last call, or null when there has been none. */
    @Nullable private static float[] sLocation;

    /** The last recorder given a video source, or null when there has been none. */
    @Nullable private static MediaRecorder sLastRecorder;

    /** The recorder this shadows. */
    @RealObject private MediaRecorder mRecorder;

    @Implementation
    @Override
    protected Surface getSurface() {
        super.getSurface();
        return new Surface(new SurfaceTexture(0));
    }

    @Implementation
    @Override
    protected void start() {
        super.start();
        Camera camera = getCamera();
        if (camera != null && Shadow.extract(camera) instanceof ShadowUnlockedCamera) {
            ((ShadowUnlockedCamera) Shadow.extract(camera)).lockForRecorder();
        }
    }

    @Implementation
    @Override
    protected void setVideoSource(int videoSource) {
        sLastRecorder = mRecorder;
        super.setVideoSource(videoSource);
    }

    /** The last recorder given a video source, or null for none since {@link #forgetLocation}. */
    @Nullable
    public static MediaRecorder getLastRecorder() {
        return sLastRecorder;
    }

    @Implementation
    protected void setLocation(float latitude, float longitude) {
        sLocation = new float[] {latitude, longitude};
    }

    /** The latitude and longitude the last recording was given, or null for none. */
    @Nullable
    public static float[] getLocation() {
        return sLocation;
    }

    /**
     * Forgets the last location. A static outlives the test that set it, and a {@code @Resetter}
     * here is not called between tests, so a test that reads {@link #getLocation} calls this first.
     */
    public static void forgetLocation() {
        sLocation = null;
        sLastRecorder = null;
    }
}
