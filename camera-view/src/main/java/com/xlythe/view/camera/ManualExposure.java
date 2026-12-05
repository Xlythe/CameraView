package com.xlythe.view.camera;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;

/**
 * The ISO and exposure time a camera is asked for, from the app's choices: both fixed, one fixed
 * and the other worked out, or neither, which leaves exposure to the camera.
 *
 * <p>With one fixed, the other is worked out to keep the exposure the camera's own metering last
 * chose, shifted by the exposure compensation: the camera's automatic exposure is off, so nothing
 * else could follow the scene. A preview can't expose a frame for longer than it shows one, so a
 * long exposure is the picture's alone, and the preview makes up the light it lacks with ISO,
 * as far as the camera's range goes.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
@AnyThread
public final class ManualExposure {
    /** An ISO left to work out, or to the camera. */
    public static final int AUTO_ISO = 0;

    /** An exposure time left to work out, or to the camera. */
    public static final long AUTO_TIME = 0;

    /** The ISO to ask for. */
    public final int iso;

    /** The exposure time to ask for, in nanoseconds. */
    public final long exposureTimeNanos;

    private ManualExposure(int iso, long exposureTimeNanos) {
        this.iso = iso;
        this.exposureTimeNanos = exposureTimeNanos;
    }

    /**
     * What to ask for, or null to leave exposure to the camera.
     *
     * @param iso the app's ISO, or {@link #AUTO_ISO}
     * @param exposureTimeNanos the app's exposure time, or {@link #AUTO_TIME}
     * @param meteredIso the ISO the camera's own metering last chose, or 0 if unknown
     * @param meteredTimeNanos the exposure time it last chose, or 0 if unknown
     * @param compensationEv the exposure compensation, in stops
     * @param minIso the lowest ISO the camera takes
     * @param maxIso the highest
     * @param minTimeNanos the shortest exposure time it takes
     * @param maxTimeNanos the longest the frame being asked for may take
     */
    @Nullable
    public static ManualExposure of(int iso, long exposureTimeNanos, int meteredIso,
            long meteredTimeNanos, float compensationEv, int minIso, int maxIso,
            long minTimeNanos, long maxTimeNanos) {
        if (iso == AUTO_ISO && exposureTimeNanos == AUTO_TIME) {
            return null;
        }
        // The light the metering wanted, in ISO-nanoseconds, brighter or darker as compensated.
        double wanted = (double) meteredIso * meteredTimeNanos * Math.pow(2, compensationEv);
        int chosenIso = iso;
        long chosenTime = exposureTimeNanos;
        if (chosenIso == AUTO_ISO) {
            chosenIso = wanted > 0 ? (int) Math.round(wanted / chosenTime) : minIso;
        } else if (chosenTime == AUTO_TIME) {
            chosenTime = wanted > 0 ? Math.round(wanted / chosenIso) : minTimeNanos;
        }
        return new ManualExposure(clamp(chosenIso, minIso, maxIso),
                clamp(chosenTime, minTimeNanos, maxTimeNanos));
    }

    /**
     * The same light within a preview frame's time: the exposure held to {@code maxTimeNanos},
     * and the ISO raised to make up for what it lost, up to {@code maxIso}.
     */
    @NonNull
    public ManualExposure withinFrame(long maxTimeNanos, int maxIso) {
        if (exposureTimeNanos <= maxTimeNanos) {
            return this;
        }
        double gain = (double) exposureTimeNanos / maxTimeNanos;
        return new ManualExposure(clamp((int) Math.round(iso * gain), iso, maxIso), maxTimeNanos);
    }

    private static int clamp(int value, int least, int most) {
        return Math.max(least, Math.min(most, value));
    }

    private static long clamp(long value, long least, long most) {
        return Math.max(least, Math.min(most, value));
    }

    @NonNull
    @Override
    public String toString() {
        return "ISO " + iso + ", " + exposureTimeNanos + " ns";
    }
}
