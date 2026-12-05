package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLExt;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.shadow.ShadowConfiguredEgl14;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowRecordingEglExt;
import com.xlythe.view.camera.shadow.ShadowRecordingGles20;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;

/**
 * An HLG window as an output of the render thread: made where EGL offers one, shown the HLG frames
 * as they are drawn rather than tone-mapped, and never shown an SDR frame.
 *
 * <p>{@link ShadowConfiguredEgl14} stands in for an EGL with an 8-bit recordable config, a 10-bit
 * one and the HLG colour space, and records each window surface's config and attributes.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = {
        ShadowConfiguredEgl14.class,
        ShadowFrameSurfaceTexture.class,
        ShadowRecordingGles20.class,
        ShadowRecordingEglExt.class})
public class HlgOutputTest {
    /** BT.2020, HLG, limited range: what a camera's HLG10 stream says. */
    private static final int HLG_DATASPACE = (6 << 16) | (8 << 22) | (2 << 27);
    /** sRGB-ish, what an 8-bit stream says. */
    private static final int SDR_DATASPACE = (1 << 16) | (2 << 22) | (1 << 27);
    /** What an EGL with the HLG colour space says. */
    private static final String HLG_EXTENSIONS =
            "EGL_KHR_gl_colorspace EGL_EXT_gl_colorspace_bt2020_hlg";
    /** A GPU that samples raw Y'CbCr. */
    private static final String YUV_TARGET = "GL_OES_EGL_image_external GL_EXT_YUV_target";
    /** OpenGL ES 2.0 and 3.0. */
    private static final int ES2_AND_3 = 0x4 | 0x40;
    /** Windows and pbuffers. */
    private static final int WINDOW_AND_PBUFFER = EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT;
    /** EGL_GL_COLORSPACE_BT2020_HLG_EXT. */
    private static final int HLG_COLOR_SPACE = 0x3540;

    private static final Size PORTRAIT = new Size(1080, 1920);

    /** Every thread a test started, so none outlives it. */
    private final List<FrameRenderThread> threads = new ArrayList<>();

    @Before
    public void setUp() {
        ShadowConfiguredEgl14.reset();
        ShadowFrameSurfaceTexture.reset();
        ShadowRecordingGles20.reset();
        ShadowRecordingEglExt.reset();
        HdrEglSurface.resetCapabilities();
        ShadowRecordingGles20.setExtensions(YUV_TARGET);
        ShadowConfiguredEgl14.addConfig(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, ES2_AND_3, EGL14.EGL_SURFACE_TYPE, WINDOW_AND_PBUFFER,
                EGLExt.EGL_RECORDABLE_ANDROID, 1);
    }

    @After
    public void tearDown() {
        for (FrameRenderThread thread : threads) {
            thread.stop();
        }
        HdrEglSurface.resetCapabilities();
    }

    @Test
    public void whereEglMakesHlgWindowsTheThreadCanDrawThem() {
        givenHlgWindows();
        FrameRenderThread thread = started(true);

        assertTrue(thread.isHdrInputReady());
        assertTrue(thread.canDrawHlgOutput());
    }

    @Test
    public void withoutATenBitConfigItCannot() {
        ShadowConfiguredEgl14.setExtensions(HLG_EXTENSIONS);
        FrameRenderThread thread = started(true);

        assertTrue("HLG is still drawn, for SDR outputs", thread.isHdrInputReady());
        assertFalse(thread.canDrawHlgOutput());
    }

    @Test
    public void withoutTheHlgColourSpaceItCannot() {
        givenHlgWindows();
        ShadowConfiguredEgl14.setExtensions("EGL_KHR_gl_colorspace");
        FrameRenderThread thread = started(true);

        assertFalse(thread.canDrawHlgOutput());
    }

    @Test
    public void aThreadNotAllowedHdrCannot() {
        givenHlgWindows();
        FrameRenderThread thread = started(false);

        assertFalse(thread.canDrawHlgOutput());
    }

    /**
     * An HLG window is a 10-bit window in BT.2020 HLG, shown the 10-bit canvas the renderer drew
     * in, as it is; an SDR output beside it is shown the same canvas tone-mapped.
     */
    @Test
    public void anHlgWindowIsShownTheCanvasAsItIs() {
        givenHlgWindows();
        FrameRenderThread thread = started(true);
        thread.setInputBufferSize(PORTRAIT);
        Surface window = new Surface(new SurfaceTexture(0));
        Surface sdr = new Surface(new SurfaceTexture(0));
        thread.addOutput("preview", window, PORTRAIT, PORTRAIT,
                GlMath.ScaleType.FILL_CENTER, identity(), HdrEglSurface.HLG);
        thread.addOutput("stream", sdr, PORTRAIT, PORTRAIT,
                GlMath.ScaleType.FILL_CENTER, identity());
        ShadowFrameSurfaceTexture.setFrameDataSpace(HLG_DATASPACE);

        ShadowFrameSurfaceTexture.deliverFrame(thread.getInputSurfaceTexture());

        ShadowConfiguredEgl14.WindowSurface hlg = surfaceOver(window);
        assertEquals(10, (int) hlg.config.get(EGL14.EGL_RED_SIZE));
        assertEquals(HLG_COLOR_SPACE, (int) hlg.attributes.get(
                ShadowConfiguredEgl14.EGL_GL_COLORSPACE_KHR));
        ShadowConfiguredEgl14.WindowSurface eightBit = surfaceOver(sdr);
        assertEquals(8, (int) eightBit.config.get(EGL14.EGL_RED_SIZE));
        assertNull(eightBit.attributes.get(ShadowConfiguredEgl14.EGL_GL_COLORSPACE_KHR));
        List<ShadowRecordingGles20.Draw> shown = drawsOntoSurfaces();
        assertEquals("one draw onto each output", 2, shown.size());
        assertNotEquals("the HLG window is shown the canvas as it is, the other tone-mapped",
                shown.get(0).program, shown.get(1).program);
    }

    /** An SDR frame, one still queued from before the camera streamed HLG, is not shown. */
    @Test
    public void anHlgWindowIsNotShownAnSdrFrame() {
        givenHlgWindows();
        FrameRenderThread thread = started(true);
        thread.setInputBufferSize(PORTRAIT);
        thread.addOutput("preview", new Surface(new SurfaceTexture(0)), PORTRAIT, PORTRAIT,
                GlMath.ScaleType.FILL_CENTER, identity(), HdrEglSurface.HLG);
        ShadowFrameSurfaceTexture.setFrameDataSpace(SDR_DATASPACE);

        ShadowFrameSurfaceTexture.deliverFrame(thread.getInputSurfaceTexture());

        assertTrue(drawsOntoSurfaces().isEmpty());
    }

    /** A window EGL will not make in HLG is made in 8 bits and tone-mapped, like any other. */
    @Test
    public void aRefusedHlgWindowIsToneMapped() {
        givenHlgWindows();
        ShadowConfiguredEgl14.refuseWindowAttribute(ShadowConfiguredEgl14.EGL_GL_COLORSPACE_KHR,
                HLG_COLOR_SPACE);
        FrameRenderThread thread = started(true);
        thread.setInputBufferSize(PORTRAIT);
        Surface window = new Surface(new SurfaceTexture(0));
        thread.addOutput("preview", window, PORTRAIT, PORTRAIT,
                GlMath.ScaleType.FILL_CENTER, identity(), HdrEglSurface.HLG);
        ShadowFrameSurfaceTexture.setFrameDataSpace(HLG_DATASPACE);

        ShadowFrameSurfaceTexture.deliverFrame(thread.getInputSurfaceTexture());

        assertEquals(8, (int) surfaceOver(window).config.get(EGL14.EGL_RED_SIZE));
        assertEquals(1, drawsOntoSurfaces().size());
    }

    /** Asked of a thread that cannot draw HLG windows, an HLG output is an SDR one. */
    @Test
    public void anHlgOutputWithoutHlgWindowsIsSdr() {
        ShadowConfiguredEgl14.setExtensions(HLG_EXTENSIONS);
        FrameRenderThread thread = started(true);
        thread.setInputBufferSize(PORTRAIT);
        Surface window = new Surface(new SurfaceTexture(0));
        thread.addOutput("preview", window, PORTRAIT, PORTRAIT,
                GlMath.ScaleType.FILL_CENTER, identity(), HdrEglSurface.HLG);
        ShadowFrameSurfaceTexture.setFrameDataSpace(HLG_DATASPACE);

        ShadowFrameSurfaceTexture.deliverFrame(thread.getInputSurfaceTexture());

        assertEquals(8, (int) surfaceOver(window).config.get(EGL14.EGL_RED_SIZE));
    }

    /**
     * An encoder writing HLG is a 10-bit HLG window too, drawn the canvas as it is, and given
     * each frame's time on the encoder's clock.
     */
    @Test
    public void anHlgEncoderIsDrawnTheCanvasAsItIs() {
        givenHlgWindows();
        FrameRenderThread thread = started(true);
        thread.setInputBufferSize(PORTRAIT);
        Surface encoder = new Surface(new SurfaceTexture(0));
        thread.addEncoderOutput("recording", encoder, PORTRAIT, identity(), 90, false,
                HdrEglSurface.HLG);
        ShadowFrameSurfaceTexture.setFrameDataSpace(HLG_DATASPACE);

        ShadowFrameSurfaceTexture.deliverFrame(thread.getInputSurfaceTexture());

        ShadowConfiguredEgl14.WindowSurface hlg = surfaceOver(encoder);
        assertEquals(10, (int) hlg.config.get(EGL14.EGL_RED_SIZE));
        assertEquals(HLG_COLOR_SPACE, (int) hlg.attributes.get(
                ShadowConfiguredEgl14.EGL_GL_COLORSPACE_KHR));
        assertEquals(1, drawsOntoSurfaces().size());
        assertEquals(1, ShadowRecordingEglExt.presentationTimes().size());
    }

    @Test(expected = IllegalArgumentException.class)
    public void anEncoderIsSdrOrHlg() {
        FrameRenderThread thread = started(false);
        thread.addEncoderOutput("recording", new Surface(new SurfaceTexture(0)), PORTRAIT,
                identity(), 0, false, HdrEglSurface.PQ);
    }

    @Test(expected = IllegalArgumentException.class)
    public void anOutputIsSdrOrHlg() {
        FrameRenderThread thread = started(false);
        thread.addOutput("preview", new Surface(new SurfaceTexture(0)), PORTRAIT, PORTRAIT,
                GlMath.ScaleType.FILL_CENTER, identity(), HdrEglSurface.PQ);
    }

    /** EGL with the HLG colour space and a 10-bit config for OpenGL ES 3.0 windows. */
    private static void givenHlgWindows() {
        ShadowConfiguredEgl14.setExtensions(HLG_EXTENSIONS);
        ShadowConfiguredEgl14.addConfig(EGL14.EGL_RED_SIZE, 10, EGL14.EGL_GREEN_SIZE, 10,
                EGL14.EGL_BLUE_SIZE, 10, EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_RENDERABLE_TYPE, ES2_AND_3, EGL14.EGL_SURFACE_TYPE, WINDOW_AND_PBUFFER);
    }

    private FrameRenderThread started(boolean hdrAllowed) {
        FrameRenderThread thread = new FrameRenderThread("HlgOutputTest");
        thread.setFrameRenderer(new HdrRenderer());
        thread.setHdrInputAllowed(hdrAllowed);
        threads.add(thread);
        assertTrue(thread.start());
        return thread;
    }

    /** The window surface made over a window. */
    @NonNull
    private static ShadowConfiguredEgl14.WindowSurface surfaceOver(@NonNull Object window) {
        ShadowConfiguredEgl14.WindowSurface found = null;
        for (ShadowConfiguredEgl14.WindowSurface surface
                : ShadowConfiguredEgl14.getWindowSurfaces()) {
            if (surface.window == window) {
                found = surface;
            }
        }
        if (found == null) {
            throw new AssertionError("no window surface was made over " + window);
        }
        return found;
    }

    /** The draws onto a window surface rather than into a framebuffer of the thread's own. */
    @NonNull
    private static List<ShadowRecordingGles20.Draw> drawsOntoSurfaces() {
        List<ShadowRecordingGles20.Draw> onto = new ArrayList<>();
        for (ShadowRecordingGles20.Draw draw : ShadowRecordingGles20.draws()) {
            if (draw.framebuffer == 0) {
                onto.add(draw);
            }
        }
        return onto;
    }

    private static FrameRenderThread.TextureTransform identity() {
        return (surfaceTextureMatrix, into) ->
                System.arraycopy(GlMath.identity(), 0, into, 0, into.length);
    }

    /** A library renderer, which draws HLG as well as SDR, and declines every frame. */
    private static final class HdrRenderer implements HdrFrameRenderer {
        @Override
        public boolean onDrawFrame(@NonNull GlFrame frame) {
            return false;
        }
    }
}
