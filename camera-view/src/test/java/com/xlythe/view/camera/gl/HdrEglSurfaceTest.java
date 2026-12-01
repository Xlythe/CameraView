package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;

import com.xlythe.view.camera.MediaTags;
import com.xlythe.view.camera.shadow.ShadowConfiguredEgl14;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.List;
import java.util.Map;

/**
 * The 10-bit BT.2020 HLG and PQ window surface: when EGL offers one, which config and attributes
 * it is made with, moving between HLG and PQ, and the ways making one fails.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = ShadowConfiguredEgl14.class)
public class HdrEglSurfaceTest {
    /** What an EGL with both HDR colour spaces says. */
    private static final String HDR_EXTENSIONS = "EGL_KHR_gl_colorspace EGL_KHR_image "
            + "EGL_EXT_gl_colorspace_bt2020_hlg EGL_EXT_gl_colorspace_bt2020_pq";
    /** OpenGL ES 2.0 and 3.0. */
    private static final int ES2_AND_3 = 0x4 | 0x40;
    /** Windows and pbuffers. */
    private static final int WINDOW_AND_PBUFFER = EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT;

    private SurfaceTexture mWindow;

    @Before
    public void setUp() {
        ShadowConfiguredEgl14.reset();
        HdrEglSurface.resetCapabilities();
        mWindow = new SurfaceTexture(0);
    }

    @After
    public void tearDown() {
        HdrEglSurface.resetCapabilities();
        mWindow.release();
    }

    // ---------- When EGL offers one ----------

    @Test
    public void aWindowNeedsItsColourSpacesExtensionAndATenBitConfig() {
        assertTrue(HdrEglSurface.isSupported(HDR_EXTENSIONS, true, HdrEglSurface.HLG));
        assertTrue(HdrEglSurface.isSupported(HDR_EXTENSIONS, true, HdrEglSurface.PQ));
        assertFalse("no 10-bit config",
                HdrEglSurface.isSupported(HDR_EXTENSIONS, false, HdrEglSurface.HLG));
        assertFalse("SDR is not an HDR colour space",
                HdrEglSurface.isSupported(HDR_EXTENSIONS, true, HdrEglSurface.NONE));
        assertFalse("EGL could not be asked",
                HdrEglSurface.isSupported(null, true, HdrEglSurface.HLG));
    }

    @Test
    public void eachColourSpaceHasItsOwnExtension() {
        String pqOnly = "EGL_KHR_gl_colorspace EGL_EXT_gl_colorspace_bt2020_pq";
        assertFalse(HdrEglSurface.isSupported(pqOnly, true, HdrEglSurface.HLG));
        assertTrue(HdrEglSurface.isSupported(pqOnly, true, HdrEglSurface.PQ));
    }

    @Test
    public void andNeitherWorksWithoutColourSpacesForWindowsAtAll() {
        assertFalse(HdrEglSurface.isSupported("EGL_EXT_gl_colorspace_bt2020_hlg "
                + "EGL_EXT_gl_colorspace_bt2020_pq", true, HdrEglSurface.HLG));
    }

    @Test
    public void extensionsAreMatchedAsWholeNames() {
        assertTrue(HdrEglSurface.hasExtension("  A\tB  C ", "B"));
        assertFalse(HdrEglSurface.hasExtension("EGL_EXT_gl_colorspace_bt2020_hlg_x",
                "EGL_EXT_gl_colorspace_bt2020_hlg"));
        assertFalse(HdrEglSurface.hasExtension("XEGL_KHR_gl_colorspace",
                "EGL_KHR_gl_colorspace"));
        assertFalse(HdrEglSurface.hasExtension(null, "EGL_KHR_gl_colorspace"));
    }

    @Test
    public void eglIsAskedOnceForItsExtensionsAndConfigs() {
        ShadowConfiguredEgl14.setExtensions(HDR_EXTENSIONS);
        addEightBitConfig();
        addTenBitConfig();
        assertTrue(HdrEglSurface.isSupported(HdrEglSurface.HLG));
        assertTrue(HdrEglSurface.isSupported(HdrEglSurface.PQ));

        // Asked once: what EGL says afterwards is not asked again.
        ShadowConfiguredEgl14.setExtensions(null);
        assertTrue(HdrEglSurface.isSupported(HdrEglSurface.HLG));
    }

    /** EGL lists a larger config first; a 16-bit float one is not the 10-bit one asked for. */
    @Test
    public void aFloatConfigIsNotTakenForATenBitOne() {
        ShadowConfiguredEgl14.setExtensions(HDR_EXTENSIONS);
        addEightBitConfig();
        ShadowConfiguredEgl14.addConfig(EGL14.EGL_RED_SIZE, 16, EGL14.EGL_GREEN_SIZE, 16,
                EGL14.EGL_BLUE_SIZE, 16, EGL14.EGL_ALPHA_SIZE, 16,
                EGL14.EGL_RENDERABLE_TYPE, ES2_AND_3, EGL14.EGL_SURFACE_TYPE, WINDOW_AND_PBUFFER);
        assertFalse(HdrEglSurface.isSupported(HdrEglSurface.HLG));

        HdrEglSurface.resetCapabilities();
        addTenBitConfig();
        assertTrue(HdrEglSurface.isSupported(HdrEglSurface.HLG));
    }

    /** OpenGL ES 3.0 is needed to sample raw Y'CbCr; a 10-bit config for 2.0 alone will not do. */
    @Test
    public void aTenBitConfigForOpenGlEs2AloneWillNotDo() {
        ShadowConfiguredEgl14.setExtensions(HDR_EXTENSIONS);
        ShadowConfiguredEgl14.addConfig(EGL14.EGL_RED_SIZE, 10, EGL14.EGL_GREEN_SIZE, 10,
                EGL14.EGL_BLUE_SIZE, 10, EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_RENDERABLE_TYPE, 0x4, EGL14.EGL_SURFACE_TYPE, WINDOW_AND_PBUFFER);
        assertFalse(HdrEglSurface.isSupported(HdrEglSurface.HLG));
    }

    @Test
    public void testsCanSayWhatEglOffers() {
        HdrEglSurface.setCapabilities(HDR_EXTENSIONS, true);
        assertTrue(HdrEglSurface.isSupported(HdrEglSurface.PQ));
        HdrEglSurface.setCapabilities(HDR_EXTENSIONS, false);
        assertFalse(HdrEglSurface.isSupported(HdrEglSurface.PQ));
    }

    // ---------- What it is made with ----------

    @Test
    public void transfersNameTheirColourSpaces() {
        assertEquals(HdrEglSurface.HLG, HdrEglSurface.forTransfer(MediaTags.TRANSFER_HLG));
        assertEquals(HdrEglSurface.PQ, HdrEglSurface.forTransfer(MediaTags.TRANSFER_PQ));
        assertEquals(HdrEglSurface.NONE, HdrEglSurface.forTransfer(MediaTags.TRANSFER_SDR));
        assertEquals(HdrEglSurface.NONE, HdrEglSurface.forTransfer(MediaTags.TRANSFER_UNKNOWN));
    }

    @Test
    public void windowsNameTheirColourSpaceToEgl() {
        assertArrayEquals(new int[] {0x309D, 0x3540, EGL14.EGL_NONE},
                HdrEglSurface.windowAttributes(HdrEglSurface.HLG));
        assertArrayEquals(new int[] {0x309D, 0x3340, EGL14.EGL_NONE},
                HdrEglSurface.windowAttributes(HdrEglSurface.PQ));
    }

    @Test
    public void onlyRgba1010102IsTenBit() {
        assertTrue(HdrEglSurface.isTenBit(10, 10, 10, 2));
        assertFalse(HdrEglSurface.isTenBit(8, 8, 8, 8));
        assertFalse(HdrEglSurface.isTenBit(10, 10, 10, 0));
        assertFalse(HdrEglSurface.isTenBit(16, 16, 16, 16));
    }

    @Test
    public void anHlgSurfaceIsTenBitAndSaysHlg() {
        addEightBitConfig();
        addTenBitConfig();
        HdrEglSurface surface = new HdrEglSurface(mWindow, HdrEglSurface.HLG);
        try {
            List<ShadowConfiguredEgl14.WindowSurface> made =
                    ShadowConfiguredEgl14.getWindowSurfaces();
            assertEquals(1, made.size());
            assertSame(mWindow, made.get(0).window);
            assertEquals(10, (int) made.get(0).config.get(EGL14.EGL_RED_SIZE));
            assertEquals(2, (int) made.get(0).config.get(EGL14.EGL_ALPHA_SIZE));
            assertEquals(0x3540, (int) made.get(0).attributes.get(0x309D));
            assertEquals(HdrEglSurface.HLG, surface.getColorSpace());
            assertSame(mWindow, surface.getWindow());
            assertEquals(1080, surface.getWidth());
            assertEquals(1920, surface.getHeight());
            assertTrue(surface.swapBuffers());
        } finally {
            surface.release();
        }
        assertTrue(ShadowConfiguredEgl14.getLiveWindowSurfaces().isEmpty());
    }

    /** HLG to PQ is a new surface over the same window, in the same context. */
    @Test
    public void movingToPqMakesANewSurfaceOverTheSameWindow() {
        addTenBitConfig();
        HdrEglSurface surface = new HdrEglSurface(mWindow, HdrEglSurface.HLG);
        try {
            surface.setColorSpace(HdrEglSurface.PQ);
            List<ShadowConfiguredEgl14.WindowSurface> made =
                    ShadowConfiguredEgl14.getWindowSurfaces();
            assertEquals(2, made.size());
            assertTrue("the HLG surface is let go", made.get(0).destroyed);
            Map<Integer, Integer> pq = made.get(1).attributes;
            assertEquals(0x3340, (int) pq.get(0x309D));
            assertSame(mWindow, made.get(1).window);
            assertEquals(HdrEglSurface.PQ, surface.getColorSpace());

            // The same colour space again changes nothing.
            surface.setColorSpace(HdrEglSurface.PQ);
            assertEquals(2, ShadowConfiguredEgl14.getWindowSurfaces().size());
        } finally {
            surface.release();
        }
    }

    // ---------- Failing ----------

    @Test
    public void noTenBitConfigMeansNoSurface() {
        addEightBitConfig();
        try {
            new HdrEglSurface(mWindow, HdrEglSurface.HLG);
            fail("made an HDR surface without a 10-bit config");
        } catch (IllegalStateException expected) {
            assertTrue(ShadowConfiguredEgl14.getWindowSurfaces().isEmpty());
        }
    }

    @Test
    public void aColourSpaceEglRefusesMeansNoSurface() {
        addTenBitConfig();
        ShadowConfiguredEgl14.refuseWindowAttribute(0x309D, 0x3540);
        try {
            new HdrEglSurface(mWindow, HdrEglSurface.HLG);
            fail("made a surface EGL refused");
        } catch (IllegalStateException expected) {
            // And PQ, which it does not refuse, still works.
            new HdrEglSurface(mWindow, HdrEglSurface.PQ).release();
        }
    }

    @Test
    public void anHdrSurfaceNeedsAnHdrColourSpace() {
        addTenBitConfig();
        HdrEglSurface surface = new HdrEglSurface(mWindow, HdrEglSurface.HLG);
        try {
            surface.setColorSpace(HdrEglSurface.NONE);
            fail("an HDR surface took SDR");
        } catch (IllegalStateException expected) {
            // As it should.
        } finally {
            surface.release();
        }
    }

    private static void addEightBitConfig() {
        ShadowConfiguredEgl14.addConfig(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, ES2_AND_3, EGL14.EGL_SURFACE_TYPE, WINDOW_AND_PBUFFER);
    }

    static void addTenBitConfig() {
        ShadowConfiguredEgl14.addConfig(EGL14.EGL_RED_SIZE, 10, EGL14.EGL_GREEN_SIZE, 10,
                EGL14.EGL_BLUE_SIZE, 10, EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_RENDERABLE_TYPE, ES2_AND_3, EGL14.EGL_SURFACE_TYPE, WINDOW_AND_PBUFFER);
    }
}
