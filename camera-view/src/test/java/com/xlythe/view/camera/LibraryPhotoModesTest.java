package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

import android.Manifest;
import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraExtensionCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.FakeImage;
import android.media.ImageReader;
import android.util.Size;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCameraExtensionCharacteristics;
import com.xlythe.view.camera.shadow.ShadowExtensionCameraDevice;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowRecordingGles20;
import com.xlythe.view.camera.shadow.ShadowRetiringCameraCaptureSession;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowPausedAsyncTask;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The library's own photo modes on the Camera2 backend, on a lens without the camera's own: every
 * mode is offered, night, HDR and auto are taken as a burst and merged, face retouch and
 * background blur process one picture as it is saved, and the camera's own mode, where it has
 * one, is never processed again.
 *
 * <p>The merging and processing themselves are {@link StackedFrames}, {@link ToneMapping},
 * {@link SkinSmoothing} and {@link StillBlur}, each tested on its own. Here a recording stand-in
 * does them, since Robolectric's graphics on Windows decode no JPEG; the device tests run the
 * real ones.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowExtensionCameraDevice.class,
        ShadowFrameSurfaceTexture.class,
        ShadowInjectableImageReader.class,
        ShadowRecordingGles20.class,
        ShadowRetiringCameraCaptureSession.class})
public class LibraryPhotoModesTest {
    /** The smallest JPEG that Exif can be written into. */
    private static final byte[] EMPTY_JPEG = {
            (byte) 0xFF, (byte) 0xD8, // SOI
            (byte) 0xFF, (byte) 0xD9, // EOI
    };

    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    private RecordingProcessor processor;
    private final List<File> captured = new ArrayList<>();
    private int failures;
    private int shutters;

    /** Records what it is asked to do, and writes the reference frame as the result. */
    private static final class RecordingProcessor extends PhotoModeProcessor {
        /** The frames each merge was given, as they were when it was given them. */
        final List<List<File>> merges = Collections.synchronizedList(new ArrayList<>());
        /** Whether every frame of each merge was there to read. */
        final List<Boolean> framesExisted = Collections.synchronizedList(new ArrayList<>());
        /** The mode of each merge. */
        final List<Integer> mergeModes = Collections.synchronizedList(new ArrayList<>());
        /** The pictures each single process was given. */
        final List<File> processed = Collections.synchronizedList(new ArrayList<>());
        /** The mode of each single process. */
        final List<Integer> processModes = Collections.synchronizedList(new ArrayList<>());
        /** Whether a merge succeeds. */
        volatile boolean mergeSucceeds = true;

        RecordingProcessor() {
            super(upright -> Collections.emptyList());
        }

        @Override
        boolean merge(@NonNull List<File> frames, @NonNull File destination, int photoMode,
                int quality) {
            merges.add(new ArrayList<>(frames));
            mergeModes.add(photoMode);
            boolean existed = true;
            for (File frame : frames) {
                existed &= frame.isFile();
            }
            framesExisted.add(existed);
            if (!mergeSucceeds) {
                return false;
            }
            try {
                Files.copy(frames.get(0).toPath(), destination.toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
                return true;
            } catch (IOException e) {
                return false;
            }
        }

        @Override
        boolean process(@NonNull File picture, int photoMode, int quality) {
            processed.add(picture);
            processModes.add(photoMode);
            return true;
        }
    }

    @Before
    public void setUp() {
        ShadowRetiringCameraCaptureSession.reset();
        ShadowExtensionCameraDevice.reset();
        ShadowCameraExtensionCharacteristics.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        ShadowRecordingGles20.reset();
        ICameraModule.setBlurFallbackForced(false);
        processor = new RecordingProcessor();
        ICameraModule.setPhotoModeProcessorForTesting(processor);
        context = RuntimeEnvironment.getApplication();
        MlKitForTests.bringUp();
        Shadows.shadowOf((android.app.Application) context)
                .grantPermissions(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        FakeCamera2.addBackAndFrontCameras(context);
        // The back lens has a night mode of its own; the front lens has none.
        ShadowCameraExtensionCharacteristics.setExtensions(FakeCamera2.BACK_ID,
                new int[] {CameraExtensionCharacteristics.EXTENSION_NIGHT},
                Collections.emptySet(), null);
        ShadowPausedAsyncTask.overrideExecutor(Runnable::run);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        cameraView.setShutterSoundEnabled(false);
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onImageConfirmation() {}
            @Override public void onImageCaptured(File file) { captured.add(file); }
            @Override public void onFailure() { failures++; }
            @Override public void onShutter() { shutters++; }
        });
    }

    @After
    public void tearDown() {
        ICameraModule.setPhotoModeProcessorForTesting(null);
        ICameraModule.setBlurFallbackForced(false);
        cameraView.close();
        idle();
        cameraView.release();
        MlKitForTests.takeDown();
    }

    /** A lens without the camera's own modes offers every mode, through the library's. */
    @Test
    public void everyModeIsOfferedOnALensWithoutTheCamerasOwn() {
        cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        open();
        assertEquals(Arrays.asList(CameraView.PhotoMode.NONE, CameraView.PhotoMode.BACKGROUND_BLUR,
                CameraView.PhotoMode.HDR, CameraView.PhotoMode.NIGHT,
                CameraView.PhotoMode.FACE_RETOUCH, CameraView.PhotoMode.AUTO),
                cameraView.getSupportedPhotoModes());
    }

    @Test
    public void theSupportedModesCannotBeChanged() {
        open();
        try {
            cameraView.getSupportedPhotoModes().add(CameraView.PhotoMode.NIGHT);
        } catch (UnsupportedOperationException expected) {
            return;
        }
        throw new AssertionError("expected the list to be read-only");
    }

    /**
     * Night on a lens without its own takes a burst of {@link PhotoModeProcessor#NIGHT_FRAMES},
     * merges it into the picture, reports that one picture and one shutter, and deletes the
     * frames.
     */
    @Test
    public void nightTakesABurstAndMergesItIntoOnePicture() throws Exception {
        cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        open();
        cameraView.setPhotoMode(CameraView.PhotoMode.NIGHT);
        idle();
        assertTrue(module().capturesBurst());
        File picture = new File(context.getCacheDir(), "night.jpg");

        cameraView.takePicture(picture);
        idle();
        deliverFrames(PhotoModeProcessor.NIGHT_FRAMES);
        awaitPicture();

        assertEquals(Collections.singletonList(picture), captured);
        assertEquals(0, failures);
        assertEquals("one shutter for the burst", 1, shutters);
        assertEquals(1, processor.merges.size());
        assertEquals(PhotoModeProcessor.NIGHT_FRAMES, processor.merges.get(0).size());
        assertEquals(Collections.singletonList(CameraView.PhotoMode.NIGHT), processor.mergeModes);
        assertTrue("the frames were there to merge", processor.framesExisted.get(0));
        assertEquals("in a folder of the app's cache", context.getCacheDir().getAbsoluteFile(),
                processor.merges.get(0).get(0).getAbsoluteFile().getParentFile().getParentFile());
        for (File frame : processor.merges.get(0)) {
            assertFalse("and are gone after", frame.exists());
        }
        assertTrue(picture.isFile());
    }

    /**
     * A burst asked for while the session before is still stopping waits for the next session,
     * and is taken there. Turning night on replaces the picture session, and the session before
     * stops on the closing thread, here held in its abort as a HAL slow to flush holds it. Until
     * it lets go, the next session hasn't made its reader, and a frame handed to the reader before
     * is never asked for.
     */
    @Test
    public void aBurstAskedForWhileTheSessionBeforeStopsIsTakenOnTheNext() throws Exception {
        cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        open();
        ImageReader before = ShadowInjectableImageReader.latestReader();
        File picture = new File(context.getCacheDir(), "night.jpg");
        ShadowRetiringCameraCaptureSession.holdAborts();
        try {
            cameraView.setPhotoMode(CameraView.PhotoMode.NIGHT);
            ShadowLooper.shadowMainLooper().idle();
            cameraView.takePicture(picture);
            ShadowLooper.shadowMainLooper().idle();

            assertSame("the next session waits for the one before to stop",
                    before, ShadowInjectableImageReader.latestReader());
            assertEquals("and no frame is taken yet", 0, shutters);
        } finally {
            ShadowRetiringCameraCaptureSession.releaseAborts();
        }
        idle();
        assertNotSame("the next session made a reader of its own",
                before, ShadowInjectableImageReader.latestReader());
        deliverFrames(PhotoModeProcessor.NIGHT_FRAMES);
        awaitPicture();

        assertEquals(Collections.singletonList(picture), captured);
        assertEquals(1, shutters);
        assertEquals(PhotoModeProcessor.NIGHT_FRAMES, processor.merges.get(0).size());
    }

    /**
     * A picture asked for on the line after a switch from one mode to another waits for the
     * session the switch builds, and is taken there in the new mode. Taken in the session before,
     * its frames would go with that session's reader.
     */
    @Test
    public void aPictureRightAfterSwitchingModesIsTakenInTheNewOne() throws Exception {
        cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        open();
        cameraView.setPhotoMode(CameraView.PhotoMode.NIGHT);
        idle();
        File picture = new File(context.getCacheDir(), "hdr.jpg");

        cameraView.setPhotoMode(CameraView.PhotoMode.HDR);
        cameraView.takePicture(picture);
        idle();
        deliverFrames(PhotoModeProcessor.HDR_FRAMES);
        awaitPicture();

        assertEquals(Collections.singletonList(picture), captured);
        assertEquals(0, failures);
        assertEquals(Collections.singletonList(CameraView.PhotoMode.HDR), processor.mergeModes);
        assertEquals(PhotoModeProcessor.HDR_FRAMES, processor.merges.get(0).size());
    }

    @Test
    public void hdrAndAutoTakeShorterBursts() {
        assertEquals(PhotoModeProcessor.HDR_FRAMES,
                PhotoModeProcessor.frameCount(CameraView.PhotoMode.HDR));
        assertEquals(PhotoModeProcessor.AUTO_FRAMES,
                PhotoModeProcessor.frameCount(CameraView.PhotoMode.AUTO));
        assertTrue(PhotoModeProcessor.HDR_FRAMES < PhotoModeProcessor.NIGHT_FRAMES);
        assertEquals(1, PhotoModeProcessor.frameCount(CameraView.PhotoMode.FACE_RETOUCH));
        assertEquals(1, PhotoModeProcessor.frameCount(CameraView.PhotoMode.BACKGROUND_BLUR));
        assertFalse(PhotoModeProcessor.takesBurst(CameraView.PhotoMode.NONE));
    }

    /** Face retouch takes one picture, which the library processes as it is saved. */
    @Test
    public void faceRetouchProcessesThePictureAsItIsSaved() throws Exception {
        cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        open();
        cameraView.setPhotoMode(CameraView.PhotoMode.FACE_RETOUCH);
        idle();
        assertFalse(module().capturesBurst());
        File picture = new File(context.getCacheDir(), "retouched.jpg");

        cameraView.takePicture(picture);
        idle();
        deliverFrames(1);
        awaitPicture();

        assertEquals(Collections.singletonList(picture), captured);
        assertEquals(Collections.singletonList(picture), processor.processed);
        assertEquals(Collections.singletonList(CameraView.PhotoMode.FACE_RETOUCH),
                processor.processModes);
        assertTrue(processor.merges.isEmpty());
    }

    /** A burst that cannot be merged fails the picture rather than reporting nothing. */
    @Test
    public void aMergeThatFailsFailsThePicture() throws Exception {
        processor.mergeSucceeds = false;
        cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        open();
        cameraView.setPhotoMode(CameraView.PhotoMode.HDR);
        idle();

        cameraView.takePicture(new File(context.getCacheDir(), "failed.jpg"));
        idle();
        deliverFrames(PhotoModeProcessor.HDR_FRAMES);
        awaitFailure();

        assertEquals(1, failures);
        assertTrue(captured.isEmpty());
    }

    /** The camera's own mode is the camera's: the library takes no burst and processes nothing. */
    @Test
    public void theCamerasOwnModeIsNotProcessedAgain() {
        open();
        cameraView.setPhotoMode(CameraView.PhotoMode.NIGHT);
        idle();
        assertTrue(module().isPhotoModeOn());
        assertEquals(CameraView.PhotoMode.NIGHT, module().getOwnPhotoMode());
        assertEquals(CameraView.PhotoMode.NONE, module().getProcessedPhotoMode());
        assertFalse(module().capturesBurst());
    }

    /**
     * A mode asked for through the deprecated extension calls runs only through the camera's own
     * processing, as it always has, so on a lens without it the pictures are ordinary.
     */
    @Test
    @SuppressWarnings("deprecation")
    public void theDeprecatedExtensionRunsOnlyTheCamerasOwn() {
        cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        open();
        cameraView.setExtension(CameraView.Extension.NIGHT);
        idle();
        assertEquals(CameraView.PhotoMode.NIGHT, cameraView.getPhotoMode());
        assertFalse(cameraView.isExtensionSupported(CameraView.Extension.NIGHT));
        assertTrue(cameraView.isPhotoModeSupported(CameraView.PhotoMode.NIGHT));
        assertFalse("not on", module().isPhotoModeOn());
        assertFalse(module().capturesBurst());

        cameraView.setPhotoMode(CameraView.PhotoMode.NIGHT);
        idle();
        assertTrue("the same mode asked for again, now with the library's", module().isPhotoModeOn());

        cameraView.setLensFacing(CameraView.LensFacing.BACK);
        idle();
        assertTrue(cameraView.isExtensionSupported(CameraView.Extension.NIGHT));
    }

    /**
     * With Ultra HDR asked for and written, the library's HDR gives way to it, since an Ultra
     * HDR picture keeps the whole range of light already: the pictures are Ultra HDR, and
     * nothing the mode refuses is refused.
     */
    @Test
    public void theLibrarysHdrGivesWayToUltraHdr() {
        givenJpegR();
        cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        open();
        cameraView.setPictureFormat(CameraView.PictureFormat.ULTRA_HDR);
        assertEquals(CameraView.PictureFormat.ULTRA_HDR, cameraView.getPictureFormat());

        cameraView.setPhotoMode(CameraView.PhotoMode.HDR);
        idle();

        assertFalse(module().isPhotoModeOn());
        assertTrue(cameraView.isPictureFormatSupported(CameraView.PictureFormat.ULTRA_HDR));
        assertFalse(module().capturesBurst());
        assertTrue("analysis is not refused", cameraView.startFrameAnalysis(frame -> {}));
        cameraView.stopFrameAnalysis();

        cameraView.setPictureFormat(CameraView.PictureFormat.JPEG);
        assertTrue("and in JPEG the library's HDR is on", module().isPhotoModeOn());
    }

    /** A burst and a sweep take pictures of their own, so a mode refuses them and they it. */
    @Test
    public void aBurstAndASweepAreRefusedInAMode() {
        cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        open();
        cameraView.setPhotoMode(CameraView.PhotoMode.FACE_RETOUCH);
        idle();
        List<Integer> finished = new ArrayList<>();
        cameraView.startBurst(new File(context.getCacheDir(), "burst"), 3,
                new CameraView.OnBurstListener() {
                    @Override public void onBurstFinished(int count) { finished.add(count); }
                });
        assertEquals("refused at once", Collections.singletonList(0), finished);
        assertFalse(cameraView.startPanorama(new File(context.getCacheDir(), "pano.jpg"),
                CameraView.PanoramaMode.PANORAMA, () -> {}));
    }

    /** A bracket takes pictures of its own too, so a mode refuses it as it does a burst. */
    @Test
    public void aBracketIsRefusedInAMode() {
        cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        open();
        cameraView.setPhotoMode(CameraView.PhotoMode.FACE_RETOUCH);
        idle();
        List<Integer> finished = new ArrayList<>();
        cameraView.takeBracket(new File(context.getCacheDir(), "bracket"),
                Bracket.exposure(-1, 0, 1), new Bracket.Callback() {
                    @Override public void onBracketFinished(int count) { finished.add(count); }
                });
        assertEquals("refused at once", Collections.singletonList(0), finished);
    }

    /** With no mode on, a picture is taken and reported exactly as it always was. */
    @Test
    public void withNoModeAPictureIsUntouched() throws Exception {
        open();
        File picture = new File(context.getCacheDir(), "ordinary.jpg");
        cameraView.takePicture(picture);
        idle();
        deliverFrames(1);
        awaitPicture();

        assertEquals(Collections.singletonList(picture), captured);
        assertTrue(processor.processed.isEmpty());
        assertTrue(processor.merges.isEmpty());
    }

    private void open() {
        cameraView.open();
        idle();
        assertTrue("the fake camera should open", cameraView.isOpen());
    }

    private ICameraModule module() {
        return ReflectionHelpers.getField(cameraView, "mCameraModule");
    }

    /**
     * Hands the picture session's reader a frame for each picture asked for. The session has to
     * be in place: while one replaces another, the latest reader is the session before's, which
     * no picture asks for.
     */
    private void deliverFrames(int count) {
        Object module = module();
        assertNull("the picture session is still being replaced",
                ReflectionHelpers.getField(module, "mRetirement"));
        assertNull("the next picture session isn't built yet",
                ReflectionHelpers.getField(module, "mNextSession"));
        for (int i = 0; i < count; i++) {
            ImageReader reader = ShadowInjectableImageReader.latestReader();
            assertTrue("the picture session should have made a reader", reader != null);
            ShadowInjectableImageReader.offerImage(reader, FakeImage.jpeg(1920, 1080, EMPTY_JPEG));
            idle();
            idle();
        }
    }

    /** Runs the main looper until the picture is reported, or a while has passed. */
    private void awaitPicture() throws Exception {
        long deadline = System.currentTimeMillis() + 30_000;
        while (captured.isEmpty() && failures == 0 && System.currentTimeMillis() < deadline) {
            ICameraModule.awaitPhotoModeProcessing();
            idle();
            Thread.sleep(10);
        }
        assertFalse("the picture was never reported", captured.isEmpty());
    }

    /** Runs the main looper until the picture fails, or a while has passed. */
    private void awaitFailure() throws Exception {
        long deadline = System.currentTimeMillis() + 30_000;
        while (failures == 0 && captured.isEmpty() && System.currentTimeMillis() < deadline) {
            ICameraModule.awaitPhotoModeProcessing();
            idle();
            Thread.sleep(10);
        }
    }

    /** Has both fake cameras list a JPEG_R size, which Robolectric's builder cannot add. */
    private void givenJpegR() {
        for (String id : new String[] {FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID}) {
            try {
                StreamConfigurationMap map = context.getSystemService(CameraManager.class)
                        .getCameraCharacteristics(id)
                        .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                StreamConfigurationMap withJpegR = spy(map);
                doReturn(new Size[] {new Size(1920, 1080)})
                        .when(withJpegR).getOutputSizes(ImageFormat.JPEG_R);
                FakeCamera2.setCharacteristic(context, id,
                        CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP, withJpegR);
            } catch (CameraAccessException error) {
                throw new AssertionError(error);
            }
        }
    }

    /**
     * Runs what was posted, and a picture session's swap, which a photo mode can start: the
     * session before stops on the closing thread, and only then is the next one built.
     */
    private static void idle() {
        FakeCamera2.idleMainLooper();
    }
}
