package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.view.Surface;

import com.xlythe.view.camera.shadow.ShadowConfiguredEgl14;
import com.xlythe.view.camera.shadow.ShadowDataSpaceSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowRecordingGles20;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Drawing an HDR stream through GL: the input surface it hands out, the 10-bit window it draws
 * into in the stream's colour space, following the frames' dataspace, where the frame goes, and
 * the ways it gives up.
 *
 * <p>The GL thread runs for real against shadows that describe an EGL with a 10-bit config and
 * the BT.2020 colour spaces, a GPU with GL_EXT_YUV_target, and frames in a dataspace the test
 * names.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = {ShadowConfiguredEgl14.class, ShadowRecordingGles20.class,
        ShadowDataSpaceSurfaceTexture.class})
public class HdrRelayTest {
    private static final String HDR_EXTENSIONS = "EGL_KHR_gl_colorspace "
            + "EGL_EXT_gl_colorspace_bt2020_hlg EGL_EXT_gl_colorspace_bt2020_pq";
    /** A decoder's HLG frames: BT.2020, HLG, limited range. */
    private static final int ITU_HLG = (6 << 16) | (8 << 22) | (2 << 27);
    /** A decoder's PQ frames. */
    private static final int ITU_PQ = (6 << 16) | (7 << 22) | (2 << 27);
    /** EGL_GL_COLORSPACE_BT2020_HLG_EXT. */
    private static final int HLG_ATTRIBUTE = 0x3540;
    /** EGL_GL_COLORSPACE_BT2020_PQ_EXT. */
    private static final int PQ_ATTRIBUTE = 0x3340;

    private SurfaceTexture mWindowTexture;
    private Surface mWindow;
    private HdrRelay mRelay;
    private final AtomicReference<Surface> mInput = new AtomicReference<>();
    private final AtomicBoolean mFailed = new AtomicBoolean();

    @Before
    public void setUp() {
        ShadowConfiguredEgl14.reset();
        ShadowRecordingGles20.reset();
        ShadowDataSpaceSurfaceTexture.reset();
        HdrEglSurface.resetCapabilities();
        ShadowConfiguredEgl14.setExtensions(HDR_EXTENSIONS);
        ShadowConfiguredEgl14.addConfig(EGL14.EGL_RED_SIZE, 10, EGL14.EGL_GREEN_SIZE, 10,
                EGL14.EGL_BLUE_SIZE, 10, EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_RENDERABLE_TYPE, 0x44, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT);
        ShadowRecordingGles20.setExtensions("GL_OES_EGL_image_external GL_EXT_YUV_target");
        ShadowDataSpaceSurfaceTexture.setDefaultDataSpace(ITU_HLG);
        mWindowTexture = new SurfaceTexture(0);
        mWindow = new Surface(mWindowTexture);
        mInput.set(null);
        mFailed.set(false);
    }

    @After
    public void tearDown() {
        if (mRelay != null) {
            mRelay.release();
        }
        mWindow.release();
        mWindowTexture.release();
        HdrEglSurface.resetCapabilities();
    }

    @Test
    public void itHandsOutAnInputAndDrawsIntoATenBitWindowInTheStreamsColourSpace() {
        start(HdrEglSurface.HLG);
        await(() -> mInput.get() != null);

        assertTrue(mInput.get().isValid());
        ShadowConfiguredEgl14.WindowSurface window = onlyWindow();
        assertEquals(10, (int) window.config.get(EGL14.EGL_RED_SIZE));
        assertEquals(HLG_ATTRIBUTE,
                (int) window.attributes.get(ShadowConfiguredEgl14.EGL_GL_COLORSPACE_KHR));
        assertFalse(mFailed.get());
    }

    @Test
    public void eachFrameIsConvertedAsItsDataspaceSays() {
        start(HdrEglSurface.HLG);
        await(() -> mInput.get() != null);
        mRelay.setCorners(new float[] {-1, 1, 1, 1, -1, -1, 1, -1});
        await(() -> ShadowRecordingGles20.uniform("uYuvToRgb") != null);

        float[] expected = HdrYuv.yuvToRgb(ITU_HLG);
        float[] matrix = new float[9];
        System.arraycopy(expected, 0, matrix, 0, 9);
        assertArrayEquals(matrix, ShadowRecordingGles20.uniform("uYuvToRgb"), 1e-6f);
        assertArrayEquals(new float[] {expected[9], expected[10], expected[11]},
                ShadowRecordingGles20.uniform("uYuvOffset"), 1e-6f);
    }

    /** Frames that say PQ move a window made for HLG to PQ. */
    @Test
    public void framesInAnotherTransferMoveTheWindowToIt() {
        ShadowDataSpaceSurfaceTexture.setDefaultDataSpace(ITU_PQ);
        start(HdrEglSurface.HLG);
        await(() -> mInput.get() != null);
        mRelay.setCorners(new float[] {-1, 1, 1, 1, -1, -1, 1, -1});

        await(() -> {
            List<ShadowConfiguredEgl14.WindowSurface> live =
                    ShadowConfiguredEgl14.getLiveWindowSurfaces();
            if (live.isEmpty()) {
                return false;
            }
            Integer colorSpace = live.get(live.size() - 1).attributes.get(
                    ShadowConfiguredEgl14.EGL_GL_COLORSPACE_KHR);
            return colorSpace != null && colorSpace == PQ_ATTRIBUTE;
        });
        assertFalse(mFailed.get());
    }

    @Test
    public void aGpuThatCannotSampleYCbCrFails() {
        ShadowRecordingGles20.setExtensions("GL_OES_EGL_image_external");
        start(HdrEglSurface.HLG);
        await(mFailed::get);
        assertTrue("its window is let go", ShadowConfiguredEgl14.getLiveWindowSurfaces().isEmpty());
    }

    @Test
    public void anEglWithoutATenBitConfigFails() {
        ShadowConfiguredEgl14.reset();
        ShadowConfiguredEgl14.setExtensions(HDR_EXTENSIONS);
        start(HdrEglSurface.PQ);
        await(mFailed::get);
    }

    @Test
    public void releasingLetsTheWindowGo() {
        start(HdrEglSurface.HLG);
        await(() -> mInput.get() != null);
        mRelay.release();
        mRelay = null;
        assertTrue(ShadowConfiguredEgl14.getLiveWindowSurfaces().isEmpty());
    }

    // ---------- Where the frame goes ----------

    @Test
    public void pointsInTheWindowAreTurnedIntoClipCoordinates() {
        float[] clip = HdrRelay.toClip(new float[] {0, 0, 100, 0, 0, 50, 100, 50}, 100, 50);
        assertArrayEquals(new float[] {-1, 1, 1, 1, -1, -1, 1, -1}, clip, 1e-6f);

        float[] middle = HdrRelay.toClip(new float[] {25, 12.5f, 75, 12.5f, 25, 37.5f, 75, 37.5f},
                100, 50);
        assertArrayEquals(new float[] {-0.5f, 0.5f, 0.5f, 0.5f, -0.5f, -0.5f, 0.5f, -0.5f},
                middle, 1e-6f);
    }

    private void start(@HdrEglSurface.ColorSpace int colorSpace) {
        mRelay = new HdrRelay(mWindow, colorSpace, new HdrRelay.Listener() {
            @Override
            public void onInputSurface(Surface surface) {
                mInput.set(surface);
            }

            @Override
            public void onFailed() {
                mFailed.set(true);
            }
        });
    }

    private static ShadowConfiguredEgl14.WindowSurface onlyWindow() {
        List<ShadowConfiguredEgl14.WindowSurface> windows =
                ShadowConfiguredEgl14.getWindowSurfaces();
        assertEquals(1, windows.size());
        assertNotNull(windows.get(0));
        return windows.get(0);
    }

    /** Runs the main looper until a condition holds, giving the GL thread time. */
    private static void await(BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.shadowMainLooper().idle();
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        throw new AssertionError("timed out");
    }
}
