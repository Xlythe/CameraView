package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

import android.Manifest;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.Camera;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.FakeImage;
import android.media.ImageReader;
import android.util.Size;

import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowJpegCamera;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowPausedAsyncTask;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A picture taken as HEIF, through the view, on the backends the tests can drive: the camera's
 * JPEG is written and tagged as before, then rewritten as a HEIF as it is handed over, which is
 * what the listener hears of.
 *
 * <p>No encoder runs here, so the encoder writes a sample HEIF in its place, noting what the
 * JPEG it was given held. The device suite runs the device's own.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowInjectableImageReader.class,
        ShadowJpegCamera.class})
public class HeifCaptureTest {
    /** The smallest JPEG that Exif can be written into, as a Camera2 frame. */
    private static final byte[] EMPTY_JPEG = {
            (byte) 0xFF, (byte) 0xD8, // SOI
            (byte) 0xFF, (byte) 0xD9, // EOI
    };

    /** How long a hand-off may take, on the writer thread and back. */
    private static final long HAND_OFF_MILLIS = 5_000;

    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    private File file;
    /** The encoder outside the tests, put back after each. */
    private HeifPictures.Encoder ownEncoder;
    /** The region encoder outside the tests, put back after each. */
    private HeifPictures.RegionEncoder ownRegionEncoder;
    /** The part of the picture the region encoder was last asked for. */
    private final AtomicReference<Rect> encodedRegion = new AtomicReference<>();
    /** The quality each encode was asked for, in order. */
    private final List<Integer> qualities = new ArrayList<>();
    /** The tags of the JPEG the encoder was last given, read as it was given. */
    private final AtomicReference<MediaTags> encodedJpeg = new AtomicReference<>();
    /** The file the listener was last told of. */
    private final AtomicReference<File> captured = new AtomicReference<>();

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf((android.app.Application) context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        ShadowCallbackCameraCaptureSession.reset();
        ShadowInjectableImageReader.reset();
        ShadowJpegCamera.reset();
        ShadowConfigurableCameraDevice.reset();
        ownEncoder = HeifPictures.sEncoder;
        HeifPictures.sEncoder = (jpeg, quality, heif) -> {
            qualities.add(quality);
            encodedJpeg.set(MediaTags.open(jpeg));
            copySampleHeif(heif);
        };
        ownRegionEncoder = HeifPictures.sRegionEncoder;
        HeifPictures.sRegionEncoder = (picture, region, quality, heif) -> {
            encodedRegion.set(region);
            copySampleHeif(heif);
        };
        HeifPictures.sSupported = true;
        // The savers run on AsyncTask's pool; run them inline so a capture completes here.
        ShadowPausedAsyncTask.overrideExecutor(Runnable::run);
        file = new File(context.getCacheDir(), "heif-capture.heic");
    }

    @After
    public void tearDown() {
        HeifPictures.sEncoder = ownEncoder;
        HeifPictures.sRegionEncoder = ownRegionEncoder;
        HeifPictures.sSupported = null;
        if (cameraView != null) {
            cameraView.close();
            idle();
            cameraView.release();
        }
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        ShadowCamera.clearCameraInfo();
        if (file.exists() && !file.delete()) {
            file.deleteOnExit();
        }
    }

    /** On Camera2, the JPEG the camera wrote becomes a HEIF with its tags and its turn. */
    @Test
    public void aCamera2PictureTakenAsHeifIsHandedOverAsOne() throws IOException {
        openCamera2();
        cameraView.setPictureFormat(CameraView.PictureFormat.HEIF);
        assertEquals(CameraView.PictureFormat.HEIF, cameraView.getPictureFormat());

        cameraView.takePicture(file);
        idle();
        deliverCamera2Frame();
        awaitHandOff();

        assertIsTheJpegAsAHeif();
        assertEquals("encoded at the picture quality",
                Collections.singletonList(cameraView.getPictureQuality()), qualities);
    }

    /**
     * A square HEIF is encoded from the centre square of the camera's 4:3 JPEG (#517), not
     * encoded whole and left at 4:3.
     */
    @Test
    public void aSquareHeifIsEncodedFromTheCentreSquare() throws IOException {
        openCamera2();
        cameraView.setAspectRatio(CameraView.AspectRatio.RATIO_1_1);
        cameraView.setPictureFormat(CameraView.PictureFormat.HEIF);

        cameraView.takePicture(file);
        idle();
        // A real 403x302 JPEG, since the square is worked out from the picture's own size.
        byte[] jpeg = readMedia("libavif_paris_xmp_trailing_null.jpg");
        ShadowInjectableImageReader.offerImage(
                ShadowInjectableImageReader.latestReader(ImageFormat.JPEG),
                FakeImage.jpeg(403, 302, jpeg));
        idle();
        awaitHandOff();

        assertEquals("the centre square was encoded", new Rect(50, 0, 352, 302),
                encodedRegion.get());
        assertTrue("and not the whole picture", qualities.isEmpty());
        assertEquals(MediaTags.FORMAT_HEIF, MediaTags.open(file).getFormat());
    }

    /** On the old camera API, likewise. */
    @Test
    public void anOldApiPictureTakenAsHeifIsHandedOverAsOne() throws IOException {
        addOldApiCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK, 90);
        addOldApiCamera(1, Camera.CameraInfo.CAMERA_FACING_FRONT, 270);
        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        listen();
        cameraView.open();
        idle();
        cameraView.setPictureFormat(CameraView.PictureFormat.HEIF);

        cameraView.takePicture(file);
        awaitHandOff();

        assertEquals(1, ShadowJpegCamera.getPicturesTaken());
        assertIsTheJpegAsAHeif();
    }

    /** A picture taken as JPEG is left as the camera wrote it. */
    @Test
    public void aJpegIsNotRewritten() throws IOException {
        openCamera2();
        File jpeg = new File(context.getCacheDir(), "heif-capture.jpg");
        try {
            cameraView.takePicture(jpeg);
            idle();
            deliverCamera2Frame();
            awaitHandOff();

            assertEquals(MediaTags.FORMAT_JPEG, MediaTags.open(jpeg).getFormat());
            assertTrue("nothing was encoded", qualities.isEmpty());
        } finally {
            assertTrue(jpeg.delete());
        }
    }

    /** The format is the one asked for at the shutter: changing it afterwards changes nothing. */
    @Test
    public void theFormatAtTheShutterIsTheOneWritten() throws IOException {
        openCamera2();
        cameraView.setPictureFormat(CameraView.PictureFormat.HEIF);
        cameraView.takePicture(file);
        idle();
        cameraView.setPictureFormat(CameraView.PictureFormat.JPEG);
        deliverCamera2Frame();
        awaitHandOff();

        assertEquals(MediaTags.FORMAT_HEIF, MediaTags.open(file).getFormat());
    }

    /**
     * HEIF is the camera's JPEG, rewritten, so switching between the two keeps the session, and
     * the preview with it, where Ultra HDR's own still format builds a new one.
     */
    @Test
    @Config(shadows = ShadowConfigurableCameraDevice.class)
    public void switchingBetweenJpegAndHeifKeepsTheSession() {
        openCamera2();
        int sessions = ShadowConfigurableCameraDevice.getSessions().size();
        assertTrue("the camera opened a session", sessions > 0);

        cameraView.setPictureFormat(CameraView.PictureFormat.HEIF);
        idle();
        cameraView.setPictureFormat(CameraView.PictureFormat.JPEG);
        idle();

        assertEquals(sessions, ShadowConfigurableCameraDevice.getSessions().size());
    }

    /** Without an encoder, HEIF isn't offered, and asking for it leaves pictures as JPEG. */
    @Test
    public void withoutAnEncoderHeifIsNotOffered() {
        HeifPictures.sSupported = false;
        openCamera2();

        assertFalse(cameraView.isPictureFormatSupported(CameraView.PictureFormat.HEIF));
        cameraView.setPictureFormat(CameraView.PictureFormat.HEIF);
        assertEquals(CameraView.PictureFormat.JPEG, cameraView.getPictureFormat());
    }

    /** takePicture() names a HEIF picture's file as one, which the gallery checks. */
    @Test
    public void aHeifPictureIsNamedAsOne() {
        assertEquals(".heic", CameraView.pictureExtension(CameraView.PictureFormat.HEIF));
        assertEquals(".jpg", CameraView.pictureExtension(CameraView.PictureFormat.JPEG));
    }

    /**
     * A camera that writes its own HEIC is given the picture to write: no JPEG, no encoding, at
     * the picture quality, and tagged and turned as its JPEG was.
     */
    @Test
    public void aCamera2CameraThatWritesHeicWritesItsOwn() throws IOException {
        FakeCamera2.addBackAndFrontCameras(context);
        givenHeic();
        openAddedCamera2();
        File jpeg = new File(context.getCacheDir(), "heif-capture.jpg");
        try {
            cameraView.takePicture(jpeg);
            idle();
            deliverCamera2Frame();
            awaitHandOff();
            MediaTags asJpeg = MediaTags.open(jpeg);
            captured.set(null);

            cameraView.setPictureFormat(CameraView.PictureFormat.HEIF);
            idle();
            ImageReader reader = ShadowInjectableImageReader.latestReader(ImageFormat.HEIC);
            assertNotNull("the session was rebuilt around a HEIC reader", reader);
            cameraView.takePicture(file);
            idle();
            assertEquals("the camera compresses its HEIC at the picture quality",
                    (Integer) cameraView.getPictureQuality(), lastStillQuality());
            ShadowInjectableImageReader.offerImage(reader,
                    FakeImage.heic(1920, 1080, sampleHeif()));
            idle();
            awaitHandOff();

            assertEquals(file, captured.get());
            assertTrue("nothing was encoded", qualities.isEmpty());
            MediaTags heif = MediaTags.open(file);
            assertEquals(MediaTags.FORMAT_HEIF, heif.getFormat());
            assertEquals(asJpeg.getMake(), heif.getMake());
            assertEquals(asJpeg.getModel(), heif.getModel());
            assertEquals(asJpeg.getSoftware(), heif.getSoftware());
            assertEquals(asJpeg.getRotation(), heif.getRotation());
            assertEquals(asJpeg.isMirrored(), heif.isMirrored());
        } finally {
            assertTrue(jpeg.delete());
        }
    }

    /**
     * A JPEG that is to be encoded as HEIF is taken at the highest quality, so the picture is
     * compressed once at the picture quality. A JPEG kept as one is taken at the picture quality.
     */
    @Test
    public void aJpegForHeifIsTakenAtTheHighestQuality() {
        openCamera2();
        cameraView.setPictureQuality(80);
        cameraView.takePicture(new File(context.getCacheDir(), "quality.jpg"));
        idle();
        assertEquals((Integer) 80, lastStillQuality());

        cameraView.setPictureFormat(CameraView.PictureFormat.HEIF);
        idle();
        cameraView.takePicture(file);
        idle();
        assertEquals((Integer) 100, lastStillQuality());
    }

    /** The old camera API's JPEG quality follows the format on the open camera. */
    @Test
    public void theOldApisJpegForHeifIsTakenAtTheHighestQuality() {
        addOldApiCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK, 90);
        addOldApiCamera(1, Camera.CameraInfo.CAMERA_FACING_FRONT, 270);
        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        cameraView.open();
        idle();
        Camera camera = ShadowJpegCamera.getLastCamera();
        assertEquals(cameraView.getPictureQuality(), camera.getParameters().getJpegQuality());

        cameraView.setPictureFormat(CameraView.PictureFormat.HEIF);
        assertEquals(100, camera.getParameters().getJpegQuality());
        cameraView.setPictureFormat(CameraView.PictureFormat.JPEG);
        assertEquals(cameraView.getPictureQuality(), camera.getParameters().getJpegQuality());
    }

    /** The JPEG quality of the last still the camera was asked for, or null for none. */
    private static Integer lastStillQuality() {
        Integer quality = null;
        for (CaptureRequest request : ShadowCallbackCameraCaptureSession.getCaptures()) {
            Byte asked = request.get(CaptureRequest.JPEG_QUALITY);
            if (asked != null) {
                quality = (int) asked;
            }
        }
        return quality;
    }

    /** Has both fake cameras list a HEIC size, as a phone that writes its own does. */
    private void givenHeic() {
        for (String id : new String[] {FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID}) {
            try {
                StreamConfigurationMap map = context.getSystemService(CameraManager.class)
                        .getCameraCharacteristics(id)
                        .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                // A spy, because Robolectric's builder has no HEIC configuration to add to.
                StreamConfigurationMap withHeic = spy(map);
                doReturn(new Size[] {new Size(1920, 1080)})
                        .when(withHeic).getOutputSizes(ImageFormat.HEIC);
                doReturn(new Size[0]).when(withHeic).getHighResolutionOutputSizes(ImageFormat.HEIC);
                FakeCamera2.setCharacteristic(context, id,
                        CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP, withHeic);
            } catch (CameraAccessException error) {
                throw new AssertionError(error);
            }
        }
    }

    /** A HEIF a camera made, as bytes. */
    private static byte[] sampleHeif() throws IOException {
        File file = File.createTempFile("sample", ".heic");
        try {
            copySampleHeif(file);
            return Files.readAllBytes(file.toPath());
        } finally {
            assertTrue(file.delete());
        }
    }

    private void openCamera2() {
        FakeCamera2.addBackAndFrontCameras(context);
        openAddedCamera2();
    }

    private void openAddedCamera2() {
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA2);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        listen();
        cameraView.open();
        idle();
        assertTrue("the camera opened", cameraView.isOpen());
    }

    private void listen() {
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onImageConfirmation() {}
            @Override public void onImageCaptured(File captured) {
                HeifCaptureTest.this.captured.set(captured);
            }
            @Override public void onFailure() {}
        });
    }

    /** Hands the picture session's reader a JPEG frame, as the camera would. */
    private void deliverCamera2Frame() {
        ImageReader reader = ShadowInjectableImageReader.latestReader(ImageFormat.JPEG);
        assertNotNull("the picture session should have made a reader", reader);
        ShadowInjectableImageReader.offerImage(reader, FakeImage.jpeg(1920, 1080, EMPTY_JPEG));
        idle();
    }

    /** Waits for the listener to hear of the picture, which the writer thread hands back. */
    private void awaitHandOff() {
        long deadline = System.currentTimeMillis() + HAND_OFF_MILLIS;
        while (captured.get() == null && System.currentTimeMillis() < deadline) {
            idle();
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        assertNotNull("the picture was never handed over", captured.get());
    }

    /** The picture is a HEIF that kept what the camera's JPEG held, with nothing left beside. */
    private void assertIsTheJpegAsAHeif() throws IOException {
        assertEquals(file, captured.get());
        MediaTags jpeg = encodedJpeg.get();
        assertNotNull("the JPEG was never encoded", jpeg);
        assertEquals(MediaTags.FORMAT_JPEG, jpeg.getFormat());
        assertNotNull("the camera's JPEG names its maker", jpeg.getMake());

        MediaTags heif = MediaTags.open(file);
        assertEquals(MediaTags.FORMAT_HEIF, heif.getFormat());
        assertEquals(jpeg.getMake(), heif.getMake());
        assertEquals(jpeg.getModel(), heif.getModel());
        assertEquals(jpeg.getSoftware(), heif.getSoftware());
        assertEquals(jpeg.getCaptureTime(), heif.getCaptureTime());
        assertEquals(jpeg.getRotation(), heif.getRotation());
        assertEquals(jpeg.isMirrored(), heif.isMirrored());
        File[] left = file.getParentFile().listFiles((dir, name) -> name.contains("partial"));
        assertEquals("the partial HEIF was moved into place", 0,
                left == null ? 0 : left.length);
    }

    /** Writes a HEIF a camera made, in place of an encoder. */
    static void copySampleHeif(File into) throws IOException {
        try (InputStream in = HeifCaptureTest.class.getResourceAsStream(
                "/media/androidx_sample_still_photo.heic");
                OutputStream out = new FileOutputStream(into)) {
            assertNotNull(in);
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        }
    }

    /** The bytes of a picture in the test media. */
    private static byte[] readMedia(String name) throws IOException {
        try (InputStream in = HeifCaptureTest.class.getResourceAsStream("/media/" + name)) {
            assertNotNull(name, in);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static void addOldApiCamera(int id, int facing, int orientation) {
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = facing;
        info.orientation = orientation;
        info.canDisableShutterSound = true;
        ShadowCamera.addCameraInfo(id, info);
    }

    /** Runs what was posted, and a Camera2 session's swap, which waits on the closing thread. */
    private static void idle() {
        FakeCamera2.idleMainLooper();
    }
}
