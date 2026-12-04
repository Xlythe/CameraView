package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.hardware.Camera;

import androidx.test.core.app.ApplicationProvider;

import com.xlythe.view.camera.legacy.LegacyCameraModule;
import com.xlythe.view.camera.v2.Camera2Module;
import com.xlythe.view.camera.v2.Camera2Recordings;
import com.xlythe.view.camera.x.CameraXModule;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Each backend says which way round it stored a recording's picture, so the video editor
 * steadies it the right way: the old API stores a front camera's picture as the lens saw it,
 * Camera2 mirrors it as the preview shows it wherever GL draws it, and CameraX always mirrors it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class RecordingMirrorTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private CameraView cameraView;
    private final List<File> handedOn = new ArrayList<>();

    @Before
    public void setUp() {
        Camera.CameraInfo back = new Camera.CameraInfo();
        back.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        back.orientation = 90;
        ShadowCamera.addCameraInfo(0, back);
        cameraView = new CameraView(ApplicationProvider.getApplicationContext());
        cameraView.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
            @Override
            public void onVideoConfirmation() {}

            @Override
            public void onVideoCaptured(File file) {
                handedOn.add(file);
            }

            @Override
            public void onFailure() {}
        });
    }

    @Test
    public void theOldApiStoresAFrontPictureAsTheLensSawIt() throws IOException {
        ICameraModule module = new LegacyCameraModule(cameraView) {
            @Override
            public boolean isUsingFrontFacingCamera() {
                return true;
            }
        };
        File video = record(module);
        assertEquals("0", VideoMetadata.readLibraryKey(video, VideoMetadata.KEY_MIRRORED));
        assertFalse(steadiedMirrored(video));
    }

    @Test
    public void camera2MirrorsAFrontPictureWhereGlDrawsIt() throws IOException {
        Camera2Module module = new Camera2Module(cameraView) {
            @Override
            public boolean isUsingFrontFacingCamera() {
                return true;
            }
        };
        Camera2Recordings.setMirrored(module, true);
        File video = record(module);
        assertEquals("1", VideoMetadata.readLibraryKey(video, VideoMetadata.KEY_MIRRORED));
        assertTrue(steadiedMirrored(video));

        // Where GL will not run, the camera writes it as the lens saw it.
        Camera2Recordings.setMirrored(module, false);
        video = record(module);
        assertEquals("0", VideoMetadata.readLibraryKey(video, VideoMetadata.KEY_MIRRORED));
        assertFalse(steadiedMirrored(video));
    }

    @Test
    public void cameraXMirrorsAFrontPicture() throws IOException {
        ICameraModule module = new CameraXModule(cameraView) {
            @Override
            public boolean isUsingFrontFacingCamera() {
                return true;
            }
        };
        File video = record(module);
        assertEquals("1", VideoMetadata.readLibraryKey(video, VideoMetadata.KEY_MIRRORED));
        assertTrue(steadiedMirrored(video));
    }

    @Test
    public void aBackPictureIsNeverMirrored() throws IOException {
        File video = record(new LegacyCameraModule(cameraView));
        assertEquals("0", VideoMetadata.readLibraryKey(video, VideoMetadata.KEY_MIRRORED));
        assertFalse(steadiedMirrored(video));
    }

    @Test
    public void aRecordingFromElsewhereIsMirroredWhereAFrontCameraTookIt() {
        assertTrue(RecordedMotion.isMirrored(null, true));
        assertFalse(RecordedMotion.isMirrored(null, false));
        assertTrue(RecordedMotion.isMirrored("1", false));
        assertFalse(RecordedMotion.isMirrored("0", true));
        assertTrue(RecordedMotion.isMirrored("sideways", true));
    }

    /** Hands a copy of a corpus recording over as a backend's, and waits for it. */
    private File record(ICameraModule module) throws IOException {
        File video = resource("chromium_bear_rotate_90.mp4");
        int before = handedOn.size();
        module.noteRecordingCamera();
        module.showVideoConfirmation(video);
        long until = System.currentTimeMillis() + 10_000;
        while (handedOn.size() == before && System.currentTimeMillis() < until) {
            ShadowLooper.idleMainLooper();
        }
        assertEquals(before + 1, handedOn.size());
        return video;
    }

    /** Whether the video editor takes a recording's picture as stored mirrored. */
    private static boolean steadiedMirrored(File video) throws IOException {
        long start = 1_000_000_000L;
        List<MotionRecorder.Reading> readings = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            readings.add(new MotionRecorder.Reading(MediaTags.MotionSample.TYPE_GYROSCOPE,
                    start + i * 5_000_000L, new double[] {0, 0, 0}));
        }
        assertTrue(MotionRecorder.write(video, readings, start, 1, 0));
        RecordedMotion motion = RecordedMotion.read(video);
        assertNotNull(motion);
        return motion.isMirrored();
    }

    private File resource(String name) throws IOException {
        File file = folder.newFile();
        try (InputStream in = RecordingMirrorTest.class.getResourceAsStream("/media/" + name);
                OutputStream out = new FileOutputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
        }
        return file;
    }
}
