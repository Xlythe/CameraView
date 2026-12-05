package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.graphics.Matrix;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;

import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Turning the device a half turn, from one landscape to the other, which changes neither the
 * view's size nor the activity: the preview turns with it, and the camera stays open. Camera2,
 * against Robolectric's camera service.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w800dp-h360dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class})
public class CameraViewRotationTest {
    private static final int WIDTH = 1920;
    private static final int HEIGHT = 1080;

    private FakeCamera2.TestCameraView cameraView;
    private Display device;
    /** How many times the camera closed. */
    private final AtomicInteger closes = new AtomicInteger();

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        FakeCamera2.addBackAndFrontCameras(activity);
        device = activity.getSystemService(DisplayManager.class)
                .getDisplay(Display.DEFAULT_DISPLAY);
        Shadows.shadowOf(device).setRotation(Surface.ROTATION_90);
        cameraView = new FakeCamera2.TestCameraView(activity);
        activity.setContentView(cameraView, new ViewGroup.LayoutParams(WIDTH, HEIGHT));
        cameraView.layout(0, 0, WIDTH, HEIGHT);
        cameraView.setOnCameraStateChangedListener(new CameraView.OnCameraStateChangedListener() {
            @Override public void onCameraOpened() {}

            @Override public void onCameraClosed() {
                closes.incrementAndGet();
            }
        });
        idle();
    }

    @After
    public void tearDown() {
        cameraView.close();
        idle();
        cameraView.release();
    }

    @Test
    public void aHalfTurnTurnsThePreviewWithoutClosingTheCamera() {
        cameraView.open();
        idle();
        assertTrue(cameraView.isOpen());
        assertEquals(90, cameraView.getDisplayRotation());
        float[] before = cornerAndCentre(transformOfTheTextureView());

        Shadows.shadowOf(device).setRotation(Surface.ROTATION_270);
        idle();

        assertEquals(270, cameraView.getDisplayRotation());
        assertTrue("still open", cameraView.isOpen());
        assertEquals("never closed", 0, closes.get());
        float[] after = cornerAndCentre(transformOfTheTextureView());
        // A half turn about the view's centre: the centre stays, and the top left corner of the
        // buffer lands where the bottom right was.
        assertEquals(before[2], after[2], 1f);
        assertEquals(before[3], after[3], 1f);
        assertEquals(WIDTH - before[0], after[0], 1f);
        assertEquals(HEIGHT - before[1], after[1], 1f);
    }

    @Test
    public void aClosedCameraIsLeftAloneWhenTheDeviceTurns() {
        Shadows.shadowOf(device).setRotation(Surface.ROTATION_270);
        idle();

        assertEquals(0, closes.get());
        assertEquals("opening afterwards turns by the new rotation",
                270, cameraView.getDisplayRotation());
    }

    @Test
    public void aDetachedViewHearsNothing() {
        cameraView.open();
        idle();
        float[] before = cornerAndCentre(transformOfTheTextureView());
        ((ViewGroup) cameraView.getParent()).removeView(cameraView);

        Shadows.shadowOf(device).setRotation(Surface.ROTATION_270);
        idle();

        float[] after = cornerAndCentre(transformOfTheTextureView());
        assertEquals(before[0], after[0], 0f);
        assertEquals(before[1], after[1], 0f);
    }

    /** Where the transform takes the buffer's top left corner and the view's centre. */
    private static float[] cornerAndCentre(Matrix matrix) {
        float[] points = {0, 0, WIDTH / 2f, HEIGHT / 2f};
        matrix.mapPoints(points);
        return points;
    }

    private Matrix transformOfTheTextureView() {
        TextureView texture = findTexture(cameraView);
        if (texture == null) {
            throw new AssertionError("the view has no TextureView");
        }
        return texture.getTransform(new Matrix());
    }

    private static TextureView findTexture(View view) {
        if (view instanceof TextureView) {
            return (TextureView) view;
        }
        if (view instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
                TextureView found = findTexture(((ViewGroup) view).getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }
}
