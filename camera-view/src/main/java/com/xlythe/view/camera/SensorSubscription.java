package com.xlythe.view.camera;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;

/**
 * What the sensor service calls while the camera is open, made anew each time it opens and
 * handing each call on to the listener it stands in for.
 *
 * <p>Cancelling one stops it handing calls on at once, and lets the sensor service go of it off
 * the main thread, through {@link Unregistrations}. So a reading the service delivers between the
 * two is dropped, and the one made for a camera opened again straight away is never unregistered
 * by its predecessor.</p>
 */
@MainThread
final class SensorSubscription implements SensorEventListener {
    /** Where calls are handed on to. */
    @NonNull
    private final SensorEventListener mListener;

    /** Whether calls are still handed on, until {@link #cancel}. */
    private boolean mActive = true;

    SensorSubscription(@NonNull SensorEventListener listener) {
        mListener = listener;
    }

    /** Listens to a sensor, as {@link SensorManager#registerListener} does, on the main thread. */
    void register(@NonNull SensorManager manager, @NonNull Sensor sensor, int samplingPeriod) {
        manager.registerListener(this, sensor, samplingPeriod);
    }

    /** Stops handing calls on now, and lets the sensor service go of this off the main thread. */
    void cancel(@NonNull SensorManager manager) {
        if (!mActive) {
            return;
        }
        mActive = false;
        Unregistrations.post(() -> manager.unregisterListener(this));
    }

    @Override
    public void onSensorChanged(@NonNull SensorEvent event) {
        if (mActive) {
            mListener.onSensorChanged(event);
        }
    }

    @Override
    public void onAccuracyChanged(@NonNull Sensor sensor, int accuracy) {
        if (mActive) {
            mListener.onAccuracyChanged(sensor, accuracy);
        }
    }
}
