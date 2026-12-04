package com.xlythe.view.camera;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * What the camera is doing as it frames, for a pro camera's readout: the ISO and exposure time it
 * exposes at, where it is focused, and the colour temperature it balances for, whether the camera
 * chose them or the app did. A reading the camera does not report is 0, or NaN for the focus.
 *
 * @see CameraView#setOnCameraReadingsListener
 */
@AnyThread
public final class CameraReadings {
    /** The ISO, or 0 where the camera does not say. */
    private final int mIso;

    /** The exposure time in nanoseconds, or 0 where the camera does not say. */
    private final long mExposureTimeNanos;

    /** Where the lens is focused, in diopters, or NaN where the camera does not say. */
    private final float mFocusDistance;

    /** The colour temperature balanced for, in kelvin, or 0 where the camera does not say. */
    private final int mColorTemperature;

    CameraReadings(int iso, long exposureTimeNanos, float focusDistance, int colorTemperature) {
        mIso = iso;
        mExposureTimeNanos = exposureTimeNanos;
        mFocusDistance = focusDistance;
        mColorTemperature = colorTemperature;
    }

    /** The ISO the camera exposes at, or 0 where it does not say. */
    public int getIso() {
        return mIso;
    }

    /**
     * How long each frame is exposed for, in the unit asked for, or 0 where the camera does not
     * say. A unit coarser than the exposure rounds down, so ask in microseconds or nanoseconds
     * for a fast shutter.
     */
    public long getExposureTime(@NonNull TimeUnit unit) {
        return unit.convert(mExposureTimeNanos, TimeUnit.NANOSECONDS);
    }

    /**
     * Where the lens is focused, in diopters (one over the distance in metres): 0 is infinity.
     * NaN where the camera does not say, and only ordered rather than in metres on a camera that
     * does not calibrate its focus.
     */
    public float getFocusDistance() {
        return mFocusDistance;
    }

    /** The colour temperature the camera balances for, in kelvin, or 0 where it does not say. */
    public int getColorTemperature() {
        return mColorTemperature;
    }

    @Override
    public boolean equals(@Nullable Object other) {
        if (!(other instanceof CameraReadings)) {
            return false;
        }
        CameraReadings readings = (CameraReadings) other;
        return mIso == readings.mIso && mExposureTimeNanos == readings.mExposureTimeNanos
                && Float.compare(mFocusDistance, readings.mFocusDistance) == 0
                && mColorTemperature == readings.mColorTemperature;
    }

    @Override
    public int hashCode() {
        // By hand, since Objects.hash needs API 19.
        int hash = mIso;
        hash = 31 * hash + (int) (mExposureTimeNanos ^ (mExposureTimeNanos >>> 32));
        hash = 31 * hash + Float.floatToIntBits(mFocusDistance);
        return 31 * hash + mColorTemperature;
    }

    @NonNull
    @Override
    public String toString() {
        return String.format(Locale.US, "CameraReadings{iso=%d, exposureTime=%d ns, focus=%s D,"
                + " colorTemperature=%d K}", mIso, mExposureTimeNanos, mFocusDistance,
                mColorTemperature);
    }
}
