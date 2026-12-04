package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;

import android.hardware.Camera;

import androidx.test.core.app.ApplicationProvider;

import com.xlythe.view.camera.legacy.LegacyCameraModule;
import com.xlythe.view.camera.v2.Camera2Module;
import com.xlythe.view.camera.x.CameraXModule;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamera;

/**
 * Each backend turns a recording's motion track from the sensor's picture by the turn that
 * stands that picture upright, unmirrored, which is the turn its file is tagged with. On the old
 * camera API a front camera's preview is turned the other way round, so the track must not take
 * the preview's.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class RecordingTurnTest {
    /** The view every module under test belongs to. */
    private CameraView cameraView;

    @Before
    public void setUp() {
        Camera.CameraInfo back = new Camera.CameraInfo();
        back.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        back.orientation = 90;
        ShadowCamera.addCameraInfo(0, back);
        cameraView = new CameraView(ApplicationProvider.getApplicationContext());
    }

    @Test
    public void theOldApiTurnsAFrontTrackAsItsFileAndNotAsItsPreview() {
        ICameraModule module = new LegacyCameraModule(cameraView) {
            @Override
            public boolean isUsingFrontFacingCamera() {
                return true;
            }

            @Override
            protected int getSensorOrientation() {
                return 270;
            }
        };
        // The preview turns the other way, since the old API mirrors it after turning it.
        assertEquals(90, module.getRelativeCameraOrientation());
        assertEquals(270, module.uprightRecordingTurn());
    }

    @Test
    public void camera2TurnsAFrontTrackAsItsFile() {
        ICameraModule module = new Camera2Module(cameraView) {
            @Override
            public boolean isUsingFrontFacingCamera() {
                return true;
            }

            @Override
            protected int getSensorOrientation() {
                return 270;
            }
        };
        assertEquals(270, module.uprightRecordingTurn());
    }

    @Test
    public void cameraXTurnsAFrontTrackAsItsFile() {
        ICameraModule module = new CameraXModule(cameraView) {
            @Override
            public boolean isUsingFrontFacingCamera() {
                return true;
            }

            @Override
            protected int getSensorOrientation() {
                return 270;
            }
        };
        assertEquals(270, module.uprightRecordingTurn());
    }

    @Test
    public void theScreensTurnIsTakenOffAsTheFileTakesItOff() {
        // A front camera's turn grows with the screen's, and a back camera's shrinks.
        ICameraModule front = new LegacyCameraModule(cameraView) {
            @Override
            public boolean isUsingFrontFacingCamera() {
                return true;
            }

            @Override
            protected int getSensorOrientation() {
                return 270;
            }

            @Override
            public int getDisplayRotation() {
                return 90;
            }
        };
        assertEquals(0, front.uprightRecordingTurn());
        ICameraModule back = new LegacyCameraModule(cameraView) {
            @Override
            protected int getSensorOrientation() {
                return 90;
            }

            @Override
            public int getDisplayRotation() {
                return 90;
            }
        };
        assertEquals(0, back.uprightRecordingTurn());
        assertEquals(back.getRelativeCameraOrientation(), back.uprightRecordingTurn());
    }
}
