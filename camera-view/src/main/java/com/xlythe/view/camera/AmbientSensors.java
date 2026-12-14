package com.xlythe.view.camera;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;

import androidx.annotation.AnyThread;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

/**
 * Follows the device's ambient sensors while the camera is open, so that a capture can record
 * the conditions it was taken in without waiting for a reading: the light, the air's pressure,
 * temperature and humidity, each where the device has a sensor for it.
 *
 * <p>Each sensor reports soon after it is listened to, and again as its reading changes, so the
 * latest reading of each describes the moment of a capture. They are forgotten when the camera
 * closes. None of them needs a permission, and all of them draw little power next to the camera
 * that is running.</p>
 */
final class AmbientSensors implements SensorEventListener {
    /** The sensors listened to, which are the conditions recorded. */
    private static final int[] TYPES = {
            Sensor.TYPE_LIGHT,
            Sensor.TYPE_PRESSURE,
            Sensor.TYPE_AMBIENT_TEMPERATURE,
            Sensor.TYPE_RELATIVE_HUMIDITY,
    };

    /**
     * The coldest and hottest air a reading can describe, in degrees Celsius: absolute zero,
     * and well past any temperature a phone survives. An emulator with no temperature to report
     * gives -1e30, and a sensor that has failed can give anything.
     */
    private static final double MIN_TEMPERATURE = -273.15;
    private static final double MAX_TEMPERATURE = 150;

    /** Relative humidity is a percentage. */
    private static final double MAX_HUMIDITY = 100;

    /**
     * The highest air pressure a reading can describe, in hectopascals: about twice the highest
     * ever recorded at sea level, which still allows for a pressurised room.
     */
    private static final double MAX_PRESSURE = 2000;

    /** Null only on a device with no sensor service, where nothing is ever recorded. */
    @Nullable private final SensorManager mSensorManager;

    /**
     * The latest readings, NaN until a sensor reports. Written on the main thread, and read from
     * whichever thread a capture finishes on.
     */
    private volatile double mIlluminance = Double.NaN;
    private volatile double mPressure = Double.NaN;
    private volatile double mTemperature = Double.NaN;
    private volatile double mHumidity = Double.NaN;

    /** Whether the camera is open, so that a reading queued before a stop is dropped. */
    private boolean mStarted;

    /**
     * What the sensor service calls while the camera is open, handing each reading on to this.
     * Null while it is closed. Main thread only.
     */
    @Nullable private SensorSubscription mSubscription;

    AmbientSensors(@NonNull Context context) {
        Context application = context.getApplicationContext();
        mSensorManager = (SensorManager) (application == null ? context : application)
                .getSystemService(Context.SENSOR_SERVICE);
    }

    /** Starts listening to each of the sensors the device has. */
    @MainThread
    void start() {
        if (mSensorManager == null || mStarted) {
            return;
        }
        mStarted = true;
        SensorSubscription subscription = new SensorSubscription(this);
        mSubscription = subscription;
        for (int type : TYPES) {
            Sensor sensor = mSensorManager.getDefaultSensor(type);
            if (sensor != null) {
                subscription.register(mSensorManager, sensor, SensorManager.SENSOR_DELAY_NORMAL);
            }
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
        mIlluminance = Double.NaN;
        mPressure = Double.NaN;
        mTemperature = Double.NaN;
        mHumidity = Double.NaN;
    }

    /** What the sensor service calls while the camera is open, or null while it is closed. */
    @VisibleForTesting
    @MainThread
    @Nullable
    SensorEventListener getSubscription() {
        return mSubscription;
    }

    /** The conditions now, or null when no sensor has reported. */
    @AnyThread
    @Nullable
    AmbientConditions getConditions() {
        AmbientConditions conditions = new AmbientConditions.Builder()
                .setIlluminance(mIlluminance)
                .setPressure(mPressure)
                .setTemperature(mTemperature)
                .setHumidity(mHumidity)
                .build();
        return conditions.isEmpty() ? null : conditions;
    }

    @MainThread
    @Override
    public void onSensorChanged(@NonNull SensorEvent event) {
        if (!mStarted || event.values == null || event.values.length == 0) {
            return;
        }
        // Each sensor gives one value: lux, hectopascals, degrees Celsius and percent, the units
        // the conditions are kept in. A value the air cannot have, such as an emulator's -1e30,
        // is no reading: it clears the last one rather than leave a stale value standing.
        double value = event.values[0];
        switch (event.sensor.getType()) {
            case Sensor.TYPE_LIGHT:
                mIlluminance = within(value, 0, Double.MAX_VALUE);
                break;
            case Sensor.TYPE_PRESSURE:
                // Above 0, since no air has no pressure: the smallest positive double.
                mPressure = within(value, Double.MIN_VALUE, MAX_PRESSURE);
                break;
            case Sensor.TYPE_AMBIENT_TEMPERATURE:
                mTemperature = within(value, MIN_TEMPERATURE, MAX_TEMPERATURE);
                break;
            case Sensor.TYPE_RELATIVE_HUMIDITY:
                mHumidity = within(value, 0, MAX_HUMIDITY);
                break;
            default:
                break;
        }
    }

    /** A reading, or NaN where it is not a number from the least to the most, inclusive. */
    @AnyThread
    private static double within(double value, double least, double most) {
        return value >= least && value <= most ? value : Double.NaN;
    }

    @MainThread
    @Override
    public void onAccuracyChanged(@NonNull Sensor sensor, int accuracy) {
        // A reading is recorded as it is, whatever the sensor says of its accuracy.
    }
}
