package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import android.content.Context;
import android.hardware.Camera;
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
import org.robolectric.shadows.ShadowCamera;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * A burst picture's motion over its own exposure: noted as the camera reports how it was exposed,
 * picked out of the readings kept around it, and turned into the axes of the picture as stored.
 */
@RunWith(RobolectricTestRunner.class)
public class BurstMotionTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private ICameraModule module;
    private MotionHistory history;
    private long start;

    @Before
    public void setUp() {
        Context context = ApplicationProvider.getApplicationContext();
        // The old API's module asks its camera which way it faces and how its sensor is turned.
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

    @Test
    public void aPicturesMotionIsWhatWasReadOverItsExposure() throws IOException {
        // Every 5 ms, from 50 ms before the picture to 100 ms after: a turn about the device's x.
        for (long t = start - 50_000_000L; t <= start + 100_000_000L; t += 5_000_000L) {
            history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, t, new float[] {0.5f, 0, 0});
        }
        File file = folder.newFile();

        module.onPictureExposed(file, start, 20_000_000L, 10_000_000L);
        // Stored as the sensor read it, with the file saying to turn it a quarter.
        List<MediaTags.MotionSample> samples = module.pictureMotion(file, 90, 0);

        assertNotNull(samples);
        assertEquals(MediaTags.MotionSample.TYPE_EXPOSURE, samples.get(0).getType());
        assertArrayEquals(new double[] {20_000_000, 10_000_000}, samples.get(0).getValues(), 0);
        // From 10 ms before the first row to 10 ms after the last row's exposure: -10 to +40 ms.
        assertEquals(1 + 11, samples.size());
        assertEquals(-10_000, samples.get(1).getTime(TimeUnit.MICROSECONDS));
        assertEquals(40_000, samples.get(samples.size() - 1).getTime(TimeUnit.MICROSECONDS));
        // In the sensor's picture, a quarter turn from upright: the device's x is down it.
        assertArrayEquals(new double[] {0, -0.5, 0}, samples.get(1).getValues(), 1e-9);
    }

    @Test
    public void aPictureStoredUprightHasItsMotionInItsOwnAxes() throws IOException {
        history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, start, new float[] {0.5f, 0, 0});
        File file = folder.newFile();

        module.onPictureExposed(file, start, 1_000_000L, 0);
        List<MediaTags.MotionSample> samples = module.pictureMotion(file, 0, 0);

        assertArrayEquals(new double[] {0.5, 0, 0}, samples.get(1).getValues(), 1e-9);
    }

    @Test
    public void aPictureWhoseExposureOrReadingsAreUnknownHasNone() throws IOException {
        File unknown = folder.newFile();
        assertNull(module.pictureMotion(unknown, 0, 0));

        File unread = folder.newFile();
        module.onPictureExposed(unread, start, 1_000_000L, 0);
        assertNull("nothing was read around it", module.pictureMotion(unread, 0, 0));
    }

    @Test
    public void aPicturesMotionIsHandedOutOnce() throws IOException {
        history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, start, new float[] {1, 0, 0});
        File file = folder.newFile();
        module.onPictureExposed(file, start, 1_000_000L, 0);

        assertNotNull(module.pictureMotion(file, 0, 0));
        assertNull(module.pictureMotion(file, 0, 0));
    }

    @Test
    public void onlyTheLatestPicturesExposuresAreKept() throws IOException {
        history.record(MediaTags.MotionSample.TYPE_GYROSCOPE, start, new float[] {1, 0, 0});
        File first = folder.newFile();
        module.onPictureExposed(first, start, 1_000_000L, 0);
        // Sixty-four more that were never written.
        for (int i = 0; i < 64; i++) {
            module.onPictureExposed(folder.newFile(), start, 1_000_000L, 0);
        }

        assertNull(module.pictureMotion(first, 0, 0));
    }
}
