package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.gl.BackgroundReplacer;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowRecordingGles20;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.util.ArrayList;
import java.util.List;

/**
 * Where ML Kit cannot build the segmenter, the log says the segmenter is unavailable rather than
 * that the device cannot segment. The model ships inside the app, so the cause is ML Kit's setup,
 * as in a minified app whose component registrars R8 stripped. Run with ML Kit's context down,
 * as an app has it when ML Kit never initialised.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowInjectableImageReader.class,
        ShadowFrameSurfaceTexture.class,
        ShadowRecordingGles20.class})
public class SegmenterUnavailableTest {
    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        ShadowRecordingGles20.reset();
        MlKitForTests.takeDown();
        ShadowLog.clear();
    }

    @After
    public void tearDown() {
        MlKitForTests.takeDown();
    }

    @Test
    public void camera2LogsTheSegmenterUnavailable() {
        Context context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf((android.app.Application) context)
                .grantPermissions(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        FakeCamera2.addBackAndFrontCameras(context);
        FakeCamera2.TestCameraView cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        cameraView.open();
        FakeCamera2.idleMainLooper();
        assertTrue("the fake camera should open", cameraView.isOpen());
        try {
            assertTrue("the fake camera draws effects, so only the segmenter is missing",
                    cameraView.isFrameEffectSupported());

            assertFalse(cameraView.enterBackgroundReplacement(new BackgroundReplacer()));

            assertReportedUnavailable();
        } finally {
            cameraView.close();
            FakeCamera2.idleMainLooper();
            cameraView.release();
        }
    }

    @Test
    public void aPictureLogsTheSegmenterUnavailable() {
        Bitmap picture = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);

        assertNull(StillSegmenter.segment(picture));

        assertReportedUnavailable();
    }

    /**
     * Fails unless CameraView's warnings include the segmenter's unavailability, with ML Kit's
     * error beside it, and none of them blames the device.
     */
    public static void assertReportedUnavailable() {
        List<ShadowLog.LogItem> unavailable = new ArrayList<>();
        for (ShadowLog.LogItem item : ShadowLog.getLogsForTag(CameraView.TAG)) {
            assertFalse("blames the device: " + item.msg, blamesTheDevice(item.msg));
            if (item.type == Log.WARN && SegmentationAnalyzer.UNAVAILABLE.equals(item.msg)) {
                unavailable.add(item);
            }
        }
        assertEquals("the segmenter is reported unavailable once", 1, unavailable.size());
        assertNotNull("with ML Kit's error", unavailable.get(0).throwable);
    }

    private static boolean blamesTheDevice(@NonNull String message) {
        return message.contains("cannot segment");
    }
}
