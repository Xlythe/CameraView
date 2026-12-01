package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorManager;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.SensorEventBuilder;
import org.robolectric.shadows.SensorBuilder;
import org.robolectric.shadows.ShadowSensorManager;

/**
 * What the ambient sensors give a capture: which sensors are listened to, what each reading is
 * kept as, and when there is nothing to say.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class AmbientSensorsTest {
    private Context context;
    private ShadowSensorManager sensors;
    private AmbientSensors ambient;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        sensors = Shadows.shadowOf(
                (SensorManager) context.getSystemService(Context.SENSOR_SERVICE));
        ambient = new AmbientSensors(context);
    }

    @After
    public void tearDown() {
        ambient.stop();
    }

    @Test
    public void eachSensorTheDeviceHasIsRecordedInItsOwnUnits() {
        Sensor light = add(Sensor.TYPE_LIGHT);
        Sensor pressure = add(Sensor.TYPE_PRESSURE);
        Sensor temperature = add(Sensor.TYPE_AMBIENT_TEMPERATURE);
        Sensor humidity = add(Sensor.TYPE_RELATIVE_HUMIDITY);
        ambient.start();

        report(light, 320f);
        report(pressure, 1013.25f);
        report(temperature, 21.5f);
        report(humidity, 40f);

        AmbientConditions conditions = ambient.getConditions();
        assertNotNull(conditions);
        assertEquals(320, conditions.getIlluminance(), 1e-3);
        assertEquals(1013.25, conditions.getPressure(), 1e-3);
        assertEquals(21.5, conditions.getTemperature(), 1e-3);
        assertEquals(40, conditions.getHumidity(), 1e-3);
        assertTrue("nothing reads the depth", Double.isNaN(conditions.getWaterDepth()));
        assertTrue(Double.isNaN(conditions.getCameraElevationAngle()));
    }

    @Test
    public void onlyTheSensorsTheDeviceHasAreListenedTo() {
        Sensor light = add(Sensor.TYPE_LIGHT);
        ambient.start();

        assertTrue(sensors.hasListener(ambient, light));
        report(light, 5f);
        AmbientConditions conditions = ambient.getConditions();
        assertEquals(5, conditions.getIlluminance(), 1e-3);
        assertTrue(Double.isNaN(conditions.getPressure()));
        assertTrue(Double.isNaN(conditions.getTemperature()));
        assertTrue(Double.isNaN(conditions.getHumidity()));
    }

    @Test
    public void aDeviceWithoutTheSensorsHasNothingToRecord() {
        ambient.start();

        assertFalse(sensors.hasListener(ambient));
        assertNull(ambient.getConditions());
    }

    @Test
    public void nothingIsRecordedUntilASensorReports() {
        add(Sensor.TYPE_PRESSURE);
        ambient.start();

        assertNull(ambient.getConditions());
    }

    @Test
    public void theLatestReadingIsKept() {
        Sensor pressure = add(Sensor.TYPE_PRESSURE);
        ambient.start();

        report(pressure, 1000f);
        report(pressure, 990f);

        assertEquals(990, ambient.getConditions().getPressure(), 1e-3);
    }

    @Test
    public void aReadingTheAirCannotHaveIsDropped() {
        Sensor temperature = add(Sensor.TYPE_AMBIENT_TEMPERATURE);
        Sensor humidity = add(Sensor.TYPE_RELATIVE_HUMIDITY);
        Sensor pressure = add(Sensor.TYPE_PRESSURE);
        Sensor light = add(Sensor.TYPE_LIGHT);
        ambient.start();

        // The API 37 emulator's temperature sensor, which has nothing to report.
        assertDropped(temperature, -1e30f);
        assertDropped(temperature, Float.NaN);
        assertDropped(temperature, Float.POSITIVE_INFINITY);
        assertDropped(temperature, -274f);
        assertDropped(temperature, 151f);
        assertDropped(humidity, -1f);
        assertDropped(humidity, 100.5f);
        assertDropped(pressure, 0f);
        assertDropped(pressure, -5f);
        assertDropped(pressure, 2500f);
        assertDropped(light, -1f);
        assertDropped(light, Float.POSITIVE_INFINITY);
    }

    @Test
    public void readingsAtTheEdgesOfWhatTheAirCanHaveAreKept() {
        Sensor temperature = add(Sensor.TYPE_AMBIENT_TEMPERATURE);
        Sensor humidity = add(Sensor.TYPE_RELATIVE_HUMIDITY);
        Sensor light = add(Sensor.TYPE_LIGHT);
        ambient.start();

        report(temperature, -40f);
        report(humidity, 100f);
        report(light, 0f);
        AmbientConditions conditions = ambient.getConditions();
        assertEquals(-40, conditions.getTemperature(), 1e-3);
        assertEquals(100, conditions.getHumidity(), 1e-3);
        assertEquals("darkness is a reading", 0, conditions.getIlluminance(), 0);

        report(humidity, 0f);
        report(light, 120_000f);
        assertEquals(0, ambient.getConditions().getHumidity(), 0);
        assertEquals("full sun", 120_000, ambient.getConditions().getIlluminance(), 1e-3);
    }

    @Test
    public void stoppingStopsListeningAndForgets() {
        Sensor light = add(Sensor.TYPE_LIGHT);
        ambient.start();
        report(light, 100f);

        ambient.stop();

        assertFalse(sensors.hasListener(ambient));
        assertNull(ambient.getConditions());
        // A reading the system had already queued when the listener went is dropped.
        ambient.onSensorChanged(SensorEventBuilder.newBuilder().setSensor(light)
                .setValues(new float[] {50f}).build());
        assertNull(ambient.getConditions());
    }

    @Test
    public void startingAgainDoesNotListenTwice() {
        add(Sensor.TYPE_LIGHT);
        ambient.start();
        ambient.start();

        assertEquals(1, sensors.getListeners().size());
    }

    @Test
    public void aSensorOfAnotherKindIsIgnored() {
        Sensor light = add(Sensor.TYPE_LIGHT);
        ambient.start();

        ambient.onSensorChanged(SensorEventBuilder.newBuilder()
                .setSensor(SensorBuilder.newBuilder().setType(Sensor.TYPE_ACCELEROMETER).build())
                .setValues(new float[] {9.8f, 0, 0}).build());
        assertNull(ambient.getConditions());
        ambient.onAccuracyChanged(light, SensorManager.SENSOR_STATUS_UNRELIABLE);
        assertNull(ambient.getConditions());
    }

    private Sensor add(int type) {
        Sensor sensor = SensorBuilder.newBuilder().setType(type).build();
        sensors.addSensor(sensor);
        return sensor;
    }

    /**
     * Reports a sensible reading, then one the air cannot have, which leaves no reading of that
     * kind rather than the last good one.
     */
    private void assertDropped(Sensor sensor, float value) {
        report(sensor, 50f);
        assertNotNull(ambient.getConditions());
        report(sensor, value);
        AmbientConditions conditions = ambient.getConditions();
        double kept;
        switch (sensor.getType()) {
            case Sensor.TYPE_AMBIENT_TEMPERATURE:
                kept = conditions == null ? Double.NaN : conditions.getTemperature();
                break;
            case Sensor.TYPE_RELATIVE_HUMIDITY:
                kept = conditions == null ? Double.NaN : conditions.getHumidity();
                break;
            case Sensor.TYPE_PRESSURE:
                kept = conditions == null ? Double.NaN : conditions.getPressure();
                break;
            default:
                kept = conditions == null ? Double.NaN : conditions.getIlluminance();
                break;
        }
        assertTrue(value + " from sensor " + sensor.getType() + " is dropped, not " + kept,
                Double.isNaN(kept));
    }

    private void report(Sensor sensor, float value) {
        sensors.sendSensorEventToListeners(SensorEventBuilder.newBuilder().setSensor(sensor)
                .setValues(new float[] {value}).build());
    }
}
