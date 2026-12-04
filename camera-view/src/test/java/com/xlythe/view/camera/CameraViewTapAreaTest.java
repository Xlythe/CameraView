package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.content.Context;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.hardware.Camera;
import android.media.CamcorderProfile;
import android.media.MediaRecorder;
import android.os.SystemClock;
import android.view.MotionEvent;

import androidx.annotation.Nullable;

import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.shadow.ShadowSlowPictureCamera;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamcorderProfile;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowLooper;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A tap on the preview focuses and meters on the part of the camera's frame shown under the
 * finger, with the lens either way and the screen either way round. Driven on the old camera API,
 * whose documentation gives the matrix from its areas to the view: mirror a user-facing lens,
 * turn by the preview's {@code setDisplayOrientation} angle, then scale -1000..1000 onto the view,
 * here onto the frame as the preview shows it, center-cropped to fill the view.
 * Every backend maps taps through the same code, with the same turn and mirroring.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {
        ShadowAvailableTextureView.class,
        ShadowSlowPictureCamera.class,
        ShadowListingCamcorderProfile.class})
public class CameraViewTapAreaTest {
    /** A sensor mounted as on most phones: the back one a quarter turn clockwise. */
    private static final int BACK_ORIENTATION = 90;
    /** The front one a quarter turn the other way. */
    private static final int FRONT_ORIENTATION = 270;

    /**
     * Taps away from the middle and off both diagonals, so that any turn or flip of the right
     * answer lands somewhere else.
     */
    private static final float[][] TAPS = {{0.1f, 0.15f}, {0.8f, 0.2f}, {0.3f, 0.85f},
            {0.9f, 0.95f}};

    private Application context;
    private TapRecordingCameraView cameraView;

    /** Keeps every focus and metering area asked for, with the display turned as a test says. */
    private static final class TapRecordingCameraView extends CameraView {
        final List<Rect> focusAreas = new ArrayList<>();
        final List<Rect> meteringAreas = new ArrayList<>();
        /** The display's turn, in degrees. */
        int displayRotation;

        TapRecordingCameraView(Context context) {
            super(context);
        }

        @Override
        protected int getDisplayRotation() {
            return displayRotation;
        }

        @Override
        public void focus(Rect focus, Rect metering) {
            focusAreas.add(focus);
            meteringAreas.add(metering);
            super.focus(focus, metering);
        }
    }

    @Before
    public void setUp() {
        ShadowSlowPictureCamera.reset();
        context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(Manifest.permission.CAMERA);
        addCameras();
        addRecorderProfiles();
        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);
    }

    @After
    public void tearDown() {
        if (cameraView != null) {
            cameraView.close();
            idle();
        }
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        ShadowCamera.clearCameraInfo();
    }

    /**
     * The back camera, upright. Its frame turns a quarter clockwise onto the view, so the view's
     * left edge shows the frame's bottom; a transposed mapping meters the frame's top instead,
     * mirrored left to right from the finger.
     */
    @Test
    public void aBackCameraUprightMetersUnderTheFinger() {
        open(false /* front */, 0, 1080, 1920);
        assertTapsLandUnderTheFinger(false, BACK_ORIENTATION);
    }

    /** The back camera on its side, where its frame is already the right way round. */
    @Test
    public void aBackCameraOnItsSideMetersUnderTheFinger() {
        open(false /* front */, 90, 1920, 1080);
        assertTapsLandUnderTheFinger(false, BACK_ORIENTATION - 90);
    }

    /** The front camera, upright: mirrored, and turned a quarter the other way. */
    @Test
    public void aFrontCameraUprightMetersUnderTheFinger() {
        open(true /* front */, 0, 1080, 1920);
        assertTapsLandUnderTheFinger(true, FRONT_ORIENTATION);
    }

    /**
     * The front camera on its side, where the frame needs no turn but is still mirrored; a plain
     * turn meters the other side of the frame from the finger.
     */
    @Test
    public void aFrontCameraOnItsSideMetersUnderTheFinger() {
        open(true /* front */, 90, 1920, 1080);
        assertTapsLandUnderTheFinger(true, FRONT_ORIENTATION + 90);
    }

    /** The front camera on its other side, where the frame is turned half round and mirrored. */
    @Test
    public void aFrontCameraOnItsOtherSideMetersUnderTheFinger() {
        open(true /* front */, 270, 1920, 1080);
        assertTapsLandUnderTheFinger(true, FRONT_ORIENTATION + 270);
    }

    /**
     * Taps each of {@link #TAPS} and checks the areas asked for against Camera's documented
     * matrix, inverted: their middles are where the finger was, in the camera's coordinates.
     *
     * @param sensorToDisplay the clockwise turn from the sensor's frame to the display: the
     *     sensor's orientation less the display's turn for a back lens, plus it for a front one
     */
    private void assertTapsLandUnderTheFinger(boolean front, int sensorToDisplay) {
        int width = cameraView.getWidth();
        int height = cameraView.getHeight();
        // What Camera.setDisplayOrientation is given for this turn: a front lens's preview is
        // mirrored before it is turned, so its angle runs the other way.
        int displayOrientation = front ? (360 - sensorToDisplay % 360) % 360
                : (sensorToDisplay % 360 + 360) % 360;
        Matrix driverToView = new Matrix();
        driverToView.setScale(front ? -1 : 1, 1);
        driverToView.postRotate(displayOrientation);
        // The preview shows the driver's frame center-cropped to fill the view, so -1000 to 1000
        // spans the frame as shown, which reaches past the view's edges along one axis.
        RectF frame = areaFrame();
        float shownWidth = width;
        float shownHeight = height;
        if (frame != null) {
            boolean sideways = displayOrientation % 180 != 0;
            float frameWidth = sideways ? frame.height() : frame.width();
            float frameHeight = sideways ? frame.width() : frame.height();
            float scale = Math.max(width / frameWidth, height / frameHeight);
            shownWidth = frameWidth * scale;
            shownHeight = frameHeight * scale;
        }
        driverToView.postScale(shownWidth / 2000f, shownHeight / 2000f);
        driverToView.postTranslate(width / 2f, height / 2f);
        Matrix viewToDriver = new Matrix();
        assertTrue(driverToView.invert(viewToDriver));

        for (float[] share : TAPS) {
            float[] tap = {share[0] * width, share[1] * height};
            tap(tap[0], tap[1]);
            assertFalse("no area was asked for at " + Arrays.toString(tap),
                    cameraView.meteringAreas.isEmpty());
            Rect focus = cameraView.focusAreas.get(cameraView.focusAreas.size() - 1);
            Rect metering = cameraView.meteringAreas.get(cameraView.meteringAreas.size() - 1);
            float[] driver = tap.clone();
            viewToDriver.mapPoints(driver);
            String where = "for a tap at " + Arrays.toString(tap) + " with the display turned "
                    + cameraView.displayRotation + ": focus " + focus + ", metering " + metering;
            // Areas near an edge are clamped into range, which moves their middles inwards.
            assertEquals("across, " + where, driver[0], focus.centerX(), 60);
            assertEquals("down, " + where, driver[1], focus.centerY(), 60);
            assertTrue("the metering area holds the focus area, " + where,
                    metering.contains(focus.centerX(), focus.centerY()));
        }
    }

    /** The frame the open camera's areas span, as its backend reports it. */
    @Nullable
    private RectF areaFrame() {
        try {
            Field field = CameraView.class.getDeclaredField("mCameraModule");
            field.setAccessible(true);
            return ((ICameraModule) field.get(cameraView)).getAreaFrame();
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    private void open(boolean front, int displayRotation, int width, int height) {
        cameraView = new TapRecordingCameraView(context);
        cameraView.displayRotation = displayRotation;
        cameraView.layout(0, 0, width, height);
        if (front) {
            cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        }
        cameraView.open();
        idle();
        assertTrue(cameraView.isOpen());
        assertEquals(front, cameraView.isUsingFrontFacingCamera());
        // Robolectric's camera writes the preview's turn over the sensor's orientation when it is
        // given one, which a real camera never does.
        addCameras();
    }

    private static void addCameras() {
        ShadowCamera.addCameraInfo(0, info(Camera.CameraInfo.CAMERA_FACING_BACK,
                BACK_ORIENTATION));
        ShadowCamera.addCameraInfo(1, info(Camera.CameraInfo.CAMERA_FACING_FRONT,
                FRONT_ORIENTATION));
    }

    private void tap(float x, float y) {
        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
        cameraView.onTouchEvent(down);
        down.recycle();
        MotionEvent up = MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, x, y, 0);
        cameraView.onTouchEvent(up);
        up.recycle();
        idle();
    }

    private static Camera.CameraInfo info(int facing, int orientation) {
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = facing;
        info.orientation = orientation;
        info.canDisableShutterSound = true;
        return info;
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }

    /** Recorder profiles for both cameras, which MediaRecorder setup reads. */
    private static void addRecorderProfiles() {
        for (int camera = 0; camera < 2; camera++) {
            for (int quality : new int[] {
                    CamcorderProfile.QUALITY_LOW,
                    CamcorderProfile.QUALITY_HIGH,
                    CamcorderProfile.QUALITY_480P,
                    CamcorderProfile.QUALITY_720P,
                    CamcorderProfile.QUALITY_1080P,
            }) {
                ShadowCamcorderProfile.addProfile(camera, quality,
                        ShadowCamcorderProfile.createProfile(30, quality,
                                MediaRecorder.OutputFormat.MPEG_4,
                                MediaRecorder.VideoEncoder.H264, 8_000_000, 30, 1280, 720,
                                MediaRecorder.AudioEncoder.AAC, 96_000, 44_100, 1));
            }
        }
    }
}
