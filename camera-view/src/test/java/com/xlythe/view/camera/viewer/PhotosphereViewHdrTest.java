package com.xlythe.view.camera.viewer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.graphics.PixelFormat;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.os.Looper;
import android.view.Display;
import android.view.Surface;
import android.view.View;
import android.widget.FrameLayout;

import com.xlythe.view.camera.MediaTags;
import com.xlythe.view.camera.gl.HdrEglSurface;
import com.xlythe.view.camera.gl.HdrYuv;
import com.xlythe.view.camera.shadow.ShadowConfiguredEgl14;
import com.xlythe.view.camera.shadow.ShadowDataSpaceSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowRecordingGles20;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * A 360° HLG or PQ video drawn in HDR: when it is, how it reaches a 10-bit surface over the
 * TextureView's own texture, following the frames' own dataspace, and every way back to SDR.
 *
 * <p>The GL thread runs for real against shadows that describe an EGL with a 10-bit config and
 * the BT.2020 colour spaces, a GPU with GL_EXT_YUV_target, and frames in a dataspace the test
 * names.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = {ShadowAvailableTextureView.class, ShadowConfiguredEgl14.class,
        ShadowDataSpaceSurfaceTexture.class, ShadowRecordingGles20.class})
public class PhotosphereViewHdrTest {
    private static final String HDR_EXTENSIONS = "EGL_KHR_gl_colorspace "
            + "EGL_EXT_gl_colorspace_bt2020_hlg EGL_EXT_gl_colorspace_bt2020_pq";
    private static final int VIEW_WIDTH = 400;
    private static final int VIEW_HEIGHT = 300;
    /**
     * A decoder's HLG frames: BT.2020, HLG, limited range, as DataSpace.pack makes them. Spelled
     * out, since DataSpace arrived in Android 13 and one test here runs on 12L.
     */
    private static final int ITU_HLG = (6 << 16) | (8 << 22) | (2 << 27);
    /** A decoder's PQ frames. */
    private static final int ITU_PQ = (6 << 16) | (7 << 22) | (2 << 27);
    /** BT.709 frames, which are SDR: BT.709, its transfer, limited range. */
    private static final int BT709 = (1 << 16) | (3 << 22) | (2 << 27);

    private Activity mActivity;
    private FrameLayout mParent;
    private final List<Surface> mVideoSurfaces = new ArrayList<>();

    @Before
    public void setUp() {
        ShadowConfiguredEgl14.reset();
        ShadowDataSpaceSurfaceTexture.reset();
        ShadowRecordingGles20.reset();
        HdrEglSurface.resetCapabilities();
        PhotosphereView.resetHdrFailure();
        mVideoSurfaces.clear();
        mActivity = Robolectric.buildActivity(Activity.class).setup().get();
        mParent = new FrameLayout(mActivity);
        mActivity.setContentView(mParent);
        idle();
        // A device that can: an HDR display, EGL's colour spaces and a 10-bit config, a GPU that
        // samples raw Y'CbCr, and HLG frames.
        makeTheDisplayHdr();
        ShadowConfiguredEgl14.setExtensions(HDR_EXTENSIONS);
        ShadowConfiguredEgl14.addConfig(EGL14.EGL_RED_SIZE, 10, EGL14.EGL_GREEN_SIZE, 10,
                EGL14.EGL_BLUE_SIZE, 10, EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_RENDERABLE_TYPE, 0x44, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT);
        ShadowRecordingGles20.setExtensions("GL_OES_EGL_image_external GL_EXT_YUV_target");
        ShadowDataSpaceSurfaceTexture.setDefaultDataSpace(ITU_HLG);
    }

    @After
    public void tearDown() {
        mParent.removeAllViews();
        idle();
        HdrEglSurface.resetCapabilities();
        PhotosphereView.resetHdrFailure();
    }

    // ---------- Drawn in HDR ----------

    @Test
    public void anHlgVideoIsDrawnIntoATenBitHlgSurface() {
        PhotosphereView view = showVideo(MediaTags.TRANSFER_HLG);
        awaitHdr(view, HdrEglSurface.HLG);

        // Drawn into the TextureView's own texture, which shows it as HDR from Android 14.
        assertEquals(View.VISIBLE, view.getGlView().getVisibility());
        assertEquals(ActivityInfo.COLOR_MODE_HDR, mActivity.getWindow().getColorMode());
        ShadowConfiguredEgl14.WindowSurface window = awaitValue(() -> liveWindow(texture(view)));
        assertEquals(10, (int) window.config.get(EGL14.EGL_RED_SIZE));
        assertEquals(0x3540, (int) window.attributes.get(ShadowConfiguredEgl14.EGL_GL_COLORSPACE_KHR));
        assertEquals(HdrEglSurface.HLG, view.getRenderer().getColorMode());
    }

    /**
     * Until the video's surface has a frame it says nothing about the video, so the sphere stays
     * in HDR, as the tags say, however often it is drawn.
     */
    @Test
    public void noFrameYetKeepsTheVideoInHdr() throws InterruptedException {
        ShadowDataSpaceSurfaceTexture.setDefaultDataSpace(0);
        PhotosphereView view = showVideo(MediaTags.TRANSFER_HLG);
        awaitHdr(view, HdrEglSurface.HLG);
        for (int i = 0; i < 20; i++) {
            view.lookAt(i, 0);
            idle();
            Thread.sleep(20);
        }
        assertEquals(HdrEglSurface.HLG, view.getHdrMode());
        assertTrue(view.getHdrStreams().isShowing());
    }

    /** The frames are converted with the matrix their dataspace picks. */
    @Test
    public void framesAreConvertedAsTheirDataspaceSays() {
        PhotosphereView view = showVideo(MediaTags.TRANSFER_HLG);
        awaitHdr(view, HdrEglSurface.HLG);
        // The first frame makes the video's surface; the next is drawn.
        await(() -> {
            ShadowDataSpaceSurfaceTexture.deliverFrames();
            view.lookAt(10, 0);
            return ShadowRecordingGles20.uniform("uYuvToRgb") != null;
        });
        float[] expected = HdrYuv.yuvToRgb(ITU_HLG);
        float[] matrix = new float[9];
        System.arraycopy(expected, 0, matrix, 0, 9);
        assertArrayEquals(matrix, ShadowRecordingGles20.uniform("uYuvToRgb"), 1e-6f);
        assertArrayEquals(new float[] {expected[9], expected[10], expected[11]},
                ShadowRecordingGles20.uniform("uYuvOffset"), 1e-6f);
        assertFalse("the video's surface reached its listener", mVideoSurfaces.isEmpty());
    }

    @Test
    public void aPqVideoIsDrawnIntoAPqSurface() {
        ShadowDataSpaceSurfaceTexture.setDefaultDataSpace(ITU_PQ);
        PhotosphereView view = showVideo(MediaTags.TRANSFER_PQ);
        awaitHdr(view, HdrEglSurface.PQ);
        ShadowConfiguredEgl14.WindowSurface window = awaitValue(() -> liveWindow(texture(view)));
        assertEquals(0x3340, (int) window.attributes.get(ShadowConfiguredEgl14.EGL_GL_COLORSPACE_KHR));
    }

    /** Tags that say HLG over frames that say PQ: the frames win, on the same surface. */
    @Test
    public void framesInAnotherTransferMoveTheSurfaceToIt() {
        ShadowDataSpaceSurfaceTexture.setDefaultDataSpace(ITU_PQ);
        PhotosphereView view = showVideo(MediaTags.TRANSFER_HLG);
        await(() -> {
            ShadowDataSpaceSurfaceTexture.deliverFrames();
            view.lookAt(10, 0);
            return view.getHdrMode() == HdrEglSurface.PQ && view.getHdrStreams().isShowing();
        });
        SurfaceTexture surface = texture(view);
        ShadowConfiguredEgl14.WindowSurface window = awaitValue(() -> {
            ShadowConfiguredEgl14.WindowSurface live = liveWindow(surface);
            Integer colorSpace = live == null ? null
                    : live.attributes.get(ShadowConfiguredEgl14.EGL_GL_COLORSPACE_KHR);
            return colorSpace != null && colorSpace == 0x3340 ? live : null;
        });
        assertNotNull(window);
        // The tags' HLG came first, over the same window.
        List<ShadowConfiguredEgl14.WindowSurface> made = ShadowConfiguredEgl14.getWindowSurfaces();
        assertEquals(0x3540, (int) made.get(0).attributes.get(
                ShadowConfiguredEgl14.EGL_GL_COLORSPACE_KHR));
        assertSame(surface, made.get(0).window);
        assertEquals(HdrEglSurface.PQ, view.getGlView().getHdrMode());
    }

    // ---------- Back to SDR ----------

    /** Frames that are not BT.2020 HLG or PQ - here BT.709 - go back to the TextureView. */
    @Test
    public void framesThatAreNotHdrGoBackToSdr() {
        ShadowDataSpaceSurfaceTexture.setDefaultDataSpace(BT709);
        PhotosphereView view = showVideo(MediaTags.TRANSFER_HLG);
        // Into HDR first, as the tags say, and out again at the first frame.
        await(() -> {
            ShadowDataSpaceSurfaceTexture.deliverFrames();
            view.lookAt(10, 0);
            return view.getHdrMode() == HdrEglSurface.NONE
                    && !ShadowConfiguredEgl14.getWindowSurfaces().isEmpty();
        });
        assertSdr(view);
    }

    /** As do frames whose dataspace says nothing, which the shader could not convert. */
    @Test
    public void framesThatDoNotSayGoBackToSdr() {
        ShadowDataSpaceSurfaceTexture.setDefaultDataSpace(0);
        PhotosphereView view = showVideo(MediaTags.TRANSFER_HLG);
        await(() -> {
            ShadowDataSpaceSurfaceTexture.deliverFrames();
            view.lookAt(10, 0);
            return view.getHdrMode() == HdrEglSurface.NONE
                    && !ShadowConfiguredEgl14.getWindowSurfaces().isEmpty();
        });
        assertSdr(view);
    }

    @Test
    public void aGpuWithoutYuvTargetDrawsInSdrAndIsNotAskedAgain() {
        ShadowRecordingGles20.setExtensions("GL_OES_EGL_image_external");
        PhotosphereView view = showVideo(MediaTags.TRANSFER_HLG);
        await(() -> view.getHdrMode() == HdrEglSurface.NONE
                && !ShadowConfiguredEgl14.getWindowSurfaces().isEmpty());
        assertSdr(view);

        // Another video in this process is not tried again.
        int windows = ShadowConfiguredEgl14.getWindowSurfaces().size();
        PhotosphereView second = showVideo(MediaTags.TRANSFER_HLG);
        settle();
        assertEquals(HdrEglSurface.NONE, second.getHdrMode());
        assertEquals(windows, ShadowConfiguredEgl14.getWindowSurfaces().size());
    }

    @Test
    public void anEglThatRefusesTheColourSpaceDrawsInSdr() {
        ShadowConfiguredEgl14.refuseWindowAttribute(ShadowConfiguredEgl14.EGL_GL_COLORSPACE_KHR,
                0x3540);
        PhotosphereView view = showVideo(MediaTags.TRANSFER_HLG);
        await(() -> view.getHdrMode() == HdrEglSurface.NONE && PhotosphereView.hasHdrFailed());
        assertSdr(view);
    }

    /** Turned or mirrored, the TextureView draws HDR as it draws anything, so HDR stays. */
    @Test
    public void aTurnedOrMirroredViewStaysInHdr() {
        PhotosphereView view = showVideo(MediaTags.TRANSFER_HLG);
        awaitHdr(view, HdrEglSurface.HLG);

        view.setRotation(20f);
        mParent.setScaleX(-1f);
        view.getViewTreeObserver().dispatchOnPreDraw();
        settle();
        assertEquals(HdrEglSurface.HLG, view.getHdrMode());
        assertTrue(view.getHdrStreams().isShowing());
    }

    /**
     * An HDR window blends a fade differently, so a faded view is drawn in SDR, as before HDR,
     * with the window in its own mode, and in HDR again once it is opaque.
     */
    @Test
    public void aFadedViewIsDrawnInSdrWhileItLasts() {
        PhotosphereView view = showVideo(MediaTags.TRANSFER_HLG);
        awaitHdr(view, HdrEglSurface.HLG);

        view.setAlpha(0.5f);
        view.getViewTreeObserver().dispatchOnPreDraw();
        assertSdr(view);

        view.setAlpha(1f);
        view.getViewTreeObserver().dispatchOnPreDraw();
        awaitHdr(view, HdrEglSurface.HLG);
    }

    /** In a translucent window HDR would lose a fade, so the sphere is drawn in SDR there. */
    @Test
    public void aTranslucentWindowIsDrawnInSdr() {
        mActivity.getWindow().setFormat(PixelFormat.TRANSLUCENT);
        PhotosphereView view = showVideo(MediaTags.TRANSFER_HLG);
        view.getViewTreeObserver().dispatchOnPreDraw();
        settle();
        assertSdr(view);
    }

    /**
     * The video keeps one surface as drawing moves from one GL context to the next: its
     * SurfaceTexture is detached from the old context and attached to the new one, so the decoder
     * is never handed a new surface, which it would have to be prepared again for.
     */
    @Test
    public void theVideoKeepsItsSurfaceFromOneContextToTheNext() {
        PhotosphereView view = showVideo(MediaTags.TRANSFER_HLG);
        awaitHdr(view, HdrEglSurface.HLG);
        await(() -> {
            ShadowDataSpaceSurfaceTexture.deliverFrames();
            view.lookAt(10, 0);
            return !mVideoSurfaces.isEmpty();
        });

        // Faded and back: drawn in SDR, then in HDR again, each through a context of its own.
        view.setAlpha(0.5f);
        view.getViewTreeObserver().dispatchOnPreDraw();
        assertSdr(view);
        view.setAlpha(1f);
        view.getViewTreeObserver().dispatchOnPreDraw();
        awaitHdr(view, HdrEglSurface.HLG);
        await(() -> {
            ShadowDataSpaceSurfaceTexture.deliverFrames();
            view.lookAt(20, 0);
            return ShadowDataSpaceSurfaceTexture.getAttaches() > 0;
        });

        assertEquals("handed one surface only", 1, mVideoSurfaces.size());
        assertTrue(ShadowDataSpaceSurfaceTexture.getDetaches() > 0);
    }

    @Test
    public void clearingTheVideoLetsTheWindowGo() {
        PhotosphereView view = showVideo(MediaTags.TRANSFER_HLG);
        awaitHdr(view, HdrEglSurface.HLG);
        view.clearVideo();
        assertSdr(view);
    }

    @Test
    public void aViewThatLeavesTheWindowLetsItGo() {
        PhotosphereView view = showVideo(MediaTags.TRANSFER_HLG);
        awaitHdr(view, HdrEglSurface.HLG);
        mParent.removeView(view);
        settle();
        assertEquals(HdrEglSurface.NONE, view.getHdrMode());
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, mActivity.getWindow().getColorMode());

        // And picks HDR up again on its return.
        mParent.addView(view, new FrameLayout.LayoutParams(VIEW_WIDTH, VIEW_HEIGHT));
        awaitHdr(view, HdrEglSurface.HLG);
    }

    // ---------- Never HDR ----------

    @Test
    public void anSdrVideoIsDrawnInSdr() {
        PhotosphereView view = showVideo(MediaTags.TRANSFER_SDR);
        settle();
        assertNeverHdr(view);
    }

    @Test
    public void norIsAnHdrVideoOnAnSdrDisplay() {
        Display display = mParent.getDisplay();
        shadowOf(display).setDisplayHdrCapabilities(display.getDisplayId(), 0f, 0f, 0f);
        PhotosphereView view = showVideo(MediaTags.TRANSFER_HLG);
        settle();
        assertNeverHdr(view);
    }

    @Test
    public void norWhereEglHasNoHdrColourSpace() {
        ShadowConfiguredEgl14.setExtensions("EGL_KHR_gl_colorspace");
        PhotosphereView view = showVideo(MediaTags.TRANSFER_HLG);
        settle();
        assertNeverHdr(view);
    }

    @Test
    public void norWhereEglHasNoTenBitConfig() {
        ShadowConfiguredEgl14.reset();
        ShadowConfiguredEgl14.setExtensions(HDR_EXTENSIONS);
        ShadowConfiguredEgl14.addConfig(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, 0x44, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT);
        PhotosphereView view = showVideo(MediaTags.TRANSFER_HLG);
        settle();
        assertNeverHdr(view);
    }

    /** A TextureView shows HDR from Android 14. */
    @Test
    @Config(sdk = 33)
    public void norBeforeAndroid14() {
        PhotosphereView view = showVideo(MediaTags.TRANSFER_HLG);
        settle();
        assertNeverHdr(view);
    }

    /** Frames name their dataspace from Android 13, which the shader needs. */
    @Test
    @Config(sdk = 32)
    public void norBeforeAndroid13() {
        PhotosphereView view = showVideo(MediaTags.TRANSFER_HLG);
        settle();
        assertNeverHdr(view);
    }

    // ---------- Helpers ----------

    private PhotosphereView showVideo(@MediaTags.Transfer int transfer) {
        PhotosphereView view = attach();
        show(view, transfer);
        return view;
    }

    private void show(PhotosphereView view, @MediaTags.Transfer int transfer) {
        view.showVideo(GPano.assumed(1024, 512), 0, 0, 1, 1, transfer, mVideoSurfaces::add);
        idle();
    }

    private PhotosphereView attach() {
        PhotosphereView view = new PhotosphereView(mActivity);
        mParent.addView(view, new FrameLayout.LayoutParams(VIEW_WIDTH, VIEW_HEIGHT));
        view.measure(exactly(VIEW_WIDTH), exactly(VIEW_HEIGHT));
        view.layout(0, 0, VIEW_WIDTH, VIEW_HEIGHT);
        idle();
        return view;
    }

    private static void awaitHdr(PhotosphereView view, @HdrEglSurface.ColorSpace int mode) {
        await(() -> view.getHdrMode() == mode && view.getHdrStreams().isShowing()
                && liveWindow(texture(view)) != null);
    }

    /** The TextureView's own texture, which HDR and SDR alike are drawn into. */
    private static SurfaceTexture texture(PhotosphereView view) {
        return view.getGlView().getSurfaceTexture();
    }

    private void assertSdr(PhotosphereView view) {
        settle();
        assertEquals(HdrEglSurface.NONE, view.getHdrMode());
        assertFalse(view.getHdrStreams().isShowing());
        assertEquals(View.VISIBLE, view.getGlView().getVisibility());
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, mActivity.getWindow().getColorMode());
    }

    private void assertNeverHdr(PhotosphereView view) {
        assertSdr(view);
        assertTrue("an HDR surface was made", ShadowConfiguredEgl14.getWindowSurfaces().isEmpty());
    }

    /** The live window surface over a window, or null. */
    private static ShadowConfiguredEgl14.WindowSurface liveWindow(Object window) {
        for (ShadowConfiguredEgl14.WindowSurface surface
                : ShadowConfiguredEgl14.getLiveWindowSurfaces()) {
            if (surface.window == window) {
                return surface;
            }
        }
        return null;
    }

    private void makeTheDisplayHdr() {
        Display display = mParent.getDisplay();
        shadowOf(display).setDisplayHdrCapabilities(display.getDisplayId(),
                1000f, 500f, 0.0005f, Display.HdrCapabilities.HDR_TYPE_HLG,
                Display.HdrCapabilities.HDR_TYPE_HDR10);
    }

    private interface Supplier<T> {
        T get();
    }

    /** Runs the main thread, while the GL thread works, until a condition holds. */
    private static void await(BooleanSupplier condition) {
        awaitValue(() -> condition.getAsBoolean() ? Boolean.TRUE : null);
    }

    /** Runs the main thread, while the GL thread works, until there is a value. */
    private static <T> T awaitValue(Supplier<T> value) {
        long deadline = System.currentTimeMillis() + 10_000;
        while (true) {
            idle();
            T found = value.get();
            if (found != null) {
                return found;
            }
            if (System.currentTimeMillis() > deadline) {
                fail("Timed out");
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
    }

    /** Lets the GL thread finish what it was given, and the HDR surface settle. */
    private static void settle() {
        for (int i = 0; i < 20; i++) {
            idle();
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static int exactly(int size) {
        return View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY);
    }
}
