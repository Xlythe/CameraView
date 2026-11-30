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

    private void report(Sensor sensor, float value) {
        sensors.sendSensorEventToListeners(SensorEventBuilder.newBuilder().setSensor(sensor)
                .setValues(new float[] {value}).build());
    }
}
