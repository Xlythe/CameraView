package com.xlythe.view.camera.shadow;

import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.media.MediaRecorder;
import android.view.Surface;

import androidx.annotation.Nullable;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.annotation.Resetter;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowMediaRecorder;

/**
 * Remembers what a recording was told that Robolectric's shadow does not: where it was made,
 * whether it was given a microphone, the rate a time-lapse captures at, whether it is paused, and
 * which way its microphone was asked to listen.
 *
 * <p>MediaRecorder hands the location and the capture rate straight to the native recorder, and
 * Robolectric's shadow keeps no record of either, so without this neither can be seen at all. The
 * audio source is kept per recorder by Robolectric, which a test that never sees the recorder
 * cannot read. Pausing and resuming are native calls the shadow has no record of either.</p>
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

    /** The last audio source any recorder was given, or null when none has been. */
    @Nullable private static Integer sAudioSource;

    /** The last capture rate any recorder was given, or null when none has been. */
    @Nullable private static Double sCaptureRate;

    /** The last recorder given a video source, or null when there has been none. */
    @Nullable private static MediaRecorder sLastRecorder;

    /** The recorder this shadows. */
    @RealObject private MediaRecorder mRecorder;

    /** Whether this recorder is paused. */
    private boolean mPaused;

    /** How many times this recorder has been paused. */
    private int mPauses;

    /** How many times this recorder has been resumed. */
    private int mResumes;

    /** The microphone direction this recorder was asked for, or -1 if it was asked for none. */
    private int mMicrophoneDirection = -1;

    @Implementation(minSdk = 24)
    protected void pause() {
        mPaused = true;
        mPauses++;
    }

    @Implementation(minSdk = 24)
    protected void resume() {
        mPaused = false;
        mResumes++;
    }

    /** Whether this recorder is paused. */
    public boolean isPaused() {
        return mPaused;
    }

    /** How many times this recorder has been paused. */
    public int getPauseCount() {
        return mPauses;
    }

    /** How many times this recorder has been resumed. */
    public int getResumeCount() {
        return mResumes;
    }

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

    @Override
    @Implementation
    protected void setAudioSource(int audioSource) {
        super.setAudioSource(audioSource);
        sAudioSource = audioSource;
    }

    @Implementation
    protected void setCaptureRate(double fps) {
        sCaptureRate = fps;
    }

    @Implementation(minSdk = 29)
    protected boolean setPreferredMicrophoneDirection(int direction) {
        mMicrophoneDirection = direction;
        return true;
    }

    /** The microphone direction this recorder was asked for, or -1 if it was asked for none. */
    public int getMicrophoneDirection() {
        return mMicrophoneDirection;
    }

    /** The latitude and longitude the last recording was given, or null for none. */
    @Nullable
    public static float[] getLocation() {
        return sLocation;
    }

    /** The audio source the last recording was given, or null if none was. */
    @Nullable
    public static Integer getLastAudioSource() {
        return sAudioSource;
    }

    /** The capture rate the last recording was given, or null if none was. */
    @Nullable
    public static Double getLastCaptureRate() {
        return sCaptureRate;
    }

    /**
     * Forgets the last location. A static outlives the test that set it, and a {@code @Resetter}
     * here is not called between tests, so a test that reads {@link #getLocation} calls this first.
     */
    public static void forgetLocation() {
        sLocation = null;
        sLastRecorder = null;
    }

    /**
     * Forgets everything, for the same reason as {@link #forgetLocation}. The test application
     * calls it before each test.
     */
    @Resetter
    public static void forgetEverything() {
        sLocation = null;
        sAudioSource = null;
        sCaptureRate = null;
        sLastRecorder = null;
    }
}
