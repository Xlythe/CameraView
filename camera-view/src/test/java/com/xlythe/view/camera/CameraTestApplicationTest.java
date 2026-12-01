package com.xlythe.view.camera;

import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

/**
 * Every Robolectric test runs in the application that starts the record of open cameras afresh,
 * which robolectric.properties names.
 */
@RunWith(RobolectricTestRunner.class)
public class CameraTestApplicationTest {
    @Test
    public void testsRunInTheApplicationThatForgetsOpenCameras() {
        assertTrue(RuntimeEnvironment.getApplication() instanceof CameraTestApplication);
    }
}
