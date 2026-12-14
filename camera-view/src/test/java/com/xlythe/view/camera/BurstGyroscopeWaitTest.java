package com.xlythe.view.camera;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.hardware.Camera;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.os.SystemClock;

import androidx.test.core.app.ApplicationProvider;

import com.xlythe.view.camera.legacy.LegacyCameraModule;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.SensorBuilder;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowSensorManager;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * A burst picture keeps the gyroscope's readings on both sides of its exposure when they come in
 * late, as they do on a loaded phone (#501).
 *
 * <p>The device here has a gyroscope and an accelerometer, both reading, so the motion is
 * waited for. Each test writes the picture on a thread of its own and delivers the readings
 * after the writer has started.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class BurstGyroscopeWaitTest {
    /** How long a writer that doesn't wait has to finish, before the late readings come. */
    private static final long WRITER_HEAD_START_MILLIS = 100;

    /** Holds the pictures. */
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    /** The module whose burst pictures are written. */
    private ICameraModule module;
    /** The module's readings, fed by hand. */
    private MotionHistory history;
    /** The exposure's start, on the elapsed-realtime clock. */
    private long start;

    @Before
    public void setUp() {
        Context context = ApplicationProvider.getApplicationContext();
        ShadowSensorManager.reset();
        SensorManager sensors = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        shadowOf(sensors).addSensor(SensorBuilder.newBuilder()
                .setType(Sensor.TYPE_GYROSCOPE).setMinDelay(1_250).build());
        shadowOf(sensors).addSensor(SensorBuilder.newBuilder()
                .setType(Sensor.TYPE_ACCELEROMETER).setMinDelay(2_500).build());
        Camera.CameraInfo back = new Camera.CameraInfo();
        back.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        back.orientation = 90;
        ShadowCamera.addCameraInfo(0, back);
        module = new LegacyCameraModule(new CameraView(context));
        history = module.motionHistory();
        history.hold();
        module.noteBurstCamera();
        start = SystemClock.elapsedRealtimeNanos();
    }

    @After
    public void tearDown() {
        history.release();
        ShadowCamera.clearCameraInfo();
    }

    /** A picture written before the sensors' first reading still keeps the motion over it. */
    @Test
    public void aPictureBeforeTheFirstReadingKeepsItsMotion() throws Exception {
        File picture = copy("skia_grayscale.jpg");
        module.onPictureExposed(picture, start, 1_000_000L, 0);
        Runnable writer = module.pictureMotionWriter(picture);
        assertNotNull("the sensors are reading, so the motion is still to come", writer);

        Thread writing = new Thread(writer);
        writing.start();
        Thread.sleep(WRITER_HEAD_START_MILLIS);
        gyroscope(start - 5_000_000L);
        gyroscope(start + 15_000_000L);
        writing.join(ICameraModule.MOTION_WAIT_MILLIS * 5);

        assertFalse(writing.isAlive());
        assertTrue("the gyroscope after the exposure is kept",
                keepsGyroscopeAt(picture, 15));
    }

    /**
     * Accelerometer readings past the exposure, which arrive in batches ahead of the gyroscope,
     * don't end the wait for the gyroscope's.
     */
    @Test
    public void theAccelerometerAheadDoesNotEndTheWaitForTheGyroscope() throws Exception {
        gyroscope(start - 5_000_000L);
        File picture = copy("skia_grayscale.jpg");
        module.onPictureExposed(picture, start, 1_000_000L, 0);
        Runnable writer = module.pictureMotionWriter(picture);
        assertNotNull(writer);

        Thread writing = new Thread(writer);
        writing.start();
        history.record(MediaTags.MotionSample.TYPE_ACCELEROMETER, start + 50_000_000L,
                new float[] {0, 0, 9.8f});
        Thread.sleep(WRITER_HEAD_START_MILLIS);
        assertTrue("still waiting for the gyroscope", writing.isAlive());
        gyroscope(start + 15_000_000L);
        writing.join(ICameraModule.MOTION_WAIT_MILLIS * 5);

        assertFalse(writing.isAlive());
        assertTrue("the gyroscope after the exposure is kept",
                keepsGyroscopeAt(picture, 15));
    }

    /** Delivers a gyroscope reading taken at the given time. */
    private void gyroscope(long timeNs) {
        history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, timeNs, new float[] {1, 0, 0});
    }

    /** Whether the picture keeps a gyroscope reading this many ms after its exposure began. */
    private static boolean keepsGyroscopeAt(File picture, long millis) throws IOException {
        List<MediaTags.MotionSample> samples = MediaTags.open(picture).getMotionSamples();
        for (MediaTags.MotionSample sample : samples) {
            if (sample.getType() == MediaTags.MotionSample.TYPE_GYROSCOPE
                    && sample.getTime(TimeUnit.MILLISECONDS) == millis) {
                return true;
            }
        }
        return false;
    }

    /** A copy of a test picture, to write the motion into. */
    private File copy(String name) throws IOException {
        File file = folder.newFile(name);
        try (InputStream in = BurstGyroscopeWaitTest.class.getResourceAsStream("/media/" + name)) {
            assertNotNull(name, in);
            Files.copy(in, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        return file;
    }
}
