package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.os.SystemClock;

import androidx.test.core.app.ApplicationProvider;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.MediaTags;
import com.xlythe.view.camera.MotionAccess;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * CameraX's burst pictures are told how they were exposed from the stills' capture results,
 * matched to the pictures in the order they were asked for.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public final class BurstExposureTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private CameraXModule module;
    private long start;

    @Before
    public void setUp() {
        Context context = ApplicationProvider.getApplicationContext();
        module = new CameraXModule(new CameraView(context));
        MotionAccess.hold(module);
        start = SystemClock.elapsedRealtimeNanos();
        // A reading in the middle of every exposure below.
        MotionAccess.record(module, start + 500_000L);
        MotionAccess.record(module, start + 100_000_000L + 500_000L);
    }

    @After
    public void tearDown() {
        MotionAccess.release(module);
    }

    @Test
    public void eachStillsResultIsMatchedToTheNextPictureAskedFor() throws IOException {
        File first = folder.newFile();
        File second = folder.newFile();
        module.awaitBurstPictureResult(first);
        module.awaitBurstPictureResult(second);

        module.onStillCaptured(still(), result(start, 1_000_000L, 9_000_000L));
        module.onStillCaptured(still(), result(start + 100_000_000L, 1_000_000L, 9_000_000L));

        List<MediaTags.MotionSample> firstMotion = MotionAccess.pictureMotion(module, first);
        List<MediaTags.MotionSample> secondMotion = MotionAccess.pictureMotion(module, second);
        assertNotNull(firstMotion);
        assertNotNull(secondMotion);
        assertEquals(1_000_000, firstMotion.get(0).getValues()[0], 0);
        assertEquals(9_000_000, firstMotion.get(0).getValues()[1], 0);
        // Each has the reading in the middle of its own exposure, 0.5 ms into it. The second also
        // keeps the first's reading as the nearest one before its exposure.
        assertTrue(hasSampleAt(firstMotion, 500));
        assertTrue(hasSampleAt(secondMotion, 500));
    }

    @Test
    public void aFailedStillTakesItsPictureOutOfTurn() throws IOException {
        File lost = folder.newFile();
        File kept = folder.newFile();
        module.awaitBurstPictureResult(lost);
        module.awaitBurstPictureResult(kept);

        module.onStillFailed(still());
        module.onStillCaptured(still(), result(start, 1_000_000L, 0));

        assertNull(MotionAccess.pictureMotion(module, lost));
        assertNotNull(MotionAccess.pictureMotion(module, kept));
    }

    @Test
    public void thePreviewsResultsAreNotStills() throws IOException {
        File file = folder.newFile();
        module.awaitBurstPictureResult(file);
        CaptureRequest preview = mock(CaptureRequest.class);
        when(preview.get(CaptureRequest.CONTROL_CAPTURE_INTENT))
                .thenReturn(CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW);

        module.onStillCaptured(preview, result(start + 50_000_000L, 1_000_000L, 0));
        module.onStillFailed(preview);
        module.onStillCaptured(still(), result(start, 1_000_000L, 0));

        List<MediaTags.MotionSample> motion = MotionAccess.pictureMotion(module, file);
        assertNotNull(motion);
        assertEquals(500, motion.get(1).getTime(TimeUnit.MICROSECONDS));
    }

    private static CaptureRequest still() {
        CaptureRequest request = mock(CaptureRequest.class);
        when(request.get(CaptureRequest.CONTROL_CAPTURE_INTENT))
                .thenReturn(CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE);
        return request;
    }

    private static TotalCaptureResult result(long timestampNs, long exposureNs, long skewNs) {
        TotalCaptureResult result = mock(TotalCaptureResult.class);
        when(result.get(CaptureResult.SENSOR_TIMESTAMP)).thenReturn(timestampNs);
        when(result.get(CaptureResult.SENSOR_EXPOSURE_TIME)).thenReturn(exposureNs);
        when(result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)).thenReturn(skewNs);
        return result;
    }

    /** Whether the motion has a reading this many microseconds into the exposure. */
    private static boolean hasSampleAt(List<MediaTags.MotionSample> motion, long timeUs) {
        for (int i = 1; i < motion.size(); i++) {
            if (motion.get(i).getTime(TimeUnit.MICROSECONDS) == timeUs) {
                return true;
            }
        }
        return false;
    }
}
