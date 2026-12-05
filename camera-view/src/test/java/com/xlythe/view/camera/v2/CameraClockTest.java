package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

/**
 * Which clock a Camera2 camera stamps its frames on, which motion delivered beside them is moved
 * to.
 */
@RunWith(RobolectricTestRunner.class)
public class CameraClockTest {
    @Test
    public void aCameraOnTheSensorsClockSaysSo() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        CameraCharacteristics characteristics = context.getSystemService(CameraManager.class)
                .getCameraCharacteristics(FakeCamera2.BACK_ID);
        assertFalse("one that does not say", Camera2Module.isRealtime(characteristics));

        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE,
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN);
        assertFalse(Camera2Module.isRealtime(characteristics));

        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE,
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME);
        assertTrue(Camera2Module.isRealtime(characteristics));
        assertFalse(Camera2Module.isRealtime(null));
    }
}
