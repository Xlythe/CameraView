package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.content.Context;
import android.graphics.Matrix;
import android.os.Looper;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.v2.Camera2Module;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Every backend reaches the preview through the module's transition: a transform it announces as
 * a rebuilt session's is glided to, any other applies at once, and either may come from any
 * thread.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class PreviewTransitionModuleTest {
    private static final int VIEW_WIDTH = 1080;
    private static final int VIEW_HEIGHT = 1440;

    /** A view that remembers every transform its preview is given. */
    private static final class TransformRecordingCameraView extends CameraView {
        /** Every transform set on the preview, in order. */
        final List<Matrix> transforms = new ArrayList<>();

        TransformRecordingCameraView(Context context) {
            super(context);
        }

        @Override
        protected void setTransform(@NonNull Matrix matrix) {
            transforms.add(new Matrix(matrix));
            super.setTransform(matrix);
        }
    }

    private TransformRecordingCameraView view;
    private ICameraModule module;

    @Before
    public void setUp() {
        // In a window, which is where a view runs what is posted to it.
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        view = new TransformRecordingCameraView(activity);
        activity.setContentView(view);
        view.layout(0, 0, VIEW_WIDTH, VIEW_HEIGHT);
        module = new Camera2Module(view);
        module.setPreviewTransform(new Matrix(), 1280, 960);
        view.transforms.clear();
        PreviewTransitionTest.setAnimatorScale(1f);
    }

    @NonNull
    private static Matrix zoom(float scale) {
        Matrix matrix = new Matrix();
        matrix.setScale(scale, scale, VIEW_WIDTH / 2f, VIEW_HEIGHT / 2f);
        return matrix;
    }

    private static void advance(long millis) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis));
    }

    @Test
    public void aRebuiltSessionsTransformGlides() {
        Matrix target = zoom(4f / 3f);
        module.expectPreviewTransition();
        module.setPreviewTransform(target, 1280, 960);
        assertTrue("nothing should move before the new session draws", view.transforms.isEmpty());

        module.dispatchPreviewFrameShown();
        advance(1_000);
        assertTrue("expected steps on the way, got " + view.transforms.size(),
                view.transforms.size() > 2);
        assertEquals(target, view.transforms.get(view.transforms.size() - 1));
    }

    @Test
    public void anyOtherTransformAppliesAtOnce() {
        Matrix target = zoom(4f / 3f);
        module.setPreviewTransform(target, 1280, 960);
        assertEquals(1, view.transforms.size());
        assertEquals(target, view.transforms.get(0));

        module.setTransform(new Matrix());
        assertEquals(new Matrix(), view.transforms.get(1));
    }

    @Test
    public void aTransformFromAnotherThreadIsShownOnTheMainOne() throws Exception {
        Matrix target = zoom(4f / 3f);
        Thread camera = new Thread(() -> {
            module.expectPreviewTransition();
            module.setPreviewTransform(target, 1280, 960);
        });
        camera.start();
        camera.join();
        assertTrue(view.transforms.isEmpty());

        advance(16);
        module.dispatchPreviewFrameShown();
        advance(1_000);
        assertTrue(view.transforms.size() > 2);
        assertEquals(target, view.transforms.get(view.transforms.size() - 1));
    }
}
