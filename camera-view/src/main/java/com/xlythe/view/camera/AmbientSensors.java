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
        for (int type : TYPES) {
            Sensor sensor = mSensorManager.getDefaultSensor(type);
            if (sensor != null) {
                mSensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL);
            }
        }
    }

    /** Stops listening, and forgets what was read. */
    @MainThread
    void stop() {
        if (mSensorManager == null || !mStarted) {
            return;
        }
        mStarted = false;
        mSensorManager.unregisterListener(this);
        mIlluminance = Double.NaN;
        mPressure = Double.NaN;
        mTemperature = Double.NaN;
        mHumidity = Double.NaN;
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
        // the conditions are kept in.
        double value = event.values[0];
        switch (event.sensor.getType()) {
            case Sensor.TYPE_LIGHT:
                mIlluminance = value;
                break;
            case Sensor.TYPE_PRESSURE:
                mPressure = value;
                break;
            case Sensor.TYPE_AMBIENT_TEMPERATURE:
                mTemperature = value;
                break;
            case Sensor.TYPE_RELATIVE_HUMIDITY:
                mHumidity = value;
                break;
            default:
                break;
        }
    }

    @MainThread
    @Override
    public void onAccuracyChanged(@NonNull Sensor sensor, int accuracy) {
        // A reading is recorded as it is, whatever the sensor says of its accuracy.
    }
}
