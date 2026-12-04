package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.RectF;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;

/**
 * A followed subject's area, as the Camera2 backend hands it to the camera: the regions continuous
 * autofocus and auto-exposure work within, moved without the announcement a tap gets.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowCallbackCameraCaptureSession.class})
public class SubjectAreaTest {
    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    private final List<RectF> requested = new ArrayList<>();

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
        cameraView.setFocusListener(new CameraView.FocusListener() {
            @Override
            public void onFocusRequested(@NonNull RectF area) {
                requested.add(area);
            }

            @Override
            public void onFocusCompleted(@NonNull RectF area, boolean locked) {}
        });
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
    }

    @Test
    public void onlyAnOpenCameraCanFollowASubject() {
        assertFalse(module.isSubjectTrackingSupported());
        module.open();
        FakeCamera2.idleMainLooper();
        assertTrue("the fake camera publishes focus and exposure regions",
                module.isSubjectTrackingSupported());
    }

    @Test
    public void theSubjectsAreaBecomesTheCamerasRegions() {
        module.open();
        FakeCamera2.idleMainLooper();

        module.setSubjectArea(new Rect(-500, -500, -300, -200));
        FakeCamera2.idleMainLooper();

        // The fake camera's active array is 4000 by 3000.
        MeteringRectangle[] expected = {new MeteringRectangle(
                new Rect(1000, 750, 1400, 1200), MeteringRectangle.METERING_WEIGHT_MAX)};
        CaptureRequest request = lastRepeatingRequest();
        assertArrayEquals(expected, request.get(CaptureRequest.CONTROL_AF_REGIONS));
        assertArrayEquals(expected, request.get(CaptureRequest.CONTROL_AE_REGIONS));
        assertEquals("focus keeps following on its own",
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                (int) request.get(CaptureRequest.CONTROL_AF_MODE));
        assertTrue("no reticle and no focus report for a region that moves with the subject",
                requested.isEmpty());
    }

    @Test
    public void lettingTheSubjectGoHandsTheRegionsBack() {
        module.open();
        FakeCamera2.idleMainLooper();
        module.setSubjectArea(new Rect(-500, -500, -300, -200));
        FakeCamera2.idleMainLooper();

        module.setSubjectArea(null);
        FakeCamera2.idleMainLooper();

        CaptureRequest request = lastRepeatingRequest();
        assertNull(request.get(CaptureRequest.CONTROL_AF_REGIONS));
        assertNull(request.get(CaptureRequest.CONTROL_AE_REGIONS));
    }

    @Test
    public void aClosedCameraIgnoresTheArea() {
        module.setSubjectArea(new Rect(-500, -500, -300, -200));
        FakeCamera2.idleMainLooper();
        assertTrue(ShadowCallbackCameraCaptureSession.getRepeatingRequests().isEmpty());
    }

    private static CaptureRequest lastRepeatingRequest() {
        List<CaptureRequest> requests = ShadowCallbackCameraCaptureSession.getRepeatingRequests();
        assertFalse("no repeating request was issued", requests.isEmpty());
        return requests.get(requests.size() - 1);
    }
}
