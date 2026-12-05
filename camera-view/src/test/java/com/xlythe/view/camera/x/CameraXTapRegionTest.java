package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.graphics.Rect;
import android.graphics.RectF;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;
import android.os.SystemClock;
import android.util.Size;
import android.view.MotionEvent;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAnnouncingCameraManager;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.util.List;
import java.util.Locale;

/**
 * A tap on a CameraX preview reaches the camera as a region of the part of the frame shown under
 * the finger, on a view whose shape crops the preview's stream.
 *
 * <p>The view is 20:9, as a tall phone's screen is, and CameraX streams the preview at 16:9 for
 * it, so the view shows only 80% of the stream across. Each tap goes through the view as a finger
 * does, and the region the camera is asked for is read back from the capture request. Its middle
 * is placed on the view as the preview shows the sensor: the stream's field of view is the largest
 * part of the camera's crop region with the stream's shape, centred, and the preview turns it
 * upright, mirrors a front lens, and scales it to fill the view.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class, ShadowConfigurableCameraDevice.class,
                ShadowInjectableImageReader.class, ShadowFrameSurfaceTexture.class,
                ShadowAvailableTextureView.class})
public class CameraXTapRegionTest {
    /** The view's width: a 20:9 screen held upright. */
    private static final int WIDTH = 1080;

    /** The view's height. */
    private static final int HEIGHT = 2400;

    /**
     * Where the finger lands, as shares of the view across and down: out towards both edges of
     * the axis the view crops, where a region spread over the whole stream lands furthest off,
     * and off both diagonals, so a turn or a flip lands elsewhere too.
     */
    private static final float[][] TAPS = {{0.08f, 0.3f}, {0.92f, 0.65f}, {0.3f, 0.15f},
            {0.75f, 0.85f}, {0.5f, 0.5f}};

    /**
     * The furthest a region's middle may land from the finger, as a share of the view each way:
     * rounding into the sensor's whole pixels. A region spread over the stream, as if the view
     * showed all of it, lands a tenth of the view off at the outer taps.
     */
    private static final float OFF_BY = 0.01f;

    private FakeCameraXHost host;

    @Before
    public void setUp() {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        // A provider left by an earlier test class describes that test's cameras and display.
        FakeCameraXHost.shutDownCameraX();
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.CAMERA);
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA_X);
        host = new FakeCameraXHost();
        CameraView view = host.getCameraView();
        assertEquals(CameraView.Backend.CAMERA_X, view.getBackend());
        ViewGroup.LayoutParams params = view.getLayoutParams();
        params.width = WIDTH;
        params.height = HEIGHT;
        view.setLayoutParams(params);
        view.layout(0, 0, WIDTH, HEIGHT);
        FakeCameraXHost.idle();
    }

    @After
    public void tearDown() {
        if (host != null) {
            host.getCameraView().close();
            FakeCameraXHost.idle();
            host.release();
        }
        // So no later test, in this class or another, binds against cameras from this one.
        FakeCameraXHost.shutDownCameraX();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** The back lens, whose frame the preview turns a quarter clockwise. */
    @Test
    public void aBackCameraTapMetersUnderTheFinger() {
        open();
        assertTapsLandUnderTheFinger(false /* front */);
    }

    /** The front lens, whose frame the preview mirrors as well as turns. */
    @Test
    public void aFrontCameraTapMetersUnderTheFinger() {
        host.getCameraView().setLensFacing(CameraView.LensFacing.FRONT);
        open();
        assertTrue(host.getCameraView().isUsingFrontFacingCamera());
        assertTapsLandUnderTheFinger(true /* front */);
    }

    private void open() {
        CameraView view = host.getCameraView();
        view.open();
        CameraXModule module = ReflectionHelpers.getField(view, "mCameraModule");
        assertTrue("CameraX should bind against the shadowed camera service",
                FakeCameraXHost.awaitBind(module));
        assertTrue("the preview's surface request sizes its buffers", FakeCameraXHost.await(
                () -> ShadowFrameSurfaceTexture.bufferSizeOf(view.getSurfaceTexture()) != null));
    }

    /**
     * Taps each of {@link #TAPS} and checks that the focus and metering regions the camera is
     * asked for each have their middle under the finger.
     */
    private void assertTapsLandUnderTheFinger(boolean front) {
        CameraView view = host.getCameraView();
        assertEquals(WIDTH, view.getWidth());
        assertEquals(HEIGHT, view.getHeight());
        Size stream = ShadowFrameSurfaceTexture.bufferSizeOf(view.getSurfaceTexture());
        assertNotNull(stream);
        // What makes this test mean anything: a stream of another shape from the view's.
        assertEquals("the preview streams at 16:9 for a 20:9 view", 16f / 9,
                (float) Math.max(stream.getWidth(), stream.getHeight())
                        / Math.min(stream.getWidth(), stream.getHeight()), 0.01f);
        // The turn from the sensor to the screen: a front lens's runs the other way, since its
        // preview is mirrored.
        int display = 90 * view.getDisplay().getRotation();
        int sensor = sensorOrientation(front ? FakeCamera2.FRONT_ID : FakeCamera2.BACK_ID);
        int turn = ((front ? sensor + display : sensor - display) % 360 + 360) % 360;

        Rect last = null;
        for (float[] share : TAPS) {
            float x = share[0] * WIDTH;
            float y = share[1] * HEIGHT;
            int requests = requestCount();
            tap(x, y);
            CaptureRequest request = awaitRegions(requests, last);
            assertNotNull("no new region reached the camera for a tap at " + x + ", " + y,
                    request);
            Rect crop = request.get(CaptureRequest.SCALER_CROP_REGION);
            if (crop == null) {
                crop = activeArray(front ? FakeCamera2.FRONT_ID : FakeCamera2.BACK_ID);
            }
            RectF fieldOfView = fieldOfView(crop, stream);
            MeteringRectangle focus = request.get(CaptureRequest.CONTROL_AF_REGIONS)[0];
            MeteringRectangle metering = request.get(CaptureRequest.CONTROL_AE_REGIONS)[0];
            assertUnderTheFinger("focus", focus.getRect(), x, y, fieldOfView, turn, front);
            assertUnderTheFinger("metering", metering.getRect(), x, y, fieldOfView, turn, front);
            last = focus.getRect();
        }
    }

    private static void assertUnderTheFinger(@NonNull String name, @NonNull Rect region, float x,
            float y, @NonNull RectF fieldOfView, int turn, boolean front) {
        float[] landed = onView(region, fieldOfView, turn, front);
        String where = String.format(Locale.US, "a tap at (%.0f, %.0f) reached the camera with a"
                + " %s region %s, which lands at (%.0f, %.0f) on the view", x, y, name,
                region.toShortString(), landed[0], landed[1]);
        assertEquals("across, " + where, x, landed[0], OFF_BY * WIDTH);
        assertEquals("down, " + where, y, landed[1], OFF_BY * HEIGHT);
    }

    /**
     * The newest repeating request, of those made after the first {@code after}, that carries
     * both focus and metering regions and a focus region other than the last tap's; null if none
     * arrives in time.
     */
    @Nullable
    private static CaptureRequest awaitRegions(int after, @Nullable Rect last) {
        CaptureRequest[] found = new CaptureRequest[1];
        FakeCameraXHost.await(() -> {
            List<CaptureRequest> requests =
                    ShadowCallbackCameraCaptureSession.getRepeatingRequests();
            for (int i = requests.size() - 1; i >= after; i--) {
                CaptureRequest request = requests.get(i);
                if (hasRegion(request, CaptureRequest.CONTROL_AF_REGIONS)
                        && hasRegion(request, CaptureRequest.CONTROL_AE_REGIONS)
                        && !request.get(CaptureRequest.CONTROL_AF_REGIONS)[0].getRect()
                                .equals(last)) {
                    found[0] = request;
                    return true;
                }
            }
            return false;
        });
        return found[0];
    }

    private static boolean hasRegion(@NonNull CaptureRequest request,
            @NonNull CaptureRequest.Key<MeteringRectangle[]> key) {
        MeteringRectangle[] regions = request.get(key);
        return regions != null && regions.length > 0 && regions[0].getMeteringWeight() > 0;
    }

    private static int requestCount() {
        return ShadowCallbackCameraCaptureSession.getRepeatingRequests().size();
    }

    /**
     * The part of the crop region a stream of this size sees: the largest with its shape,
     * centred, as camera2 defines a stream whose shape differs from the crop region's.
     */
    @NonNull
    private static RectF fieldOfView(@NonNull Rect crop, @NonNull Size stream) {
        float streamAspect = (float) stream.getWidth() / stream.getHeight();
        float width = crop.width();
        float height = crop.height();
        if (width / height > streamAspect) {
            width = height * streamAspect;
        } else {
            height = width / streamAspect;
        }
        return new RectF(crop.exactCenterX() - width / 2, crop.exactCenterY() - height / 2,
                crop.exactCenterX() + width / 2, crop.exactCenterY() + height / 2);
    }

    /**
     * Where the middle of a region of the sensor lands on the view, as the preview shows the
     * field of view: turned clockwise upright, mirrored for a front lens, then scaled to fill the
     * view, centred.
     */
    @NonNull
    private static float[] onView(@NonNull Rect region, @NonNull RectF fieldOfView, int turn,
            boolean front) {
        float u = (region.exactCenterX() - fieldOfView.left) / fieldOfView.width();
        float v = (region.exactCenterY() - fieldOfView.top) / fieldOfView.height();
        float across;
        float down;
        switch (turn) {
            case 90:
                across = 1 - v;
                down = u;
                break;
            case 180:
                across = 1 - u;
                down = 1 - v;
                break;
            case 270:
                across = v;
                down = 1 - u;
                break;
            default:
                across = u;
                down = v;
                break;
        }
        if (front) {
            across = 1 - across;
        }
        boolean sideways = turn % 180 != 0;
        float shownWidth = sideways ? fieldOfView.height() : fieldOfView.width();
        float shownHeight = sideways ? fieldOfView.width() : fieldOfView.height();
        float scale = Math.max(WIDTH / shownWidth, HEIGHT / shownHeight);
        return new float[] {WIDTH / 2f + (across - 0.5f) * shownWidth * scale,
                HEIGHT / 2f + (down - 0.5f) * shownHeight * scale};
    }

    private void tap(float x, float y) {
        CameraView view = host.getCameraView();
        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
        view.onTouchEvent(down);
        down.recycle();
        MotionEvent up = MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, x, y, 0);
        view.onTouchEvent(up);
        up.recycle();
        FakeCameraXHost.idle();
    }

    private static int sensorOrientation(@NonNull String id) {
        Integer orientation = characteristics(id).get(CameraCharacteristics.SENSOR_ORIENTATION);
        assertNotNull(orientation);
        return orientation;
    }

    @NonNull
    private static Rect activeArray(@NonNull String id) {
        Rect array = characteristics(id).get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        assertNotNull(array);
        return array;
    }

    @NonNull
    private static CameraCharacteristics characteristics(@NonNull String id) {
        try {
            return RuntimeEnvironment.getApplication().getSystemService(CameraManager.class)
                    .getCameraCharacteristics(id);
        } catch (Exception error) {
            throw new AssertionError(error);
        }
    }
}
