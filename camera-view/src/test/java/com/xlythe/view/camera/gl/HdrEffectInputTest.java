package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.graphics.SurfaceTexture;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.NonNull;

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
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The render thread drawing an HLG camera stream: when it may, what it converts the frame into,
 * who it hands that to, and what reaches an SDR output.
 *
 * <p>Robolectric's EGL brings a context up and draws nothing; {@link ShadowRecordingGles20}
 * records what each frame was drawn with and stands in for the GPU's extensions, and
 * {@link ShadowFrameSurfaceTexture} delivers frames in a dataspace. Whether the colours come out
 * right is for a device.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = {
        ShadowFrameSurfaceTexture.class,
        ShadowRecordingGles20.class,
        ShadowRecordingEglExt.class})
public class HdrEffectInputTest {
    /** BT.2020, HLG, limited range: what a camera's HLG10 stream says. */
    private static final int HLG_DATASPACE = (6 << 16) | (8 << 22) | (2 << 27);
    /** sRGB-ish, what an 8-bit stream says. */
    private static final int SDR_DATASPACE = (1 << 16) | (2 << 22) | (1 << 27);
    /** A GPU that samples raw Y'CbCr. */
    private static final String YUV_TARGET = "GL_OES_EGL_image_external GL_EXT_YUV_target";

    private static final Size PORTRAIT = new Size(1080, 1920);

    /** Every thread a test started, so none outlives it. */
    private final List<FrameRenderThread> threads = new ArrayList<>();

    @Before
    public void setUp() {
        ShadowFrameSurfaceTexture.reset();
        ShadowRecordingGles20.reset();
        ShadowRecordingEglExt.reset();
    }

    @After
    public void tearDown() {
        for (FrameRenderThread thread : threads) {
            thread.stop();
        }
    }

    @Test
    public void anHlgStreamIsDrawnOnlyWhereItWasAllowed() {
        ShadowRecordingGles20.setExtensions(YUV_TARGET);
        FrameRenderThread thread = started(new HdrRenderer(), false);

        assertFalse(thread.isHdrInputAllowed());
        assertFalse("a caller's renderer gets the context it always has",
                thread.isHdrInputReady());
    }

    @Test
    public void allowedOnAGpuThatSamplesYuvItComesUpReady() {
        ShadowRecordingGles20.setExtensions(YUV_TARGET);
        FrameRenderThread thread = started(new HdrRenderer(), true);

        assertTrue(thread.isHdrInputReady());
    }

    @Test
    public void aGpuThatCannotSampleYuvStaysSdr() {
        ShadowRecordingGles20.setExtensions("GL_OES_EGL_image_external");
        FrameRenderThread thread = started(new HdrRenderer(), true);

        assertFalse(thread.isHdrInputReady());
    }

    /** A driver that will not draw into 10 bits is found out once, before the camera streams. */
    @Test
    public void aDriverThatWillNotDrawIn10BitsStaysSdr() {
        ShadowRecordingGles20.setExtensions(YUV_TARGET);
        ShadowRecordingGles20.setFramebufferStatus(GLES20.GL_FRAMEBUFFER_UNSUPPORTED);
        FrameRenderThread thread = started(new HdrRenderer(), true);

        assertFalse(thread.isHdrInputReady());
    }

    @Test
    @Config(sdk = 33)
    public void beforeAndroid14NothingChanges() {
        ShadowRecordingGles20.setExtensions(YUV_TARGET);
        FrameRenderThread thread = started(new HdrRenderer(), true);

        assertFalse(thread.isHdrInputReady());
    }

    /**
     * An HLG frame is converted into a 10-bit texture, handed to the renderer as a 2D texture in
     * HLG, drawn into a 10-bit canvas, and that is what the output is drawn from.
     */
    @Test
    public void anHlgFrameIsConvertedDrawnIn10BitsAndToneMappedOntoTheOutput() {
        ShadowRecordingGles20.setExtensions(YUV_TARGET);
        HdrRenderer renderer = new HdrRenderer();
        FrameRenderThread thread = started(renderer, true);
        thread.setInputBufferSize(PORTRAIT);
        thread.addOutput("preview", newSurface(), PORTRAIT, PORTRAIT,
                GlMath.ScaleType.FILL_CENTER, identity());
        ShadowFrameSurfaceTexture.setFrameDataSpace(HLG_DATASPACE);

        ShadowFrameSurfaceTexture.deliverFrame(thread.getInputSurfaceTexture());

        assertEquals(1, renderer.frames.size());
        FrameSeen seen = renderer.frames.get(0);
        assertEquals("handed a 2D texture", GLES20.GL_TEXTURE_2D, seen.target);
        assertEquals("in HLG", HdrEglSurface.HLG, seen.colorSpace);
        int tenBit = 0;
        for (ShadowRecordingGles20.TextureUpload upload : ShadowRecordingGles20.uploads()) {
            if (upload.internalFormat == GLES30.GL_RGB10_A2) {
                tenBit++;
            }
        }
        assertTrue("the converted frame and the canvas are both 10-bit: " + tenBit, tenBit >= 2);
        List<ShadowRecordingGles20.Draw> draws = ShadowRecordingGles20.draws();
        ShadowRecordingGles20.Draw last = draws.get(draws.size() - 1);
        assertEquals("the last draw is onto the output itself", 0, last.framebuffer);
        assertNotEquals("from the canvas, not the camera texture", seen.textureName,
                last.texture2d);
        assertEquals(0, last.externalTexture);
    }

    /** An SDR frame on the same thread goes the way it always has. */
    @Test
    public void anSdrFrameGoesTheWayItAlwaysHas() {
        ShadowRecordingGles20.setExtensions(YUV_TARGET);
        HdrRenderer renderer = new HdrRenderer();
        FrameRenderThread thread = started(renderer, true);
        thread.setInputBufferSize(PORTRAIT);
        thread.addOutput("preview", newSurface(), PORTRAIT, PORTRAIT,
                GlMath.ScaleType.FILL_CENTER, identity());
        ShadowFrameSurfaceTexture.setFrameDataSpace(SDR_DATASPACE);

        ShadowFrameSurfaceTexture.deliverFrame(thread.getInputSurfaceTexture());

        assertEquals(1, renderer.frames.size());
        assertEquals(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, renderer.frames.get(0).target);
        assertEquals(HdrEglSurface.NONE, renderer.frames.get(0).colorSpace);
    }

    /**
     * A caller's own renderer is never handed an HLG frame it would read as SDR: the camera frame
     * is shown alone, tone-mapped, until the backend has the camera stream SDR again.
     */
    @Test
    public void aCallersRendererIsNotHandedAnHlgFrame() {
        ShadowRecordingGles20.setExtensions(YUV_TARGET);
        CallersRenderer renderer = new CallersRenderer();
        FrameRenderThread thread = started(renderer, true);
        thread.setInputBufferSize(PORTRAIT);
        thread.addOutput("preview", newSurface(), PORTRAIT, PORTRAIT,
                GlMath.ScaleType.FILL_CENTER, identity());
        ShadowFrameSurfaceTexture.setFrameDataSpace(HLG_DATASPACE);

        ShadowFrameSurfaceTexture.deliverFrame(thread.getInputSurfaceTexture());

        assertEquals(0, renderer.frames);
        List<ShadowRecordingGles20.Draw> draws = ShadowRecordingGles20.draws();
        assertEquals("still drawn onto the output", 0, draws.get(draws.size() - 1).framebuffer);
    }

    /**
     * A still the camera wrote in HLG, as a camera may beside an HLG preview, is converted,
     * handed to the renderer in HLG, and tone-mapped onto the still's surface.
     */
    @Test
    public void anHlgStillIsConvertedAndToneMapped() {
        ShadowRecordingGles20.setExtensions(YUV_TARGET);
        HdrRenderer renderer = new HdrRenderer();
        FrameRenderThread thread = started(renderer, true);
        thread.createStillInput(new Size(4000, 3000));
        SurfaceTexture still = stillTexture(thread);
        AtomicInteger drawn = new AtomicInteger();
        ShadowFrameSurfaceTexture.setFrameDataSpace(HLG_DATASPACE);

        assertTrue(thread.drawStillInto(newSurface(), new Size(3000, 4000),
                GlMath.ScaleType.FILL_CENTER, identity(), drawn::incrementAndGet));
        ShadowFrameSurfaceTexture.deliverFrame(still);

        assertEquals(1, drawn.get());
        assertEquals(1, renderer.frames.size());
        FrameSeen seen = renderer.frames.get(0);
        assertEquals(GLES20.GL_TEXTURE_2D, seen.target);
        assertEquals(HdrEglSurface.HLG, seen.colorSpace);
        List<ShadowRecordingGles20.Draw> draws = ShadowRecordingGles20.draws();
        ShadowRecordingGles20.Draw last = draws.get(draws.size() - 1);
        assertEquals("tone-mapped onto the still's own surface", 0, last.framebuffer);
        assertNotEquals(seen.textureName, last.texture2d);
    }

    /** An SDR still on the same thread is drawn as it always has been. */
    @Test
    public void anSdrStillIsDrawnAsItAlwaysHasBeen() {
        ShadowRecordingGles20.setExtensions(YUV_TARGET);
        HdrRenderer renderer = new HdrRenderer();
        FrameRenderThread thread = started(renderer, true);
        thread.createStillInput(new Size(4000, 3000));
        SurfaceTexture still = stillTexture(thread);
        ShadowFrameSurfaceTexture.setFrameDataSpace(SDR_DATASPACE);

        assertTrue(thread.drawStillInto(newSurface(), new Size(3000, 4000),
                GlMath.ScaleType.FILL_CENTER, identity(), () -> { }));
        ShadowFrameSurfaceTexture.deliverFrame(still);

        assertEquals(1, renderer.frames.size());
        assertEquals(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, renderer.frames.get(0).target);
    }

    /** Stopping gives back the HDR input's programs as well as the rest. */
    @Test
    public void stoppingGivesBackTheHdrPrograms() {
        ShadowRecordingGles20.setExtensions(YUV_TARGET);
        FrameRenderThread thread = started(new HdrRenderer(), true);
        int before = ShadowRecordingGles20.deletedProgramCount();

        thread.stop();

        assertFalse(thread.isHdrInputReady());
        // The camera's and the canvas's programs, and the HDR input's three.
        assertTrue(ShadowRecordingGles20.deletedProgramCount() - before >= 5);
    }

    @Test
    public void allowingHdrOnceRunningIsRefused() {
        FrameRenderThread thread = started(new HdrRenderer(), false);
        try {
            thread.setHdrInputAllowed(true);
            throw new AssertionError("the context is already made");
        } catch (IllegalStateException expected) {
            // As it should be.
        }
    }

    private FrameRenderThread started(FrameRenderer renderer, boolean hdrAllowed) {
        FrameRenderThread thread = new FrameRenderThread("HdrEffectInputTest");
        thread.setFrameRenderer(renderer);
        thread.setHdrInputAllowed(hdrAllowed);
        threads.add(thread);
        assertTrue(thread.start());
        return thread;
    }

    /** The still input, which is the texture listening that is not the preview's. */
    private static SurfaceTexture stillTexture(@NonNull FrameRenderThread thread) {
        SurfaceTexture still = null;
        for (SurfaceTexture texture : ShadowFrameSurfaceTexture.listeningTextures()) {
            if (texture != thread.getInputSurfaceTexture()) {
                still = texture;
            }
        }
        assertNotNull("expected a still input to be listening for its frame", still);
        return still;
    }

    private static Surface newSurface() {
        return new Surface(new SurfaceTexture(0));
    }

    private static FrameRenderThread.TextureTransform identity() {
        return (surfaceTextureMatrix, into) ->
                System.arraycopy(GlMath.identity(), 0, into, 0, into.length);
    }

    /** What a renderer was handed for one frame. */
    private static final class FrameSeen {
        /** The texture's target. */
        final int target;
        /** The frame's colour space. */
        final int colorSpace;
        /** The texture. */
        final int textureName;

        FrameSeen(@NonNull GlFrame frame) {
            target = frame.getTextureTarget();
            colorSpace = frame.getColorSpace();
            textureName = frame.getTextureName();
        }
    }

    /** A library renderer, which draws HLG as well as SDR, and declines every frame. */
    private static final class HdrRenderer implements HdrFrameRenderer {
        /** Every frame handed over, on the render thread. */
        final List<FrameSeen> frames = new ArrayList<>();

        @Override
        public boolean onDrawFrame(@NonNull GlFrame frame) {
            frames.add(new FrameSeen(frame));
            return false;
        }
    }

    /** A caller's renderer, which knows only SDR. */
    private static final class CallersRenderer implements FrameRenderer {
        /** How many frames it was handed. */
        volatile int frames;

        @Override
        public boolean onDrawFrame(@NonNull GlFrame frame) {
            frames++;
            return false;
        }
    }
}
