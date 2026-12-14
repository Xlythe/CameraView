package com.xlythe.view.camera;

import android.content.Context;
import android.hardware.GeomagneticField;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;

import androidx.annotation.AnyThread;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

/**
 * Follows which way the device points while the camera is open, from gravity and the earth's
 * magnetic field, so that a capture can record how far above the horizontal its lens pointed and
 * which way it faced.
 *
 * <p>The elevation needs gravity alone: it is the angle between the lens axis and the horizontal.
 * The heading needs the magnetic field too, which points to magnetic north. Where the device's
 * location is known, {@link GeomagneticField} gives how far magnetic north lies there from true
 * north, which is 20 degrees and more in places, and the heading is from true north. Without a
 * location, it stays the compass's own, from magnetic north, and says so.</p>
 *
 * <p>A lens pointing nearly straight up or down faces no direction on the horizon, and the little
 * it does face swings with every tremor. There the heading is the way the photographer faced:
 * the way the top of the picture points when the lens looks down, and the way its bottom points
 * when the lens looks up. A lens held upright and tipped towards the vertical faces the same way,
 * so the heading does not jump as it crosses into the steep.</p>
 *
 * <p>A heading is left out where the field cannot be trusted: the magnetometer says it is
 * unreliable, or the field is far from the strength the earth has at the device's location, as
 * it is beside a magnet or a laptop.</p>
 */
final class CameraAttitude implements SensorEventListener {
    /**
     * How close to straight up or down the lens points, in degrees from the horizontal, before
     * the picture's top or bottom gives the heading instead: within 10 degrees of the vertical.
     */
    static final double STEEP_DEGREES = 80;

    /**
     * How much of its last value an accelerometer standing in for a gravity sensor keeps with
     * each reading, which smooths out the hand's shake and leaves the pull of gravity.
     */
    private static final float GRAVITY_SMOOTHING = 0.8f;

    /**
     * How far from standard gravity the pull may be, as a fraction of it, and still say which
     * way is down: a device thrown or falling says nothing about it.
     */
    private static final double GRAVITY_TOLERANCE = 0.25;

    /**
     * How far from the earth's field at the device's location the measured field may be, as a
     * fraction of it, and still point to magnetic north.
     */
    private static final double FIELD_TOLERANCE = 0.5;

    /**
     * The weakest and strongest the earth's field is anywhere, in microtesla, which a field has
     * to be near, by {@link #FIELD_TOLERANCE}, when there is no location to say what it should
     * be: about 22 in the South Atlantic and 67 near the magnetic poles.
     */
    private static final double WEAKEST_EARTH_FIELD = 22;
    private static final double STRONGEST_EARTH_FIELD = 67;

    /** Null only on a device with no sensor service, where nothing is ever read. */
    @Nullable private final SensorManager mSensorManager;

    /** Which way is up, along the device's x, y and z, in m/s². Guarded by this. */
    private final float[] mGravity = new float[3];

    /** Whether {@link #mGravity} holds a reading. Guarded by this. */
    private boolean mHasGravity;

    /** The magnetic field along the device's x, y and z, in microtesla. Guarded by this. */
    private final float[] mField = new float[3];

    /** Whether {@link #mField} holds a reading. Guarded by this. */
    private boolean mHasField;

    /** How accurate the magnetometer says its field is, a SensorManager status. Guarded by this. */
    private int mFieldAccuracy = SensorManager.SENSOR_STATUS_UNRELIABLE;

    /** Whether the camera is open, so that a reading queued before a stop is dropped. */
    private boolean mStarted;

    /**
     * What the sensor service calls while the camera is open, handing each reading on to this.
     * Null while it is closed. Main thread only.
     */
    @Nullable private SensorSubscription mSubscription;

    /** The way the device pointed at one moment, as a capture records it. */
    static final class Reading {
        /**
         * How far above the horizontal the lens pointed, in degrees, negative below it, or NaN
         * when gravity was not known.
         */
        final double elevation;

        /**
         * Which way the lens faced, in degrees clockwise from north, from 0 up to 360, or NaN
         * when a trustworthy field was not known.
         */
        final float heading;

        /**
         * Whether the heading is from magnetic north, there being no location to turn it to
         * true north by; false for true north.
         */
        final boolean magnetic;

        Reading(double elevation, float heading, boolean magnetic) {
            this.elevation = elevation;
            this.heading = heading;
            this.magnetic = magnetic;
        }

        @NonNull
        @Override
        public String toString() {
            return "Reading{elevation=" + elevation + ", heading=" + heading
                    + (magnetic ? " magnetic" : "") + '}';
        }
    }

    CameraAttitude(@NonNull Context context) {
        Context application = context.getApplicationContext();
        mSensorManager = (SensorManager) (application == null ? context : application)
                .getSystemService(Context.SENSOR_SERVICE);
    }

    /**
     * Starts listening to gravity, or to the accelerometer where the device has no gravity
     * sensor, and to the magnetic field where it has a magnetometer.
     */
    @MainThread
    void start() {
        if (mSensorManager == null || mStarted) {
            return;
        }
        mStarted = true;
        SensorSubscription subscription = new SensorSubscription(this);
        mSubscription = subscription;
        Sensor gravity = mSensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY);
        if (gravity == null) {
            gravity = mSensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        }
        if (gravity != null) {
            subscription.register(mSensorManager, gravity, SensorManager.SENSOR_DELAY_UI);
        }
        Sensor field = mSensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);
        if (field != null) {
            subscription.register(mSensorManager, field, SensorManager.SENSOR_DELAY_UI);
        }
    }

    /**
     * Stops listening, and forgets what was read. The sensor service lets go of the listener off
     * the main thread, and a reading it delivers meanwhile is dropped.
     */
    @MainThread
    void stop() {
        if (mSensorManager == null || !mStarted) {
            return;
        }
        mStarted = false;
        if (mSubscription != null) {
            mSubscription.cancel(mSensorManager);
            mSubscription = null;
        }
        synchronized (this) {
            mHasGravity = false;
            mHasField = false;
            mFieldAccuracy = SensorManager.SENSOR_STATUS_UNRELIABLE;
        }
    }

    /** What the sensor service calls while the camera is open, or null while it is closed. */
    @VisibleForTesting
    @MainThread
    @Nullable
    SensorEventListener getSubscription() {
        return mSubscription;
    }

    /** Whether gravity has reported, without which there is no reading. */
    @AnyThread
    synchronized boolean hasGravity() {
        return mHasGravity;
    }

    /**
     * The way a lens built into the device points now, or null when gravity is not known.
     *
     * @param front whether the lens faces the same way as the screen
     * @param displayRotation how far the screen's content is turned, in degrees, which says
     *     where the top of a picture taken now is
     * @param location where the device is, which gives how far magnetic north is from true
     *     north, or null, which leaves the heading from magnetic north
     */
    @AnyThread
    @Nullable
    Reading read(boolean front, int displayRotation, @Nullable Location location) {
        float[] gravity = new float[3];
        float[] field = new float[3];
        boolean hasField;
        synchronized (this) {
            if (!mHasGravity) {
                return null;
            }
            System.arraycopy(mGravity, 0, gravity, 0, 3);
            System.arraycopy(mField, 0, field, 0, 3);
            hasField = mHasField && mFieldAccuracy >= SensorManager.SENSOR_STATUS_ACCURACY_LOW;
        }
        return attitude(gravity, hasField ? field : null, front, displayRotation, location,
                System.currentTimeMillis());
    }

    /**
     * The way a lens points, from gravity and the magnetic field along the device's axes, or null
     * when gravity says nothing of which way is down.
     *
     * @param field the magnetic field in microtesla, or null when there is none to trust
     * @param timeMillis when, which the earth's field drifts with
     */
    @AnyThread
    @Nullable
    static Reading attitude(@NonNull float[] gravity, @Nullable float[] field, boolean front,
            int displayRotation, @Nullable Location location, long timeMillis) {
        double pull = length(gravity);
        if (!(Math.abs(pull - SensorManager.STANDARD_GRAVITY)
                <= GRAVITY_TOLERANCE * SensorManager.STANDARD_GRAVITY)) {
            return null;
        }
        // The back lens looks out along the device's -z, the front one along +z.
        double[] lens = {0, 0, front ? 1 : -1};
        double up = dot(lens, gravity) / pull;
        double elevation = Math.toDegrees(Math.asin(Math.max(-1, Math.min(1, up))));
        float heading = heading(gravity, field, lens, elevation, displayRotation, location,
                timeMillis);
        return new Reading(elevation, heading, !Float.isNaN(heading) && location == null);
    }

    /**
     * Which way the lens faces, in degrees clockwise from true north where there is a location,
     * and from magnetic north where there is none, or NaN when the field cannot be trusted.
     */
    @AnyThread
    private static float heading(@NonNull float[] gravity, @Nullable float[] field,
            @NonNull double[] lens, double elevation, int displayRotation,
            @Nullable Location location, long timeMillis) {
        if (field == null) {
            return Float.NaN;
        }
        GeomagneticField earth = location == null ? null : new GeomagneticField(
                (float) location.getLatitude(), (float) location.getLongitude(),
                location.hasAltitude() ? (float) location.getAltitude() : 0f, timeMillis);
        double strength = length(field);
        if (earth != null) {
            // The model gives nanotesla, the magnetometer microtesla.
            double expected = earth.getFieldStrength() / 1000.0;
            if (!(Math.abs(strength - expected) <= FIELD_TOLERANCE * expected)) {
                return Float.NaN;
            }
        } else if (!(strength >= WEAKEST_EARTH_FIELD * (1 - FIELD_TOLERANCE)
                && strength <= STRONGEST_EARTH_FIELD * (1 + FIELD_TOLERANCE))) {
            return Float.NaN;
        }
        // The rows of the rotation are east, north and up, each along the device's axes.
        float[] rotation = new float[9];
        if (!SensorManager.getRotationMatrix(rotation, null, gravity, field)) {
            return Float.NaN;
        }
        double[] facing = lens;
        if (Math.abs(elevation) > STEEP_DEGREES) {
            double[] top = top(displayRotation);
            facing = elevation < 0 ? top : new double[] {-top[0], -top[1], -top[2]};
        }
        double east = rotation[0] * facing[0] + rotation[1] * facing[1]
                + rotation[2] * facing[2];
        double north = rotation[3] * facing[0] + rotation[4] * facing[1]
                + rotation[5] * facing[2];
        if (Math.hypot(east, north) < 1e-6) {
            return Float.NaN;
        }
        double magnetic = Math.toDegrees(Math.atan2(east, north));
        double degrees = (magnetic + (earth == null ? 0 : earth.getDeclination())) % 360;
        return (float) (degrees < 0 ? degrees + 360 : degrees);
    }

    /**
     * Which way the top of a picture taken now points, along the device's axes: its top edge
     * with the screen upright, its right edge with the screen's content turned a quarter turn,
     * as it is with the device turned anticlockwise, and so on round.
     */
    @AnyThread
    @NonNull
    static double[] top(int displayRotation) {
        double turn = Math.toRadians(displayRotation);
        return new double[] {Math.round(Math.sin(turn)), Math.round(Math.cos(turn)), 0};
    }

    @MainThread
    @Override
    public void onSensorChanged(@NonNull SensorEvent event) {
        if (!mStarted || event.values == null || event.values.length < 3) {
            return;
        }
        synchronized (this) {
            switch (event.sensor.getType()) {
                case Sensor.TYPE_GRAVITY:
                    System.arraycopy(event.values, 0, mGravity, 0, 3);
                    mHasGravity = true;
                    break;
                case Sensor.TYPE_ACCELEROMETER:
                    for (int i = 0; i < 3; i++) {
                        mGravity[i] = mHasGravity
                                ? GRAVITY_SMOOTHING * mGravity[i]
                                        + (1 - GRAVITY_SMOOTHING) * event.values[i]
                                : event.values[i];
                    }
                    mHasGravity = true;
                    break;
                case Sensor.TYPE_MAGNETIC_FIELD:
                    System.arraycopy(event.values, 0, mField, 0, 3);
                    mHasField = true;
                    mFieldAccuracy = event.accuracy;
                    break;
                default:
                    break;
            }
        }
    }

    @MainThread
    @Override
    public void onAccuracyChanged(@NonNull Sensor sensor, int accuracy) {
        if (sensor.getType() == Sensor.TYPE_MAGNETIC_FIELD) {
            synchronized (this) {
                mFieldAccuracy = accuracy;
            }
        }
    }

    @AnyThread
    private static double length(@NonNull float[] vector) {
        return Math.sqrt((double) vector[0] * vector[0] + (double) vector[1] * vector[1]
                + (double) vector[2] * vector[2]);
    }

    @AnyThread
    private static double dot(@NonNull double[] a, @NonNull float[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }
}
