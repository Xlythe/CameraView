package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.opengl.GLES20;

import com.xlythe.view.camera.shadow.ShadowRecordingGles20;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.List;

/**
 * What a look filter hands the GPU: the baked grade as a texture, uploaded once, and the
 * vignette and grain as uniforms in the output's pixels.
 *
 * <p>The colours the table holds are asserted in {@link LookTest}; this is the part between a
 * caller setting a look and the shader receiving it. The shader itself only runs on a device.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = {ShadowRecordingGles20.class})
public class LookFilterTest {
    private static final float TOLERANCE = 1e-6f;

    /** The external texture the camera frame is in, for a frame built by hand. */
    private static final int CAMERA_TEXTURE = 900;

    private GlFrame frame;

    @Before
    public void setUp() {
        ShadowRecordingGles20.reset();
        frame = new GlFrame(new OesTextureProgram());
        frame.set(CAMERA_TEXTURE, GlMath.identity(), GlMath.identity(), null,
                640, 480, 2_345_000_000L,
                new int[] {0, 0, 640, 480});
    }

    /** With no look the camera frame goes through as it is. */
    @Test
    public void withNoLookTheFrameGoesThroughUnchanged() {
        LookFilter filter = new LookFilter();
        filter.onRendererStarted();

        assertFalse(filter.onDrawFrame(frame));
        assertNull(filter.getLook());
        assertTrue(ShadowRecordingGles20.draws().isEmpty());
    }

    /**
     * A look with halation draws the frame's highlight map first, into a framebuffer an eighth
     * of the output's size, then the frame through the look into the output it found.
     */
    @Test
    public void halationDrawsTheHighlightMapFirst() {
        Look look = new Look.Builder().setHalation(0.6f, 0.05f).build();
        LookFilter filter = new LookFilter(look);
        filter.onRendererStarted();

        assertTrue(filter.onDrawFrame(frame));
        assertTrue(filter.onDrawFrame(frame));

        List<ShadowRecordingGles20.Draw> draws = ShadowRecordingGles20.draws();
        assertEquals("two passes a frame", 4, draws.size());
        ShadowRecordingGles20.Draw map = draws.get(0);
        assertNotEquals("the map has a framebuffer of its own", 0, map.framebuffer);
        assertArrayEquals(new int[] {0, 0, 80, 60}, map.viewport);
        assertEquals(CAMERA_TEXTURE, map.externalTexture);
        ShadowRecordingGles20.Draw looked = draws.get(1);
        assertEquals("then the output it found", 0, looked.framebuffer);
        assertArrayEquals(new int[] {0, 0, 640, 480}, looked.viewport);
        assertEquals("the map is made once", 1, ShadowRecordingGles20.framebuffersCreated());
        // 5% of the shorter side, 24 pixels: a share of each side.
        assertArrayEquals(new float[] {0.6f, 24f / 640, 24f / 480, 0f},
                ShadowRecordingGles20.uniform("uLookHalation"), TOLERANCE);
    }

    /** A look with none draws in one pass, and builds no map. */
    @Test
    public void withoutHalationThereIsOnePass() {
        LookFilter filter = new LookFilter(
                new Look.Builder().setColorMatrix(ColorMatrix.sepia()).build());
        filter.onRendererStarted();

        assertTrue(filter.onDrawFrame(frame));

        assertEquals(1, ShadowRecordingGles20.draws().size());
        assertEquals(0, ShadowRecordingGles20.framebuffersCreated());
        assertEquals(0f, ShadowRecordingGles20.uniform("uLookHalation")[0], 0f);
    }

    /** Where a framebuffer can't be drawn into, the look still draws, without its halation. */
    @Test
    public void aMapThatCannotBeDrawnLeavesTheLookWithoutHalation() {
        ShadowRecordingGles20.setFramebufferStatus(GLES20.GL_FRAMEBUFFER_UNSUPPORTED);
        LookFilter filter = new LookFilter(new Look.Builder().setHalation(1f, 0.02f).build());
        filter.onRendererStarted();

        assertTrue(filter.onDrawFrame(frame));

        assertEquals(1, ShadowRecordingGles20.draws().size());
        assertEquals(0f, ShadowRecordingGles20.uniform("uLookHalation")[0], 0f);
    }

    /** Stopping gives back the map with the rest. */
    @Test
    public void stoppingGivesBackTheHighlightMap() {
        LookFilter filter = new LookFilter(new Look.Builder().setHalation(1f, 0.02f).build());
        filter.onRendererStarted();
        filter.onDrawFrame(frame);
        int map = ShadowRecordingGles20.uploads().get(0).texture;

        filter.onRendererStopped();

        assertTrue(ShadowRecordingGles20.isTextureDeleted(map));
    }

    /** One output pixel across and up, in the camera texture's coordinates, turned with it. */
    @Test
    public void theMapReadsAcrossAndUpTheOutputThroughTheCameraTurn() {
        // A quarter turn: across the output is up the camera texture.
        float[] turned = GlMath.identity();
        turned[0] = 0;
        turned[1] = 1;
        turned[4] = -1;
        turned[5] = 0;
        assertArrayEquals(new float[] {0, 1 / 640f, -1 / 480f, 0},
                HalationPass.axes(turned, 640, 480), TOLERANCE);
    }

    /** The grade goes up once, as RGBA, its blue slices side by side. */
    @Test
    public void theGradeIsUploadedOnceAsATable() {
        Look look = new Look.Builder().setColorMatrix(ColorMatrix.sepia()).build();
        LookFilter filter = new LookFilter(look);
        filter.onRendererStarted();

        assertTrue(filter.onDrawFrame(frame));
        assertTrue(filter.onDrawFrame(frame));

        List<ShadowRecordingGles20.TextureUpload> uploads = ShadowRecordingGles20.uploads();
        assertEquals("one upload for two frames", 1, uploads.size());
        ShadowRecordingGles20.TextureUpload upload = uploads.get(0);
        assertEquals(GLES20.GL_RGBA, upload.internalFormat);
        assertEquals(Look.TABLE_SIZE * Look.TABLE_SIZE, upload.width);
        assertEquals(Look.TABLE_SIZE, upload.height);
        assertArrayEquals(LookShader.texels(look.table()), upload.pixels);
        assertEquals("both frames drawn", 2, ShadowRecordingGles20.draws().size());
        assertEquals("the frame's own texture", CAMERA_TEXTURE,
                ShadowRecordingGles20.draws().get(0).externalTexture);
    }

    /** The output's size, the grain's seed and whether there is a table. */
    @Test
    public void theShapeOfTheOutputReachesTheShader() {
        LookFilter filter = new LookFilter(new Look.Builder()
                .setColorMatrix(ColorMatrix.grayscale()).build());
        filter.onRendererStarted();
        filter.onDrawFrame(frame);

        assertArrayEquals(new float[] {640, 480, LookShader.seed(2_345_000_000L), 1},
                ShadowRecordingGles20.uniform("uLookShape"), TOLERANCE);
    }

    /** The vignette and grain, scaled by the intensity, and the grain's size in pixels. */
    @Test
    public void theVignetteAndGrainReachTheShaderInPixels() {
        LookFilter filter = new LookFilter(new Look.Builder().setVignette(0.6f, 0.25f)
                .setGrain(0.8f, 0.01f).setIntensity(0.5f).build());
        filter.onRendererStarted();
        filter.onDrawFrame(frame);

        assertArrayEquals(new float[] {0.3f, 0.25f, 0.4f, 4.8f},
                ShadowRecordingGles20.uniform("uLookTexture"), 1e-5f);
        assertEquals("no grade, so no table", 0f,
                ShadowRecordingGles20.uniform("uLookShape")[3], TOLERANCE);
        assertTrue("and nothing uploaded", ShadowRecordingGles20.uploads().isEmpty());
    }

    /** A new look between frames is drawn from the next frame, its table uploaded then. */
    @Test
    public void aLookChangedBetweenFramesReachesTheNextFrame() {
        LookFilter filter = new LookFilter(new Look.Builder()
                .setColorMatrix(ColorMatrix.sepia()).build());
        filter.onRendererStarted();
        filter.onDrawFrame(frame);

        Look invert = new Look.Builder().setColorMatrix(ColorMatrix.invert()).build();
        filter.setLook(invert);
        filter.onDrawFrame(frame);

        assertSame(invert, filter.getLook());
        List<ShadowRecordingGles20.TextureUpload> uploads = ShadowRecordingGles20.uploads();
        assertEquals(2, uploads.size());
        assertArrayEquals(LookShader.texels(invert.table()), uploads.get(1).pixels);
    }

    /** Grain moves: frames at different times get different patterns. */
    @Test
    public void eachFrameGetsItsOwnGrain() {
        assertNotEquals(LookShader.seed(1_000_000_000L), LookShader.seed(1_033_000_000L));
        assertTrue("small enough for the shader's sine to keep its precision",
                LookShader.seed(Long.MAX_VALUE) < 100);
    }

    /** A driver that will not build the program gets the camera frame, unfiltered. */
    @Test
    public void aDriverThatRefusesTheShaderGetsTheFrameUnchanged() {
        ShadowRecordingGles20.setShadersCompile(false);
        LookFilter filter = new LookFilter(new Look.Builder()
                .setColorMatrix(ColorMatrix.sepia()).build());
        filter.onRendererStarted();

        assertFalse(filter.onDrawFrame(frame));
    }

    /** Stopping gives back the program and the table. */
    @Test
    public void stoppingDeletesTheProgramAndTheTable() {
        LookFilter filter = new LookFilter(new Look.Builder()
                .setColorMatrix(ColorMatrix.sepia()).build());
        filter.onRendererStarted();
        filter.onDrawFrame(frame);
        int table = ShadowRecordingGles20.uploads().get(0).texture;
        int program = ShadowRecordingGles20.draws().get(0).program;

        filter.onRendererStopped();

        assertTrue(ShadowRecordingGles20.isTextureDeleted(table));
        assertTrue(ShadowRecordingGles20.isProgramDeleted(program));
        assertFalse("nothing to draw with once stopped", filter.onDrawFrame(frame));
    }

    /** Each sample lands at column blue * size + red, row green, as the shader reads it. */
    @Test
    public void theTableTextureIsLaidOutAsTheShaderReadsIt() {
        int size = Look.TABLE_SIZE;
        float[] table = new float[size * size * size * 3];
        int red = 5;
        int green = 9;
        int blue = 20;
        int at = ColorLut.index(size, red, green, blue);
        table[at] = 1f;
        table[at + 1] = 0.5f;
        table[at + 2] = 0.25f;

        byte[] texels = LookShader.texels(table);

        int texel = (green * size * size + blue * size + red) * 4;
        assertEquals(255, texels[texel] & 0xFF);
        assertEquals(128, texels[texel + 1] & 0xFF);
        assertEquals(64, texels[texel + 2] & 0xFF);
        assertEquals("opaque", 255, texels[texel + 3] & 0xFF);
        assertEquals("a neighbour is untouched", 0, texels[texel + 4] & 0xFF);
    }
}
