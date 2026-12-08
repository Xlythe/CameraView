package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * A closed Camera2 camera starts no renderer. It has no frames to draw, and a renderer started
 * for a camera that is never opened runs for as long as the process does. The camera brings one
 * up as it opens, for whatever is set by then, and takes it down as it closes.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowCallbackCameraCaptureSession.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class ClosedCameraRendererTest {
    /** The name Camera2Module gives the thread that draws the preview through GL. */
    private static final String RENDERER = "CameraViewCamera2Renderer";

    /** How long a stopped renderer's thread is given to finish, since it quits rather than dies. */
    private static final long THREAD_EXIT_MILLIS = 2_000;

    /** The view the module shows its preview in. */
    private FakeCamera2.TestCameraView cameraView;
    /** The camera under test, opened and closed by each test as it needs. */
    private Camera2Module module;
    /** Renderers already running when the test starts, left by nothing this test does. */
    private int renderersBefore;

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        Context context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
        renderersBefore = renderers();
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
    }

    @Test
    public void aRendererSetWhileClosedWaitsForTheCamera() throws InterruptedException {
        module.setFrameRenderer(frame -> false);
        FakeCamera2.idleMainLooper();
        assertEquals("a closed camera starts no renderer", renderersBefore, renderers());

        module.open();
        FakeCamera2.idleMainLooper();
        assertEquals("the camera brings it up as it opens", renderersBefore + 1, renderers());

        module.close();
        FakeCamera2.idleMainLooper();
        assertTrue("and takes it down as it closes", awaitRenderers(renderersBefore));
    }

    /**
     * Log is drawn through a renderer of the library's own, from Android 14. Asked for on a camera
     * that is not open yet, it waits for the camera too.
     */
    @Test
    @Config(minSdk = 34)
    public void aLogRangeSetWhileClosedWaitsForTheCamera() {
        module.setDynamicRange(CameraView.DynamicRange.LOG);
        FakeCamera2.idleMainLooper();
        assertEquals("a closed camera starts no renderer", renderersBefore, renderers());

        module.open();
        FakeCamera2.idleMainLooper();
        assertNotNull("the camera brings it up as it opens", module.getEffect());
    }

    private static int renderers() {
        int count = 0;
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (RENDERER.equals(thread.getName()) && thread.isAlive()) {
                count++;
            }
        }
        return count;
    }

    /** @return whether no more than {@code count} renderers run once they have had time to end */
    private static boolean awaitRenderers(int count) throws InterruptedException {
        long deadline = System.currentTimeMillis() + THREAD_EXIT_MILLIS;
        while (renderers() > count && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        return renderers() <= count;
    }
}
