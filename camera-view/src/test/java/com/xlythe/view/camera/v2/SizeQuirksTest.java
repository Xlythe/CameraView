package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.ImageFormat;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.util.Size;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowGeotaggingMediaRecorder;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBuild;
import org.robolectric.shadows.ShadowMediaRecorder;

import java.io.File;
import java.lang.reflect.Field;

/**
 * The device quirks that change the sizes the Camera2 backend configures, run through the real
 * session machinery: on a phone a quirk names, what it changes, and on a phone none names,
 * nothing. The fake camera offers 1080p, 720p and 480p for every output.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowCallbackCameraCaptureSession.class,
        ShadowGeotaggingMediaRecorder.class,
        ShadowInjectableImageReader.class})
public class SizeQuirksTest {
    private final Context context = RuntimeEnvironment.getApplication();
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    /** Where a recording is written. */
    private File video;

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        ShadowInjectableImageReader.reset();
        ShadowGeotaggingMediaRecorder.forgetLocation();
        video = new File(context.getCacheDir(), "size-quirks.mp4");
    }

    @After
    public void tearDown() {
        if (module != null) {
            module.close();
            FakeCamera2.idleMainLooper();
            cameraView.release();
        }
        video.delete();
        ShadowCallbackCameraCaptureSession.reset();
        ShadowInjectableImageReader.reset();
    }

    /**
     * A Galaxy J7 Prime on API 27+ stretches a 1080p preview, so its preview is smaller. The
     * SM-G610M, whose outputs are cropped only up to API 26; the SM-G610F is cropped on every
     * API, and takes the 1080p CameraX tested there instead.
     */
    @Test
    public void aGalaxyJ7PrimesPreviewLeavesOut1080p() throws Exception {
        phone("samsung", "samsung", "SM-G610M", "on7xelte");
        open(CameraView.Quality.HIGH);

        assertEquals(FakeCamera2.SIZE_720P, previewSize());
    }

    /** Every other phone's preview is the one it was before, for this view: 1080p. */
    @Test
    public void anUnlistedPhonesPreviewIsAsBefore() throws Exception {
        open(CameraView.Quality.HIGH);

        assertEquals(FakeCamera2.SIZE_1080P, previewSize());
    }

    /**
     * A Galaxy Tab A (2016) crops its outputs at any size but the ones CameraX tested, so it
     * takes those: a 1080p preview and a 3264x1836 still, whatever the camera lists.
     */
    @Test
    public void aGalaxyTabATakesTheSizesCameraXTested() throws Exception {
        phone("samsung", "samsung", "SM-T580", "gtaxlwifi");
        open(CameraView.Quality.LOW);

        assertEquals(FakeCamera2.SIZE_1080P, previewSize());
        ImageReader still = ShadowInjectableImageReader.latestReader(ImageFormat.JPEG);
        assertNotNull(still);
        assertEquals(new Size(3264, 1836), new Size(still.getWidth(), still.getHeight()));
    }

    /** Every other phone's still is the size its quality asks for, as before. */
    @Test
    public void anUnlistedPhonesStillIsAsBefore() throws Exception {
        open(CameraView.Quality.LOW);

        ImageReader still = ShadowInjectableImageReader.latestReader(ImageFormat.JPEG);
        assertNotNull(still);
        assertFalse(new Size(3264, 1836).equals(new Size(still.getWidth(), still.getHeight())));
    }

    /** A Galaxy J5 (2017) stretches a 1080p recording, so it records at 720p. */
    @Test
    public void aGalaxyJ5RecordsBelow1080p() {
        phone("samsung", "samsung", "SM-J530F", "j5y17lte");
        open(CameraView.Quality.HIGH);

        startRecording();

        assertEquals(FakeCamera2.SIZE_720P, recordingSize());
    }

    /** A Vivo Y91i produces no frames at 720p or 1080p, so it records at 480p. */
    @Test
    public void aVivoY91iRecordsAt480p() {
        phone("vivo", "vivo", "vivo 1820", "1820");
        open(CameraView.Quality.HIGH);
        // The whole frame is recorded, so the file is the camera's size and not the view's cut.
        module.setMatchPreviewAspectRatio(false);

        startRecording();

        assertEquals(FakeCamera2.SIZE_480P, recordingSize());
    }

    /** Every other phone records at 1080p for this quality, as before. */
    @Test
    public void anUnlistedPhoneRecordsAsBefore() {
        open(CameraView.Quality.HIGH);

        startRecording();

        assertEquals(FakeCamera2.SIZE_1080P, recordingSize());
    }

    /** An Oppo A5 (2020) writes broken RAW from its back camera, so it says it writes none. */
    @Test
    public void anOppoA5WritesNoRawFromItsBackCamera() {
        phone("OPPO", "OPPO", "CPH1931", "OP4B79L1");
        openRaw();

        assertFalse(module.isPictureFormatSupported(CameraView.PictureFormat.RAW));
        assertFalse(module.isPictureFormatSupported(CameraView.PictureFormat.RAW_JPEG));
    }

    /** An Oppo Reno10 Pro writes RAW, but not beside a JPEG. */
    @Test
    public void anOppoReno10ProWritesRawButNotBesideAJpeg() {
        phone("OPPO", "OPPO", "CPH2525", "OP56DBL1");
        openRaw();

        assertTrue(module.isPictureFormatSupported(CameraView.PictureFormat.RAW));
        assertFalse(module.isPictureFormatSupported(CameraView.PictureFormat.RAW_JPEG));
    }

    /** Every other phone with RAW writes both, as before. */
    @Test
    public void anUnlistedPhoneWritesRawAndRawBesideAJpeg() {
        openRaw();

        assertTrue(module.isPictureFormatSupported(CameraView.PictureFormat.RAW));
        assertTrue(module.isPictureFormatSupported(CameraView.PictureFormat.RAW_JPEG));
    }

    private void open(CameraView.Quality quality) {
        FakeCamera2.addBackAndFrontCameras(context);
        start(quality);
    }

    private void openRaw() {
        FakeCamera2.addBackAndFrontCameras(context, FakeCamera2.RawSupport.FULL);
        start(CameraView.Quality.HIGH);
    }

    private void start(CameraView.Quality quality) {
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
        module.setQuality(quality);
        module.open();
        FakeCamera2.idleMainLooper();
    }

    private void startRecording() {
        module.startRecording(video);
        FakeCamera2.idleMainLooper();
    }

    /** The size the preview was configured at. */
    private Size previewSize() throws ReflectiveOperationException {
        return ((PreviewSession) activeSession()).getPreviewSurface().mSize;
    }

    /** The size the last recorder was set up to record at. */
    private static Size recordingSize() {
        MediaRecorder recorder = ShadowGeotaggingMediaRecorder.getLastRecorder();
        assertNotNull("no recorder was made", recorder);
        ShadowMediaRecorder shadow = Shadows.shadowOf(recorder);
        return new Size(shadow.getVideoWidth(), shadow.getVideoHeight());
    }

    /** The session the module is running, read where the module keeps it. */
    private Camera2Module.Session activeSession() throws ReflectiveOperationException {
        Field field = Camera2Module.class.getDeclaredField("mActiveSession");
        field.setAccessible(true);
        return (Camera2Module.Session) field.get(module);
    }

    /** Has Build describe a phone. */
    private static void phone(String manufacturer, String brand, String model, String device) {
        ShadowBuild.setManufacturer(manufacturer);
        ShadowBuild.setBrand(brand);
        ShadowBuild.setModel(model);
        ShadowBuild.setDevice(device);
    }
}
