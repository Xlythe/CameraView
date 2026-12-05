package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.os.Looper;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowFocusRefusingCamera;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.List;

/**
 * A tap the old API's camera turns down, as its camera service does while it is busy.
 *
 * <p>The tap reaches the camera from the view's touch handling, so anything thrown here takes
 * the app down. What the app hears instead is a focus that came to nothing, at once, so a
 * reticle lets go rather than wait out the view's timeout.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = ShadowFocusRefusingCamera.class)
public class LegacyRefusedFocusTest {
    /** Where the tap asks the camera to focus, in the space focus() takes. */
    private static final Rect FOCUS = new Rect(-100, -100, 100, 100);
    /** Where the tap asks the camera to meter. */
    private static final Rect METERING = new Rect(-200, -200, 200, 200);

    /** The view the module reports to. */
    private TestCameraView cameraView;
    /** The module under test. */
    private LegacyCameraModule module;
    /** Each focus request the view reported, in order. */
    private final List<RectF> requested = new ArrayList<>();
    /** Whether each reported focus locked, in order. */
    private final List<Boolean> completed = new ArrayList<>();

    /** Supplies the SurfaceTexture a TextureView never produces without a hardware layer. */
    private static class TestCameraView extends CameraView {
        /** Stands in for the preview's texture. */
        private final SurfaceTexture mSurfaceTexture = new SurfaceTexture(0);

        TestCameraView(Context context) {
            super(context);
        }

        @Override
        public SurfaceTexture getSurfaceTexture() {
            return mSurfaceTexture;
        }

        void release() {
            mSurfaceTexture.release();
        }
    }

    @Before
    public void setUp() {
        ShadowFocusRefusingCamera.reset();
        Context context = RuntimeEnvironment.getApplication();
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        info.orientation = 90;
        ShadowCamera.addCameraInfo(0, info);

        cameraView = new TestCameraView(context);
        cameraView.layout(0, 0, 1080, 1920);
        cameraView.setFocusListener(new CameraView.FocusListener() {
            @Override public void onFocusRequested(RectF area) { requested.add(area); }
            @Override public void onFocusCompleted(RectF area, boolean locked) {
                completed.add(locked);
            }
        });
        module = new LegacyCameraModule(cameraView);
        module.open();
    }

    @After
    public void tearDown() {
        ShadowFocusRefusingCamera.reset();
        module.close();
        cameraView.release();
        ShadowCamera.clearCameraInfo();
    }

    @Test
    public void aTapTheCameraTurnsDownIsAFocusThatCameToNothing() {
        ShadowFocusRefusingCamera.refuseParameters(true);

        module.focus(FOCUS, METERING);
        idle();

        assertEquals("the tap is shown", 1, requested.size());
        assertEquals("and let go at once, unlocked", List.of(false), completed);
        assertFalse("no scan starts on parameters the camera never took",
                shadowCamera().hasRequestedAutoFocus());

        // Once the camera takes parameters again, a tap focuses as ever.
        ShadowFocusRefusingCamera.refuseParameters(false);
        module.focus(FOCUS, METERING);
        idle();

        assertEquals(2, requested.size());
        assertTrue(shadowCamera().hasRequestedAutoFocus());
        assertEquals("the new focus is still under way", 1, completed.size());
    }

    @Test
    public void aScanTheCameraTurnsDownIsAFocusThatCameToNothing() {
        ShadowFocusRefusingCamera.refuseAutoFocus(true);

        module.focus(FOCUS, METERING);
        idle();

        assertEquals(1, requested.size());
        assertEquals(List.of(false), completed);
    }

    /** A refused tap answers the focus it cancelled, which the camera will no longer answer. */
    @Test
    public void aTurnedDownTapLetsGoOfTheFocusBeforeIt() {
        module.focus(FOCUS, METERING);
        idle();
        assertEquals(1, requested.size());
        assertTrue("the first focus is under way", completed.isEmpty());

        ShadowFocusRefusingCamera.refuseParameters(true);
        module.focus(new Rect(300, 300, 500, 500), new Rect(200, 200, 600, 600));
        idle();

        assertEquals(2, requested.size());
        assertEquals("the reticle lets go now, not at the timeout", List.of(false), completed);
    }

    /** A camera that meters but cannot focus has no focus to report, refused or not. */
    @Test
    public void aMeteringTheCameraTurnsDownReportsNoFocus() {
        Camera camera = ReflectionHelpers.getField(module, "mCamera");
        Camera.Parameters parameters = camera.getParameters();
        ShadowCamera.ShadowParameters shadow = Shadow.extract(parameters);
        shadow.setSupportedFocusModes(Camera.Parameters.FOCUS_MODE_FIXED);
        shadow.setMaxNumFocusAreas(0);
        shadow.setMaxNumMeteringAreas(1);
        camera.setParameters(parameters);
        ShadowFocusRefusingCamera.refuseParameters(true);

        module.focus(FOCUS, METERING);
        idle();

        assertTrue(requested.isEmpty());
        assertTrue(completed.isEmpty());
    }

    /** A camera that won't hand over its parameters can't be asked to focus, and says so. */
    @Test
    public void aCameraThatWillNotReportItsParametersCannotFocus() {
        ShadowFocusRefusingCamera.refuseReads(true);

        assertFalse(module.isFocusSupported());
        module.focus(FOCUS, METERING);
        idle();

        assertTrue("nothing reached the camera, so nothing is shown", requested.isEmpty());
        assertTrue(completed.isEmpty());
    }

    private ShadowCamera shadowCamera() {
        Camera camera = ReflectionHelpers.getField(module, "mCamera");
        return Shadow.extract(camera);
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }
}
