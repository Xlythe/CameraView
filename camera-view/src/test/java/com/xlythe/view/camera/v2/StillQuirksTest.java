package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;
import android.os.Looper;
import android.util.Range;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBuild;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The device quirks that change when a picture is sent and what the preview asks for, run
 * through the real capture machinery: on a phone a quirk names, what it changes, and on a phone
 * none names, nothing.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowCallbackCameraCaptureSession.class})
public class StillQuirksTest {
    /** The frame rate ranges the camera publishes, for the LEGACY range to be picked from. */
    private static final Range<?>[] FPS_RANGES = {
            new Range<>(15, 15), new Range<>(7, 30), new Range<>(30, 30), new Range<>(15, 30)};

    private final Context context = RuntimeEnvironment.getApplication();
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    /** Where a picture is written. */
    private File output;
    /** How many pictures failed. */
    private final AtomicInteger failures = new AtomicInteger();

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        output = new File(context.getCacheDir(), "still-quirks.jpg");
    }

    @After
    public void tearDown() {
        if (module != null) {
            module.close();
            FakeCamera2.idleMainLooper();
            cameraView.release();
        }
        output.delete();
        ShadowCallbackCameraCaptureSession.reset();
    }

    /** A Samsung LEGACY camera holds a picture until the preview's first frame is in. */
    @Test
    public void aSamsungLegacyCameraWaitsForThePreviewsFirstFrame() {
        phone("samsung", "samsung", "SM-J120H", "j1x3g");
        openWithoutFrames(CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY);

        module.takePicture(output);
        FakeCamera2.idleMainLooper();
        assertEquals("the picture waits", 0, stills().size());

        deliverFrames(1);

        assertEquals("and goes with the first frame", 1, stills().size());
    }

    /** A Pixel 6 before API 34 holds a picture for the preview's first ten frames. */
    @Test
    @Config(sdk = 33)
    public void aPixel6WaitsForTheFirstTenFrames() {
        phone("Google", "google", "Pixel 6", "oriole");
        openWithoutFrames(CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL);

        module.takePicture(output);
        FakeCamera2.idleMainLooper();
        deliverFrames(9);
        assertEquals("nine aren't enough", 0, stills().size());

        deliverFrames(1);

        assertEquals(1, stills().size());
    }

    /** A picture whose frames never come goes anyway, late. */
    @Test
    @Config(sdk = 33)
    public void aPictureWhoseFramesNeverComeGoesAnyway() {
        phone("Google", "google", "Pixel 7", "panther");
        openWithoutFrames(CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL);

        module.takePicture(output);
        FakeCamera2.idleMainLooper();
        assertEquals(0, stills().size());
        shadowOf(Looper.getMainLooper())
                .idleFor(Duration.ofMillis(PictureSession.REPEATING_FRAMES_TIMEOUT_MILLIS));

        assertEquals(1, stills().size());
    }

    /** A picture waiting for its frames when the camera closes fails, rather than vanishing. */
    @Test
    @Config(sdk = 33)
    public void aPictureWaitingWhenTheCameraClosesFails() {
        phone("Google", "google", "Pixel 6 Pro", "raven");
        openWithoutFrames(CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL);

        module.takePicture(output);
        FakeCamera2.idleMainLooper();
        module.close();
        FakeCamera2.idleMainLooper();

        assertEquals(1, failures.get());
        assertEquals(0, stills().size());
    }

    /** Every other phone sends a picture at once, as before. */
    @Test
    public void anUnlistedPhoneSendsAPictureAtOnce() {
        openWithoutFrames(CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY);

        module.takePicture(output);
        FakeCamera2.idleMainLooper();

        assertEquals(1, stills().size());
    }

    /**
     * A LEGACY camera's preview asks for the range that tops out at 30 and reaches lowest, so
     * exposure can lengthen in the dark.
     */
    @Test
    public void aLegacyCamerasPreviewAsksForARangeThatReachesLow() {
        open(CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY);

        assertEquals(new Range<>(7, 30),
                repeating().get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE));
    }

    /** Every other camera's preview leaves the range to the camera, as before. */
    @Test
    public void aFullCamerasPreviewAsksForNoRange() {
        open(CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL);

        assertNull(repeating().get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE));
    }

    /**
     * A Samsung front camera before API 33 mirrors the focus region, so it is mirrored first;
     * the exposure region is left where it was asked for.
     */
    @Test
    @Config(sdk = 32)
    public void aSamsungFrontCameraIsAskedToFocusOnTheMirroredRegion() {
        phone("samsung", "samsung", "SM-G991B", "o1s");
        openFront();

        module.focus(new Rect(-1000, -100, -800, 100), new Rect(-1000, -100, -800, 100));
        FakeCamera2.idleMainLooper();

        assertEquals("the right edge of the 4000 pixel wide active array",
                new Rect(3600, 1350, 4000, 1650), focusRegion());
        assertEquals("the exposure region where it was asked for",
                new Rect(0, 1350, 400, 1650), exposureRegion());
    }

    /** Every other camera is asked to focus where it was asked, as before. */
    @Test
    @Config(sdk = 32)
    public void anUnlistedFrontCameraIsAskedToFocusWhereAsked() {
        phone("Google", "google", "Pixel 6", "oriole");
        openFront();

        module.focus(new Rect(-1000, -100, -800, 100), new Rect(-1000, -100, -800, 100));
        FakeCamera2.idleMainLooper();

        assertEquals(new Rect(0, 1350, 400, 1650), focusRegion());
    }

    /** A picture is focused where the preview is, mirrored too. */
    @Test
    @Config(sdk = 32)
    public void aSamsungFrontCamerasPictureIsFocusedOnTheMirroredRegionToo() {
        phone("samsung", "samsung", "SM-G991B", "o1s");
        openFront();
        module.focus(new Rect(-1000, -100, -800, 100), new Rect(-1000, -100, -800, 100));
        FakeCamera2.idleMainLooper();

        module.takePicture(output);
        FakeCamera2.idleMainLooper();

        assertEquals(1, stills().size());
        MeteringRectangle[] regions = stills().get(0).get(CaptureRequest.CONTROL_AF_REGIONS);
        assertNotNull(regions);
        assertEquals(new Rect(3600, 1350, 4000, 1650), regions[0].getRect());
    }

    /** The session opens, with the preview's frames held back until a test delivers them. */
    private void openWithoutFrames(int hardwareLevel) {
        ShadowCallbackCameraCaptureSession.setDeliverCallbacks(false);
        open(hardwareLevel);
        assertFalse(ShadowCallbackCameraCaptureSession.getRepeatingRequests().isEmpty());
        ShadowCallbackCameraCaptureSession.setDeliverCallbacks(true);
    }

    private void open(int hardwareLevel) {
        FakeCamera2.addBackAndFrontCameras(context, true /* faceDetection */, hardwareLevel);
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES, fpsRanges());
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onImageConfirmation() {}
            @SuppressWarnings("deprecation")
            @Override public void onFailure() { failures.incrementAndGet(); }
        });
        module = new Camera2Module(cameraView);
        module.open();
        FakeCamera2.idleMainLooper();
    }

    private void openFront() {
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
        module.setLensFacing(CameraView.LensFacing.FRONT);
        module.open();
        FakeCamera2.idleMainLooper();
    }

    /** Delivers more of the preview's frames, as the camera would. */
    private static void deliverFrames(int frames) {
        for (int i = 0; i < frames; i++) {
            ShadowCallbackCameraCaptureSession.deliverRepeatingFrame();
            FakeCamera2.idleMainLooper();
        }
    }

    @SuppressWarnings("unchecked")
    private static Range<Integer>[] fpsRanges() {
        return (Range<Integer>[]) FPS_RANGES;
    }

    /** The request the camera is repeating. */
    private static CaptureRequest repeating() {
        CaptureRequest request = ShadowCallbackCameraCaptureSession.getLastRepeatingRequest();
        assertNotNull("a repeating request", request);
        return request;
    }

    /** The region the repeating request asks autofocus to focus on. */
    private static Rect focusRegion() {
        MeteringRectangle[] regions = repeating().get(CaptureRequest.CONTROL_AF_REGIONS);
        assertNotNull("a focus region", regions);
        return regions[0].getRect();
    }

    /** The region the repeating request asks auto-exposure to meter. */
    private static Rect exposureRegion() {
        MeteringRectangle[] regions = repeating().get(CaptureRequest.CONTROL_AE_REGIONS);
        assertNotNull("an exposure region", regions);
        return regions[0].getRect();
    }

    /** One-off requests carrying a picture, which are the only ones that set a JPEG quality. */
    private static List<CaptureRequest> stills() {
        List<CaptureRequest> stills = new ArrayList<>();
        for (CaptureRequest request : ShadowCallbackCameraCaptureSession.getCaptures()) {
            if (request.get(CaptureRequest.JPEG_QUALITY) != null) {
                stills.add(request);
            }
        }
        return stills;
    }

    /** Has Build describe a phone. */
    private static void phone(String manufacturer, String brand, String model, String device) {
        ShadowBuild.setManufacturer(manufacturer);
        ShadowBuild.setBrand(brand);
        ShadowBuild.setModel(model);
        ShadowBuild.setDevice(device);
    }
}
