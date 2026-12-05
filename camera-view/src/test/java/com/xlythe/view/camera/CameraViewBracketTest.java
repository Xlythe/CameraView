package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.media.FakeImage;
import android.media.ImageReader;
import android.net.Uri;
import android.provider.MediaStore;
import android.util.Range;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowPausedAsyncTask;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * What CameraView does with a bracket, on the Camera2 backend: each step set on the camera before
 * its picture, the pictures handed over with what each was taken at, and the settings put back.
 *
 * <p>The pictures come from Robolectric's camera shadows, with
 * {@link ShadowInjectableImageReader} standing in for the frames a sensor would produce.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowInjectableImageReader.class})
public class CameraViewBracketTest {
    /** The smallest JPEG that Exif can be written into. */
    private static final byte[] EMPTY_JPEG = {
            (byte) 0xFF, (byte) 0xD8, // SOI
            (byte) 0xFF, (byte) 0xD9, // EOI
    };

    /** A sixtieth of a second, in nanoseconds, which the fake camera meters. */
    private static final long SIXTIETH = 16_666_667L;

    /** Longer than any step takes to settle. */
    private static final long SETTLE_MILLIS = 1_500;

    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    private File directory;
    private final Heard heard = new Heard();
    private int pictureFailures;

    /** Everything a bracket callback heard. */
    private static final class Heard implements Bracket.Callback {
        final List<File> captured = new ArrayList<>();
        final List<Uri> saved = new ArrayList<>();
        final List<Float> steps = new ArrayList<>();
        final List<Integer> finishes = new ArrayList<>();

        @Override
        public void onBracketImageCaptured(@NonNull File file, float step) {
            captured.add(file);
            steps.add(step);
        }

        @Override
        public void onBracketImageSaved(@NonNull Uri uri, float step) {
            saved.add(uri);
            steps.add(step);
        }

        @Override
        public void onBracketFinished(int count) {
            finishes.add(count);
        }
    }

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        ShadowInjectableImageReader.reset();
        context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        FakeCamera2.addExposureAndStabilization(context, FakeCamera2.BACK_ID);
        ShadowPausedAsyncTask.overrideExecutor(Runnable::run);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onImageConfirmation() {}
            @Override public void onFailure() { pictureFailures++; }
        });
        directory = new File(context.getCacheDir(), "bracket");
    }

    @After
    public void tearDown() {
        cameraView.close();
        idle();
        cameraView.release();
    }

    @Test
    public void aBracketOnAClosedCameraFinishesWithNothing() {
        cameraView.takeBracket(directory, Bracket.exposure(-1, 0, 1), heard);

        assertEquals(List.of(0), heard.finishes);
    }

    @Test(expected = IllegalArgumentException.class)
    public void aBracketTakesAtLeastOneStep() {
        Bracket.exposure();
    }

    /**
     * On a camera that exposes by hand, each step holds the metered ISO and doubles or halves the
     * exposure time, and the app's exposure is put back after.
     */
    @Test
    public void exposureStepsChangeTheTimeAtTheMeteredIso() {
        giveManualExposure();
        meter(100, SIXTIETH);
        open();
        deliverRepeatingFrames();

        cameraView.takeBracket(directory, Bracket.exposure(-1, 0, 1), heard);
        List<CaptureRequest> stills = takeEachStep(3);

        assertEquals(List.of(3), heard.finishes);
        assertEquals(3, heard.captured.size());
        assertEquals(-1f, heard.steps.get(0), 0.01f);
        assertEquals(0f, heard.steps.get(1), 0.01f);
        assertEquals(1f, heard.steps.get(2), 0.01f);
        long[] times = {SIXTIETH / 2, SIXTIETH, SIXTIETH * 2};
        for (int i = 0; i < 3; i++) {
            assertEquals(Integer.valueOf(100), stills.get(i).get(CaptureRequest.SENSOR_SENSITIVITY));
            Long time = stills.get(i).get(CaptureRequest.SENSOR_EXPOSURE_TIME);
            assertNotNull(time);
            assertEquals(times[i], time, 1);
        }
        assertEquals("the ISO goes back to auto", CameraView.ISO_AUTO, cameraView.getIso());
        assertEquals(CameraView.EXPOSURE_TIME_AUTO,
                cameraView.getExposureTime(TimeUnit.NANOSECONDS));
        for (File picture : heard.captured) {
            assertEquals("written where the caller asked", directory, picture.getParentFile());
            assertTrue(picture.isFile());
        }
    }

    /** A step the exposure time can't reach raises the ISO to make up the light. */
    @Test
    public void aStepPastTheLongestTimeRaisesTheIso() {
        giveManualExposure();
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE,
                new Range<>(100_000L, SIXTIETH));
        meter(100, SIXTIETH);
        open();
        deliverRepeatingFrames();

        cameraView.takeBracket(directory, Bracket.exposure(2), heard);
        List<CaptureRequest> stills = takeEachStep(1);

        assertEquals(Integer.valueOf(400), stills.get(0).get(CaptureRequest.SENSOR_SENSITIVITY));
        assertEquals(Long.valueOf(SIXTIETH), stills.get(0).get(CaptureRequest.SENSOR_EXPOSURE_TIME));
        assertEquals("the light the step asked for", 2f, heard.steps.get(0), 0.01f);
    }

    /**
     * A camera that can't expose by hand steps its exposure compensation, rounded to its steps
     * of a sixth of a stop, and puts the app's back after.
     */
    @Test
    public void withoutManualExposureCompensationIsStepped() {
        open();
        cameraView.setExposureCompensation(2);
        idle();

        cameraView.takeBracket(directory, Bracket.exposure(-1, 0, 1), heard);
        List<CaptureRequest> stills = takeEachStep(3);

        assertEquals(List.of(3), heard.finishes);
        int[] indices = {-6, 0, 6};
        for (int i = 0; i < 3; i++) {
            assertEquals(Integer.valueOf(indices[i]),
                    stills.get(i).get(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION));
        }
        assertEquals(1f, heard.steps.get(2), 0.01f);
        assertEquals("the app's compensation is back", 2, cameraView.getExposureCompensation());
    }

    /** A camera that can't focus by hand takes no focus bracket. */
    @Test
    public void aFocusBracketNeedsManualFocus() {
        open();
        assertFalse(cameraView.isManualFocusSupported());

        cameraView.takeBracket(directory, Bracket.focus(0, 2, 4), heard);

        assertEquals(List.of(0), heard.finishes);
        assertEquals(0, ShadowCallbackCameraCaptureSession.getCaptures().size());
    }

    /** Each focus step is the still's focus distance, held to the lens's closest. */
    @Test
    public void focusStepsAreTheStillsFocusDistances() {
        giveManualFocus(5f);
        open();
        assertTrue(cameraView.isManualFocusSupported());

        cameraView.takeBracket(directory, Bracket.focus(0, 2, 10), heard);
        List<CaptureRequest> stills = takeEachStep(3);

        assertEquals(List.of(3), heard.finishes);
        float[] distances = {0f, 2f, 5f};
        for (int i = 0; i < 3; i++) {
            assertEquals(Integer.valueOf(CaptureRequest.CONTROL_AF_MODE_OFF),
                    stills.get(i).get(CaptureRequest.CONTROL_AF_MODE));
            assertEquals(distances[i], stills.get(i).get(CaptureRequest.LENS_FOCUS_DISTANCE), 0f);
            assertEquals(distances[i], heard.steps.get(i), 0f);
        }
        assertEquals("autofocus is back", CameraView.FOCUS_DISTANCE_AUTO,
                cameraView.getFocusDistance(), 0f);
    }

    /** A picture, a burst or a second bracket asked for mid-bracket is refused. */
    @Test
    public void nothingElseCanBeTakenDuringABracket() {
        open();
        cameraView.takeBracket(directory, Bracket.exposure(-1, 1), heard);

        cameraView.takePicture(new File(directory, "single.jpg"));
        Heard second = new Heard();
        cameraView.takeBracket(directory, Bracket.exposure(0), second);
        List<Integer> burstFinishes = new ArrayList<>();
        cameraView.startBurst(directory, 3, count -> burstFinishes.add(count));

        assertEquals(1, pictureFailures);
        assertEquals(List.of(0), second.finishes);
        assertEquals(List.of(0), burstFinishes);
        assertEquals("the first goes on", 0, heard.finishes.size());
    }

    /** Closing the camera ends the bracket with what it has. */
    @Test
    public void closingTheCameraEndsTheBracket() {
        open();
        cameraView.takeBracket(directory, Bracket.exposure(-1, 0, 1), heard);
        takeEachStep(1);

        cameraView.close();
        ShadowLooper.idleMainLooper(SETTLE_MILLIS, TimeUnit.MILLISECONDS);

        assertEquals(List.of(1), heard.finishes);
    }

    @Test
    public void aGalleryBracketFilesEachPicture() throws Exception {
        open();
        cameraView.takeBracket(Bracket.exposure(-1, 1), heard);
        takeEachStep(2);
        long deadline = System.currentTimeMillis() + 30_000;
        while (heard.finishes.isEmpty() && System.currentTimeMillis() < deadline) {
            idle();
            Thread.sleep(10);
        }

        assertEquals(List.of(2), heard.finishes);
        assertEquals(2, heard.saved.size());
        for (Uri uri : heard.saved) {
            assertTrue(uri.toString(), uri.toString().startsWith(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString()));
        }
        assertEquals(0, heard.captured.size());
    }

    /**
     * Lets each step settle, and hands the camera a frame for each picture it asks for. Returns
     * the still requests, one per step.
     */
    private List<CaptureRequest> takeEachStep(int count) {
        List<CaptureRequest> stills = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int before = ShadowCallbackCameraCaptureSession.getCaptures().size();
            ShadowLooper.idleMainLooper(SETTLE_MILLIS, TimeUnit.MILLISECONDS);
            idle();
            List<CaptureRequest> captures = ShadowCallbackCameraCaptureSession.getCaptures();
            assertTrue("step " + i + " asked for no picture", captures.size() > before);
            stills.add(captures.get(captures.size() - 1));
            ImageReader reader = ShadowInjectableImageReader.latestReader();
            assertNotNull("the picture session should have made a reader", reader);
            ShadowInjectableImageReader.offerImage(reader, FakeImage.jpeg(1920, 1080, EMPTY_JPEG));
            idle();
            idle();
        }
        return stills;
    }

    private void giveManualExposure() {
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES, new int[] {
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE,
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR});
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE, new Range<>(50, 3200));
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE,
                new Range<>(100_000L, 30_000_000_000L));
    }

    private void giveManualFocus(float closest) {
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, new int[] {
                        CameraMetadata.CONTROL_AF_MODE_OFF,
                        CameraMetadata.CONTROL_AF_MODE_AUTO,
                        CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE});
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE, closest);
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION,
                CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED);
    }

    private static void meter(int iso, long timeNanos) {
        ShadowCallbackCameraCaptureSession.setResultValue(CaptureResult.SENSOR_SENSITIVITY, iso);
        ShadowCallbackCameraCaptureSession.setResultValue(CaptureResult.SENSOR_EXPOSURE_TIME,
                timeNanos);
    }

    private static void deliverRepeatingFrames() {
        for (int i = 0; i < 3; i++) {
            ShadowCallbackCameraCaptureSession.deliverRepeatingFrame();
            idle();
        }
    }

    private void open() {
        cameraView.open();
        idle();
        assertTrue("the camera should be open", cameraView.isOpen());
    }

    private static void idle() {
        ShadowLooper.idleMainLooper();
    }
}
