package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Application;
import android.os.Parcelable;
import android.util.SparseArray;
import android.view.View;

import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.v2.FakeCamera2;
import com.xlythe.view.camera.viewer.MediaView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowMediaPlayer;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/** A recording's confirmation shows the file as every player will play it. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37},
        shadows = {ShadowAvailableTextureView.class, ShadowInjectableImageReader.class})
public class FrontVideoConfirmationTest {
    private Application context;
    private CameraView cameraView;

    @Before
    public void setUp() {
        // A player asked for before there is a surface to prepare it on is refused with an
        // exception, as a real MediaPlayer refuses it, rather than failing the test.
        ShadowMediaPlayer.setCreateListener((player, shadow) -> shadow.setInvalidStateBehavior(
                ShadowMediaPlayer.InvalidStateBehavior.EMULATE));
        context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf(context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = new CameraView(context);
        cameraView.onFinishInflate();
        cameraView.layout(0, 0, 1080, 1920);
        cameraView.setVideoConfirmationEnabled(true);
        cameraView.open();
        FakeCamera2.idleMainLooper();
    }

    @After
    public void tearDown() {
        cameraView.close();
        FakeCamera2.idleMainLooper();
    }

    /**
     * A front file that was not written mirrored, as none has been here, is shown unflipped: as
     * every other player will show it, rather than as its preview looked.
     */
    @Test
    public void aFrontRecordingWrittenUnmirroredIsShownAsItPlays() throws IOException {
        cameraView.toggleCamera();
        FakeCamera2.idleMainLooper();
        assertTrue(cameraView.isUsingFrontFacingCamera());

        cameraView.showVideoConfirmation(recording("front.mp4"));

        assertEquals(1f, videoPreview().getScaleX(), 0f);
    }

    /**
     * A front recording on Camera2 is drawn mirrored on its way to the file, and its confirmation
     * shows the file as it is, before a restore and after one. Robolectric's EGL starts and draws
     * nothing, which is all this needs: the confirmation is never flipped, whatever the pixels.
     */
    @Test
    @Config(shadows = {ShadowCallbackCameraCaptureSession.class})
    public void aFrontRecordingWrittenMirroredIsShownAsItIs() throws IOException {
        cameraView.toggleCamera();
        FakeCamera2.idleMainLooper();
        assertTrue(cameraView.isUsingFrontFacingCamera());

        // On disk already, as a real recording would be, so a restore finds it.
        cameraView.startRecording(recording("drawn.mp4"));
        FakeCamera2.idleMainLooper();
        assertTrue("the recording never started", cameraView.isRecording());
        cameraView.stopRecording();
        FakeCamera2.idleMainLooper();

        assertTrue("the confirmation never opened", videoPreview().getVisibility() == View.VISIBLE);
        assertEquals(1f, videoPreview().getScaleX(), 0f);

        // A restored view's backend has made no recording to ask about, so it is told.
        SparseArray<Parcelable> state = new SparseArray<>();
        cameraView.setId(1);
        cameraView.saveHierarchyState(state);
        CameraView restored = new CameraView(context);
        restored.setId(1);
        restored.layout(0, 0, 1080, 1920);
        restored.restoreHierarchyState(state);
        assertTrue(restored.isVideoConfirmationPending());
        assertTrue(restored.isUsingFrontFacingCamera());
        assertEquals(1f, confirmationOf(restored).getScaleX(), 0f);
    }

    @Test
    public void aBackRecordingIsShownAsItIs() throws IOException {
        cameraView.showVideoConfirmation(recording("back.mp4"));

        assertEquals(1f, videoPreview().getScaleX(), 0f);
    }

    /** A file for the confirmation to open. */
    private File recording(String name) throws IOException {
        File file = new File(context.getCacheDir(), name);
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(new byte[16]);
        }
        return file;
    }

    private MediaView videoPreview() {
        return confirmationOf(cameraView);
    }

    private static MediaView confirmationOf(CameraView view) {
        for (int i = 0; i < view.getChildCount(); i++) {
            if (view.getChildAt(i) instanceof MediaView) {
                return (MediaView) view.getChildAt(i);
            }
        }
        throw new AssertionError("CameraView has no confirmation view");
    }
}
