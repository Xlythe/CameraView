package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.opengl.GLES20;

import com.xlythe.view.camera.shadow.ShadowRecordingGles20;
import com.xlythe.view.camera.ui.Motion;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * What a face mask hands the GPU: the camera frame, then each face's visible triangles textured
 * and blended over it, with the faces found nearest to the frame; and what it does when there
 * is no face, no program, or a picture waiting on the model.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = {ShadowRecordingGles20.class})
public class FaceMaskTest {
    /** The external texture the camera frame is in, for a frame built by hand. */
    private static final int CAMERA_TEXTURE = 900;

    private GlFrame frame;
    private FaceMask mask;
    private Bitmap texture;

    @Before
    public void setUp() {
        ShadowRecordingGles20.reset();
        frame = new GlFrame(new OesTextureProgram());
        frame.set(CAMERA_TEXTURE, GlMath.identity(), GlMath.identity(), null, 1080, 1920, 5_000L,
                new int[] {0, 0, 1080, 1920});
        texture = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        mask = new FaceMask(texture);
    }

    @Test
    public void withNoFaceOnlyTheCameraFrameIsDrawn() {
        mask.onRendererStarted();
        mask.setFaces(FaceMeshFixtures.none(5_000L));

        assertTrue(mask.onDrawFrame(frame));

        assertEquals("the camera frame", 1, ShadowRecordingGles20.draws().size());
        assertEquals(CAMERA_TEXTURE, ShadowRecordingGles20.draws().get(0).externalTexture);
        assertTrue("and no mesh", ShadowRecordingGles20.elementDraws().isEmpty());
    }

    @Test
    public void beforeAnyFaceIsFoundOnlyTheCameraFrameIsDrawn() {
        mask.onRendererStarted();

        assertTrue(mask.onDrawFrame(frame));

        assertEquals(1, ShadowRecordingGles20.draws().size());
        assertTrue(ShadowRecordingGles20.elementDraws().isEmpty());
    }

    /** An expression's texture goes up, and fades in as far as the face makes it. */
    @Test
    public void anExpressionFadesInAsFarAsTheFaceMakesIt() {
        Bitmap smile = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        mask.setExpressionTexture(FaceMask.EXPRESSION_SMILE, smile);
        mask.onRendererStarted();
        mask.setFaces(withExpressions(new float[] {0.9f, 0.7f, 0.4f, 0f}));

        mask.onDrawFrame(frame);

        assertNotZero("the smile's texture goes up",
                mask.expressionTextureName(FaceMask.EXPRESSION_SMILE));
        assertEquals("and only the smile's", 0,
                mask.expressionTextureName(FaceMask.EXPRESSION_BLINK));
        assertArrayEquals("only the expression with a texture shows",
                new float[] {0f, 0.7f, 0f, 0f}, ShadowRecordingGles20.uniform("uStrengths"),
                1e-6f);
        assertSame(smile, mask.getExpressionTexture(FaceMask.EXPRESSION_SMILE));
    }

    /** With no expression textures, a face's expressions change nothing. */
    @Test
    public void withoutExpressionTexturesNothingFades() {
        mask.onRendererStarted();
        mask.setFaces(withExpressions(new float[] {1f, 1f, 1f, 1f}));

        mask.onDrawFrame(frame);

        assertArrayEquals(new float[4], ShadowRecordingGles20.uniform("uStrengths"), 0f);
    }

    /** Taking an expression's texture away deletes it, and the expression shows no more. */
    @Test
    public void takingAnExpressionAwayDeletesItsTexture() {
        mask.setExpressionTexture(FaceMask.EXPRESSION_BLINK,
                Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888));
        mask.onRendererStarted();
        mask.setFaces(withExpressions(new float[] {1f, 0f, 0f, 0f}));
        mask.onDrawFrame(frame);
        int blink = mask.expressionTextureName(FaceMask.EXPRESSION_BLINK);
        assertNotZero("the blink's texture went up", blink);

        mask.setExpressionTexture(FaceMask.EXPRESSION_BLINK, null);
        mask.onDrawFrame(frame);

        assertTrue(ShadowRecordingGles20.isTextureDeleted(blink));
        assertEquals(0, mask.expressionTextureName(FaceMask.EXPRESSION_BLINK));
        assertArrayEquals(new float[4], ShadowRecordingGles20.uniform("uStrengths"), 0f);
        assertNull(mask.getExpressionTexture(FaceMask.EXPRESSION_BLINK));
    }

    /** A renderer that starts again uploads each expression's texture again. */
    @Test
    public void aRestartedRendererUploadsTheExpressionsAgain() {
        mask.setExpressionTexture(FaceMask.EXPRESSION_MOUTH_OPEN,
                Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888));
        mask.onRendererStarted();
        mask.setFaces(withExpressions(new float[] {0f, 0f, 1f, 0f}));
        mask.onDrawFrame(frame);
        mask.onRendererStopped();
        ShadowRecordingGles20.reset();

        mask.onRendererStarted();
        mask.setFaces(withExpressions(new float[] {0f, 0f, 1f, 0f}));
        mask.onDrawFrame(frame);

        assertNotZero("uploaded again",
                mask.expressionTextureName(FaceMask.EXPRESSION_MOUTH_OPEN));
        assertArrayEquals(new float[] {0f, 0f, 1f, 0f},
                ShadowRecordingGles20.uniform("uStrengths"), 0f);
    }

    @Test
    public void aFaceIsDrawnOverTheFrameAsItsVisibleTriangles() {
        mask.onRendererStarted();
        mask.setFaces(FaceMeshFixtures.tracked(FaceMeshFixtures.face(1f), 360, 640, false,
                5_000L));

        mask.onDrawFrame(frame);

        List<ShadowRecordingGles20.ElementDraw> meshes = ShadowRecordingGles20.elementDraws();
        assertEquals(1, meshes.size());
        assertArrayEquals(new short[] {0, 1, 2, 0, 3, 2}, meshes.get(0).indices);
        assertTrue("over the frame, not in place of it", meshes.get(0).blending);
        assertNotZero("with the mask's own texture", meshes.get(0).texture2d);
        assertFalse("blending is left off for whoever draws next",
                ShadowRecordingGles20.isBlending());
    }

    @Test
    public void everyFaceIsDrawn() {
        mask.onRendererStarted();
        float[] one = FaceMeshFixtures.face(0.5f);
        float[] two = FaceMeshFixtures.face(0.25f);
        mask.setFaces(new TrackedFaces(FaceMeshFixtures.topology(), Arrays.asList(one, two),
                360, 640, false, 5_000L));

        mask.onDrawFrame(frame);

        assertEquals(2, ShadowRecordingGles20.elementDraws().size());
    }

    @Test
    public void aFaceTurnedAwayIsNotDrawn() {
        mask.onRendererStarted();
        mask.setFaces(FaceMeshFixtures.tracked(FaceMeshFixtures.faceFromBehind(), 360, 640,
                false, 5_000L));

        mask.onDrawFrame(frame);

        assertTrue(ShadowRecordingGles20.elementDraws().isEmpty());
    }

    @Test
    public void normalBlendingCoversTheFaceByTheTexturesAlpha() {
        assertEquals(FaceMask.BLEND_NORMAL, mask.getBlendMode());

        assertArrayEquals(new int[] {GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA},
                blendFunctionFor(FaceMask.BLEND_NORMAL));
    }

    @Test
    public void multiplyingKeepsTheFaceWhereTheTextureIsClear() {
        // S * D + D * (1 - Sa), which leaves D where the premultiplied texture is clear.
        assertArrayEquals(new int[] {GLES20.GL_DST_COLOR, GLES20.GL_ONE_MINUS_SRC_ALPHA},
                blendFunctionFor(FaceMask.BLEND_MULTIPLY));
    }

    @Test
    public void screeningLightensByTheTexture() {
        assertArrayEquals(new int[] {GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_COLOR},
                blendFunctionFor(FaceMask.BLEND_SCREEN));
    }

    @Test
    public void aPictureIsDrawnWithTheFacesFoundNearestToIt() {
        mask.onRendererStarted();
        mask.setFaces(FaceMeshFixtures.tracked(FaceMeshFixtures.face(1f), 360, 640, false,
                4_000L));
        // Found after the picture and further from it.
        mask.setFaces(FaceMeshFixtures.none(7_000L));

        mask.onDrawFrame(frame);

        assertEquals("the face at 4000 is nearer the picture at 5000 than none at 7000", 1,
                ShadowRecordingGles20.elementDraws().size());
    }

    @Test
    public void facesOnAnotherClockAreTakenNewestFirst() {
        mask.onRendererStarted();
        mask.setFaces(FaceMeshFixtures.tracked(FaceMeshFixtures.face(1f), 360, 640, false,
                9_000_000_000L));
        mask.setFaces(FaceMeshFixtures.none(9_000_000_001L));

        mask.onDrawFrame(frame);

        assertTrue("seconds from the frame, so the newest is drawn: no face",
                ShadowRecordingGles20.elementDraws().isEmpty());
    }

    @Test
    public void aPictureWaitsForFacesOnlyWhileTheCameraFindsThem() {
        assertTrue("nothing to wait for", mask.hasFacesFor(5_000L));

        mask.setTrackedByCamera(true);
        assertFalse("no faces yet", mask.hasFacesFor(5_000L));
        mask.setFaces(FaceMeshFixtures.none(4_000L));
        assertFalse("only faces from before the picture", mask.hasFacesFor(5_000L));
        mask.setFaces(FaceMeshFixtures.none(5_000L));
        assertTrue("faces from its own moment", mask.hasFacesFor(5_000L));

        mask.setTrackedByCamera(false);
        assertTrue(mask.hasFacesFor(6_000L));
        assertTrue("faces from one session are no use to the next",
                mask.recentFaces().isEmpty());
    }

    @Test
    public void onlyTheNewestFacesAreKept() {
        for (int i = 1; i <= 20; i++) {
            mask.setFaces(FaceMeshFixtures.none(i));
        }

        List<TrackedFaces> kept = mask.recentFaces();
        assertEquals(8, kept.size());
        assertEquals(20, kept.get(kept.size() - 1).getTimestampNanos());
    }

    @Test
    public void aShaderTheDriverRefusesLeavesFramesAsTheyAre() {
        ShadowRecordingGles20.setShadersCompile(false);
        mask.onRendererStarted();
        mask.setFaces(FaceMeshFixtures.tracked(FaceMeshFixtures.face(1f), 360, 640, false,
                5_000L));

        assertFalse(mask.onDrawFrame(frame));
        assertTrue(ShadowRecordingGles20.draws().isEmpty());
        assertTrue(ShadowRecordingGles20.elementDraws().isEmpty());
    }

    @Test
    public void stoppingGivesTheProgramAndTextureBackAndStartingAgainDrawsAgain() {
        mask.onRendererStarted();
        mask.setFaces(FaceMeshFixtures.tracked(FaceMeshFixtures.face(1f), 360, 640, false,
                5_000L));
        mask.onDrawFrame(frame);
        ShadowRecordingGles20.ElementDraw drawn = ShadowRecordingGles20.elementDraws().get(0);

        mask.onRendererStopped();

        assertTrue(ShadowRecordingGles20.isProgramDeleted(drawn.program));
        assertTrue(ShadowRecordingGles20.isTextureDeleted(drawn.texture2d));
        assertFalse("a stopped mask draws nothing", mask.onDrawFrame(frame));

        mask.onRendererStarted();
        mask.onDrawFrame(frame);
        assertEquals("the texture is uploaded again into the new context", 2,
                ShadowRecordingGles20.elementDraws().size());
    }

    @Test
    public void aRecycledTextureIsNeverUploaded() {
        texture.recycle();
        mask.onRendererStarted();
        mask.setFaces(FaceMeshFixtures.tracked(FaceMeshFixtures.face(1f), 360, 640, false,
                5_000L));

        mask.onDrawFrame(frame);

        assertTrue("no texture, so no mesh", ShadowRecordingGles20.elementDraws().isEmpty());
    }

    @Test
    public void theModelIsAnAssetUntilAFileIsGiven() {
        assertEquals(FaceMask.DEFAULT_MODEL_ASSET, mask.getModelAsset());
        assertNull(mask.getModelFile());

        File file = new File("/data/models/face.task");
        mask.setModel(file);
        assertSame(file, mask.getModelFile());
        assertNull(mask.getModelAsset());

        mask.setModel("models/face.task");
        assertEquals("models/face.task", mask.getModelAsset());
        assertNull(mask.getModelFile());
    }

    @Test
    public void aNewTextureReplacesTheOld() {
        Bitmap next = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);

        mask.setTexture(next);

        assertSame(next, mask.getTexture());
    }

    @Test
    public void aLostFaceFadesAsItIsLetGoThenTheMeshIsGone() {
        mask.onRendererStarted();
        mask.setFaces(FaceMeshFixtures.tracked(FaceMeshFixtures.face(1f), 360, 640, false,
                5_000L));
        mask.onDrawFrame(frame);
        ShadowSystemClock.advanceBy(Duration.ofMillis(Motion.MORPH_MILLIS));
        mask.onDrawFrame(frame);
        assertEquals("drawn whole once grown", 1f, ShadowRecordingGles20.uniform("uOpacity")[0],
                0f);

        // The shadow's uniforms are kept by name only until a reset, so the draws are counted.
        int drawn = ShadowRecordingGles20.elementDraws().size();
        mask.setFaces(FaceMeshFixtures.none(5_000L));
        ShadowSystemClock.advanceBy(Duration.ofMillis(10));
        mask.onDrawFrame(frame);
        ShadowSystemClock.advanceBy(Duration.ofMillis(Motion.CLEAR_MILLIS / 2));
        mask.onDrawFrame(frame);
        assertEquals("the last face is still drawn as it lets go", drawn + 2,
                ShadowRecordingGles20.elementDraws().size());
        float opacity = ShadowRecordingGles20.uniform("uOpacity")[0];
        assertTrue("and fades, " + opacity, opacity < 1f && opacity > 0.5f);

        ShadowSystemClock.advanceBy(Duration.ofMillis(Motion.CLEAR_MILLIS));
        mask.onDrawFrame(frame);
        assertEquals("gone once let go", drawn + 2, ShadowRecordingGles20.elementDraws().size());
    }

    @Test
    public void withAnimationsOffALostFaceIsGoneAtOnce() {
        mask.setDurationScale(0f);
        mask.onRendererStarted();
        mask.setFaces(FaceMeshFixtures.tracked(FaceMeshFixtures.face(1f), 360, 640, false,
                5_000L));
        mask.onDrawFrame(frame);
        assertEquals(1, ShadowRecordingGles20.elementDraws().size());

        mask.setFaces(FaceMeshFixtures.none(5_000L));
        ShadowRecordingGles20.reset();
        mask.onDrawFrame(frame);
        assertTrue(ShadowRecordingGles20.elementDraws().isEmpty());
    }

    /**
     * A prop is drawn into a framebuffer of the frame's size with a 16-bit depth buffer: the
     * face's depth first, colour off, then the prop through the same pose, depth-tested so the
     * face hides it. The framebuffer's colour is then laid over the frame where it was bound.
     */
    @Test
    public void aPropIsDrawnBehindTheFaceThenLaidOverTheFrame() {
        ShadowRecordingGles20.bindFramebufferForTest(77);
        mask.setDurationScale(0f);
        mask.setProp(prop());
        mask.onRendererStarted();
        mask.setFaces(posed());

        assertTrue(mask.onDrawFrame(frame));

        assertEquals("one depth buffer", Collections.singletonList(GLES20.GL_DEPTH_COMPONENT16),
                new ArrayList<>(ShadowRecordingGles20.renderbufferFormats().values()));
        List<ShadowRecordingGles20.ElementDraw> draws = ShadowRecordingGles20.elementDraws();
        assertEquals("the mask's mesh, the face's depth and the prop", 3, draws.size());
        ShadowRecordingGles20.ElementDraw mesh = draws.get(0);
        ShadowRecordingGles20.ElementDraw face = draws.get(1);
        ShadowRecordingGles20.ElementDraw prop = draws.get(2);
        assertEquals("the mask draws over the frame itself", 77, mesh.framebuffer);
        assertFalse(mesh.depthTest);
        assertTrue("the face writes depth", face.depthTest);
        assertFalse("and no colour", face.colorWritten);
        assertTrue(face.framebuffer != 77);
        assertEquals("the canonical face's two triangles", 6, face.indices.length);
        assertTrue("the prop is depth-tested", prop.depthTest);
        assertTrue(prop.colorWritten);
        assertEquals(face.framebuffer, prop.framebuffer);
        assertArrayEquals("through the same pose", face.matrix, prop.matrix, 0f);
        assertArrayEquals(FacePropGeometry.faceToClip(FacePropTest.straightAhead(), posed(),
                1080, 1920, 1f), prop.matrix, 1e-5f);

        List<ShadowRecordingGles20.Draw> laid = ShadowRecordingGles20.draws();
        ShadowRecordingGles20.Draw over = laid.get(laid.size() - 1);
        assertEquals("the props go over the frame where it was bound", 77, over.framebuffer);
        assertArrayEquals(new int[] {0, 0, 1080, 1920}, over.viewport);
        assertFalse("nothing is left depth-testing", ShadowRecordingGles20.isDepthTesting());
        assertFalse(ShadowRecordingGles20.isBlending());
    }

    /** A face without a pose, or a mask without a prop, makes no framebuffer. */
    @Test
    public void withoutAPoseOrAPropNoFramebufferIsMade() {
        mask.setDurationScale(0f);
        mask.setProp(prop());
        mask.onRendererStarted();
        mask.setFaces(FaceMeshFixtures.tracked(FaceMeshFixtures.face(1f), 360, 640, false,
                5_000L));
        mask.onDrawFrame(frame);
        assertEquals(1, ShadowRecordingGles20.elementDraws().size());
        assertTrue(ShadowRecordingGles20.renderbufferFormats().isEmpty());

        mask.setProp(null);
        mask.setFaces(posed());
        mask.onDrawFrame(frame);
        assertEquals(2, ShadowRecordingGles20.elementDraws().size());
        assertTrue(ShadowRecordingGles20.renderbufferFormats().isEmpty());
        assertNull(mask.getProp());
    }

    /** A stopped renderer lets the framebuffer and its depth buffer go; a new size remakes them. */
    @Test
    public void theFramebufferFollowsTheFrameAndGoesWithTheRenderer() {
        mask.setDurationScale(0f);
        mask.setProp(prop());
        mask.onRendererStarted();
        mask.setFaces(posed());
        mask.onDrawFrame(frame);
        int depth = ShadowRecordingGles20.renderbufferFormats().keySet().iterator().next();
        int framebuffer = ShadowRecordingGles20.elementDraws().get(1).framebuffer;

        frame.set(CAMERA_TEXTURE, GlMath.identity(), GlMath.identity(), null, 720, 1280, 5_000L,
                new int[] {0, 0, 720, 1280});
        mask.onDrawFrame(frame);
        assertTrue("a new size remakes it", ShadowRecordingGles20.isFramebufferDeleted(
                framebuffer));
        assertTrue(ShadowRecordingGles20.isRenderbufferDeleted(depth));

        int remade = ShadowRecordingGles20.elementDraws().get(4).framebuffer;
        mask.onRendererStopped();
        assertTrue(ShadowRecordingGles20.isFramebufferDeleted(remade));
    }

    /** A framebuffer the driver won't complete leaves the prop off and the mask drawing. */
    @Test
    public void anIncompleteFramebufferLeavesThePropOff() {
        ShadowRecordingGles20.setFramebufferStatus(GLES20.GL_FRAMEBUFFER_UNSUPPORTED);
        mask.setDurationScale(0f);
        mask.setProp(prop());
        mask.onRendererStarted();
        mask.setFaces(posed());

        assertTrue(mask.onDrawFrame(frame));

        assertEquals("the mask alone", 1, ShadowRecordingGles20.elementDraws().size());
        assertFalse(ShadowRecordingGles20.isDepthTesting());
    }

    /** A triangle of a prop, painted with an 8x8 texture. */
    private static FaceProp prop() {
        return new FaceProp(new float[] {-2, 0, 3, 2, 0, 3, 0, 2, 3},
                new float[] {0, 1, 1, 1, 0.5f, 0}, new short[] {0, 1, 2},
                Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888));
    }

    /** One face at the frame's moment, looking straight at the camera from half a metre. */
    private static TrackedFaces posed() {
        return new TrackedFaces(FaceMeshFixtures.topology(),
                Collections.singletonList(FaceMeshFixtures.face(1f)), null,
                Collections.singletonList(FacePropTest.straightAhead()), 360, 640, false,
                5_000L);
    }

    /** One face found at the frame's own moment, making these expressions. */
    private static TrackedFaces withExpressions(float[] expressions) {
        return new TrackedFaces(FaceMeshFixtures.topology(),
                Collections.singletonList(FaceMeshFixtures.face(1f)),
                Collections.singletonList(expressions), 360, 640, false, 5_000L);
    }

    private int[] blendFunctionFor(@FaceMask.BlendMode int mode) {
        ShadowRecordingGles20.reset();
        FaceMask mask = new FaceMask(texture);
        mask.setBlendMode(mode);
        mask.onRendererStarted();
        mask.setFaces(FaceMeshFixtures.tracked(FaceMeshFixtures.face(1f), 360, 640, false,
                5_000L));
        mask.onDrawFrame(frame);
        return ShadowRecordingGles20.elementDraws().get(0).blendFunction;
    }

    private static void assertNotZero(String message, int value) {
        assertTrue(message, value != 0);
    }
}
