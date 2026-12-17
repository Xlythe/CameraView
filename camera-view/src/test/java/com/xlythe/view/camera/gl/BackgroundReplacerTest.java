package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.opengl.GLES20;

import com.xlythe.view.camera.shadow.ShadowRecordingGles20;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/**
 * What a background replacer hands the GPU: the newest mask as coverage, the colour or image to
 * put behind the subject, and the camera frame through its own matrix.
 *
 * <p>How a mask is read is asserted in {@link SegmentationMaskTest}. This is the renderer that
 * composites with one, which decides when a mask is uploaded, what the shader is told about
 * whether there is one, and what happens on a driver that will not build the program.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = {ShadowRecordingGles20.class})
public class BackgroundReplacerTest {
    private static final float TOLERANCE = 1e-6f;

    /** The external texture the camera frame is in, for a frame built by hand. */
    private static final int CAMERA_TEXTURE = 900;

    private GlFrame frame;
    private BackgroundReplacer replacer;

    /** A texture matrix with a mirror in it, so a frame's own matrix is recognisable. */
    private final float[] mirror = {
            -1, 0, 0, 0,
            0, 1, 0, 0,
            0, 0, 1, 0,
            1, 0, 0, 1,
    };

    @Before
    public void setUp() {
        ShadowRecordingGles20.reset();
        frame = new GlFrame(new OesTextureProgram());
        frame.set(CAMERA_TEXTURE, mirror, GlMath.identity(), null, 1080, 1920, 1_000L,
                new int[] {0, 0, 1080, 1920});
        replacer = new BackgroundReplacer();
    }

    /**
     * Before the model has said anything the shader is told there is no mask, which has it treat
     * every pixel as subject - the camera frame, whole, rather than a background flashing in.
     */
    @Test
    public void withNoMaskTheCameraFrameComesThroughWhole() {
        replacer.onRendererStarted();

        assertTrue("the replacer draws the frame itself", replacer.onDrawFrame(frame));

        assertArrayEquals(new float[] {0f}, ShadowRecordingGles20.uniform("uHasMask"), TOLERANCE);
        assertTrue("there is nothing to upload yet", ShadowRecordingGles20.uploads().isEmpty());
    }

    /** A mask is uploaded as one byte of coverage per sample, at the mask's own size. */
    @Test
    public void aMaskIsUploadedAsOneByteOfCoveragePerSample() {
        replacer.onRendererStarted();
        replacer.setMask(mask(2, 2, 0f, 0.5f, 1f, 0.25f));

        replacer.onDrawFrame(frame);

        List<ShadowRecordingGles20.TextureUpload> uploads = ShadowRecordingGles20.uploads();
        assertEquals(1, uploads.size());
        ShadowRecordingGles20.TextureUpload upload = uploads.get(0);
        assertEquals("coverage is one channel", GLES20.GL_ALPHA, upload.internalFormat);
        assertEquals(2, upload.width);
        assertEquals(2, upload.height);
        assertArrayEquals(new byte[] {0, (byte) 128, (byte) 255, 64}, upload.pixels);
        assertArrayEquals(new float[] {1f}, ShadowRecordingGles20.uniform("uHasMask"), TOLERANCE);
    }

    /**
     * Masks replace rather than queue: of two that arrive between frames only the newer is
     * uploaded, and it stays in use until another arrives.
     */
    @Test
    public void onlyTheNewestMaskIsUploadedAndItStays() {
        replacer.onRendererStarted();
        replacer.setMask(mask(3, 1, 1f, 1f, 1f));
        replacer.setMask(mask(2, 2, 0f, 0f, 1f, 1f));

        replacer.onDrawFrame(frame);
        replacer.onDrawFrame(frame);

        List<ShadowRecordingGles20.TextureUpload> uploads = ShadowRecordingGles20.uploads();
        assertEquals("one upload, for the newest mask, and none for a frame with no new mask",
                1, uploads.size());
        assertEquals(2, uploads.get(0).width);
        assertArrayEquals("the mask from the earlier frame is still the one in use",
                new float[] {1f}, ShadowRecordingGles20.uniform("uHasMask"), TOLERANCE);
    }

    /** With nothing chosen, what goes behind the subject is opaque black. */
    @Test
    public void theBackgroundIsOpaqueBlackUntilChosen() {
        replacer.onRendererStarted();
        replacer.onDrawFrame(frame);

        assertArrayEquals(new float[] {0f, 0f, 0f, 1f},
                ShadowRecordingGles20.uniform("uBackgroundColor"), TOLERANCE);
        assertArrayEquals(new float[] {0f},
                ShadowRecordingGles20.uniform("uHasBackgroundImage"), TOLERANCE);
    }

    /** A colour int reaches the shader as straight red, green, blue and alpha in 0..1. */
    @Test
    public void theBackgroundColourReachesTheShaderAsStraightRgba() {
        replacer.setBackgroundColor(0x80FF8000);
        replacer.onRendererStarted();
        replacer.onDrawFrame(frame);

        assertArrayEquals(new float[] {1f, 128 / 255f, 0f, 128 / 255f},
                ShadowRecordingGles20.uniform("uBackgroundColor"), TOLERANCE);
    }

    /** An image takes over from the colour once it is uploaded, and null gives the colour back. */
    @Test
    public void anImageReplacesTheColourUntilItIsCleared() {
        replacer.onRendererStarted();
        replacer.setBackgroundImage(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888));
        replacer.onDrawFrame(frame);
        assertArrayEquals(new float[] {1f},
                ShadowRecordingGles20.uniform("uHasBackgroundImage"), TOLERANCE);

        replacer.setBackgroundImage(null);
        replacer.onDrawFrame(frame);
        assertArrayEquals(new float[] {0f},
                ShadowRecordingGles20.uniform("uHasBackgroundImage"), TOLERANCE);
    }

    /** A bitmap recycled before the render thread reached it is left out rather than read. */
    @Test
    public void aRecycledImageIsLeftOut() {
        Bitmap background = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);
        background.recycle();
        replacer.onRendererStarted();
        replacer.setBackgroundImage(background);

        replacer.onDrawFrame(frame);

        assertArrayEquals(new float[] {0f},
                ShadowRecordingGles20.uniform("uHasBackgroundImage"), TOLERANCE);
    }

    /** The camera frame is sampled through its own matrix, across the whole picture. */
    @Test
    public void theCameraFrameIsSampledThroughItsOwnMatrix() {
        replacer.onRendererStarted();
        replacer.onDrawFrame(frame);

        List<ShadowRecordingGles20.Draw> draws = ShadowRecordingGles20.draws();
        assertEquals("one quad per frame", 1, draws.size());
        assertArrayEquals(mirror, draws.get(0).textureMatrix, TOLERANCE);
        assertEquals(CAMERA_TEXTURE, draws.get(0).externalTexture);
        assertArrayEquals(new int[] {0, 0, 1080, 1920}, draws.get(0).viewport);
    }

    /**
     * A driver that will not compile the compositor leaves the camera working: every frame goes
     * back to the library, which draws it as it is.
     */
    @Test
    public void aShaderTheDriverRefusesLeavesFramesAsTheyAre() {
        ShadowRecordingGles20.setShadersCompile(false);
        replacer.onRendererStarted();
        replacer.setMask(mask(1, 1, 1f));

        assertFalse(replacer.onDrawFrame(frame));
        assertTrue("nothing drawn", ShadowRecordingGles20.draws().isEmpty());
        assertTrue("and nothing uploaded", ShadowRecordingGles20.uploads().isEmpty());
    }

    /**
     * Stopping gives the program and both textures back, and forgets the mask with its texture,
     * so a renderer started again shows the whole frame until the model reports.
     */
    @Test
    public void stoppingGivesEverythingBackAndForgetsTheMask() {
        replacer.onRendererStarted();
        replacer.setMask(mask(1, 1, 1f));
        replacer.setBackgroundImage(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888));
        replacer.onDrawFrame(frame);
        int program = ShadowRecordingGles20.draws().get(0).program;
        int maskTexture = ShadowRecordingGles20.uploads().get(0).texture;
        int backgroundTexture = ShadowRecordingGles20.draws().get(0).texture2d;
        assertNotEquals("the mask and the background are separate textures",
                maskTexture, backgroundTexture);

        replacer.onRendererStopped();

        assertTrue(ShadowRecordingGles20.isProgramDeleted(program));
        assertTrue(ShadowRecordingGles20.isTextureDeleted(maskTexture));
        assertTrue(ShadowRecordingGles20.isTextureDeleted(backgroundTexture));
        assertFalse("a stopped replacer draws nothing", replacer.onDrawFrame(frame));

        replacer.onRendererStarted();
        replacer.onDrawFrame(frame);
        assertArrayEquals(new float[] {0f}, ShadowRecordingGles20.uniform("uHasMask"), TOLERANCE);
    }

    /**
     * A mask is read the way up a segmenter writes it, its first row across the top of what is
     * drawn. Uploading puts that row at the bottom of the texture, which read straight across the
     * output drew every mask upside down.
     */
    @Test
    public void aMaskIsReadTopRowFirst() {
        replacer.onRendererStarted();
        replacer.setMask(mask(2, 2, 1f, 1f, 0f, 0f));

        replacer.onDrawFrame(frame);

        float[] reads = ShadowRecordingGles20.uniform("uMaskMatrix");
        assertArrayEquals("the top left of the output reads the mask's first sample",
                new float[] {0f, 0f}, read(reads, 0f, 1f), TOLERANCE);
        assertArrayEquals("and the bottom right its last",
                new float[] {1f, 1f}, read(reads, 1f, 0f), TOLERANCE);
    }

    /**
     * A mask made from a mirrored frame is read mirrored, so its subject lands where the subject
     * is shown. Ignoring the flag left a front camera's mask on the wrong side of its subject.
     */
    @Test
    public void aMirroredMaskIsReadMirrored() {
        replacer.onRendererStarted();
        replacer.setMask(mirroredMask(2, 2, 1f, 0f, 1f, 0f));

        replacer.onDrawFrame(frame);

        float[] reads = ShadowRecordingGles20.uniform("uMaskMatrix");
        assertArrayEquals("the top left of the output reads the top right of the mask",
                new float[] {1f, 0f}, read(reads, 0f, 1f), TOLERANCE);
        assertArrayEquals("and the bottom right its bottom left",
                new float[] {0f, 1f}, read(reads, 1f, 0f), TOLERANCE);
    }

    /** A background image is shown the way up it was given, and never mirrored with a mask. */
    @Test
    public void theBackgroundImageIsReadTopRowFirstAndUnmirrored() {
        replacer.onRendererStarted();
        replacer.setMask(mirroredMask(1, 1, 0f));
        // The frame's shape, so the whole image is shown.
        replacer.setBackgroundImage(Bitmap.createBitmap(9, 16, Bitmap.Config.ARGB_8888));

        replacer.onDrawFrame(frame);

        float[] reads = ShadowRecordingGles20.uniform("uBackgroundMatrix");
        assertArrayEquals("the top left of the output reads the image's top left",
                new float[] {0f, 0f}, read(reads, 0f, 1f), TOLERANCE);
        assertArrayEquals(new float[] {1f, 1f}, read(reads, 1f, 0f), TOLERANCE);
    }

    /**
     * The image comes back when the renderer restarts, as it does when the camera reopens. The
     * texture it was in goes with the old renderer, and the image used to go with it, leaving the
     * background black.
     */
    @Test
    public void theImageIsUploadedAgainWhenTheRendererRestarts() {
        Bitmap background = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);
        replacer.onRendererStarted();
        replacer.setBackgroundImage(background);
        replacer.onDrawFrame(frame);
        int before = ShadowRecordingGles20.draws().get(0).texture2d;

        replacer.onRendererStopped();
        replacer.onRendererStarted();
        replacer.onDrawFrame(frame);

        assertArrayEquals(new float[] {1f},
                ShadowRecordingGles20.uniform("uHasBackgroundImage"), TOLERANCE);
        int after = ShadowRecordingGles20.draws().get(1).texture2d;
        assertNotEquals("drawn from the new renderer's texture", before, after);
    }

    /** An image cleared while the renderer was stopped stays cleared when it starts again. */
    @Test
    public void anImageClearedWhileStoppedStaysCleared() {
        replacer.onRendererStarted();
        replacer.setBackgroundImage(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888));
        replacer.onDrawFrame(frame);
        replacer.onRendererStopped();

        replacer.setBackgroundImage(null);
        replacer.onRendererStarted();
        replacer.onDrawFrame(frame);

        assertArrayEquals(new float[] {0f},
                ShadowRecordingGles20.uniform("uHasBackgroundImage"), TOLERANCE);
    }

    /**
     * An image of another shape than the frame is cropped about its centre to the frame's shape,
     * not stretched. A 3:4 image in a 9:20 frame, as CameraX's portrait frames are, shows the
     * middle 60% of its width and all of its height.
     */
    @Test
    public void anImageIsCroppedToTheFramesShape() {
        frame.set(CAMERA_TEXTURE, mirror, GlMath.identity(), null, 1080, 2400, 1_000L,
                new int[] {0, 0, 1080, 2400});
        replacer.onRendererStarted();
        replacer.setBackgroundImage(Bitmap.createBitmap(960, 1280, Bitmap.Config.ARGB_8888));

        replacer.onDrawFrame(frame);

        float[] reads = ShadowRecordingGles20.uniform("uBackgroundMatrix");
        assertArrayEquals("the top left of the frame reads 20% into the image's top row",
                new float[] {0.2f, 0f}, read(reads, 0f, 1f), TOLERANCE);
        assertArrayEquals("and the bottom right 80% into its bottom row",
                new float[] {0.8f, 1f}, read(reads, 1f, 0f), TOLERANCE);
    }

    @Test
    public void aWideImageIsCroppedTopAndBottomInATallerFrame() {
        float[] reads = BackgroundReplacer.backgroundMatrix(1000, 1000, 2000, 1000);
        assertArrayEquals(new float[] {0.25f, 0f}, read(reads, 0f, 1f), TOLERANCE);
        assertArrayEquals(new float[] {0.75f, 1f}, read(reads, 1f, 0f), TOLERANCE);

        reads = BackgroundReplacer.backgroundMatrix(1000, 2000, 1000, 1000);
        assertArrayEquals("a square in a 1:2 frame shows its middle half across",
                new float[] {0.25f, 0f}, read(reads, 0f, 1f), TOLERANCE);

        reads = BackgroundReplacer.backgroundMatrix(2000, 1000, 1000, 1000);
        assertArrayEquals("and in a 2:1 frame its middle half down",
                new float[] {0f, 0.25f}, read(reads, 0f, 1f), TOLERANCE);
        assertArrayEquals(new float[] {1f, 0.75f}, read(reads, 1f, 0f), TOLERANCE);
    }

    /**
     * The library's own mask is cropped about its centre to the frame's shape, since it was made
     * from a smaller analysis frame that may be another shape, cropped by the camera about the
     * same centre. A 4:3 mask over a square frame shows its middle three quarters across.
     */
    @Test
    public void aLibraryMaskOfAnotherShapeIsCroppedToTheFrame() {
        replacer.onRendererStarted();
        replacer.setMask(timedMask(4, 3, 1_000L));
        frame.set(CAMERA_TEXTURE, mirror, GlMath.identity(), null, 1000, 1000, 1_000L,
                new int[] {0, 0, 1000, 1000});

        replacer.onDrawFrame(frame);

        float[] reads = ShadowRecordingGles20.uniform("uMaskMatrix");
        assertArrayEquals(new float[] {0.125f, 0f}, read(reads, 0f, 1f), TOLERANCE);
        assertArrayEquals(new float[] {0.875f, 1f}, read(reads, 1f, 0f), TOLERANCE);
    }

    /** Mirrored, it is cropped about the same centre. */
    @Test
    public void aMirroredLibraryMaskIsCroppedAboutTheSameCentre() {
        float[] reads = BackgroundReplacer.croppedToFrame(GlMath.topRowFirst(true), 1000, 1000,
                4, 3);
        assertArrayEquals(new float[] {0.875f, 0f}, read(reads, 0f, 1f), TOLERANCE);
        assertArrayEquals(new float[] {0.125f, 1f}, read(reads, 1f, 0f), TOLERANCE);
    }

    /** A mask an app hands over is still stretched over the frame, as it always was. */
    @Test
    public void anAppsMaskOfAnotherShapeIsStillStretched() {
        replacer.onRendererStarted();
        replacer.setMask(mask(4, 3, new float[12]));
        frame.set(CAMERA_TEXTURE, mirror, GlMath.identity(), null, 1000, 1000, 1_000L,
                new int[] {0, 0, 1000, 1000});

        replacer.onDrawFrame(frame);

        float[] reads = ShadowRecordingGles20.uniform("uMaskMatrix");
        assertArrayEquals(new float[] {0f, 0f}, read(reads, 0f, 1f), TOLERANCE);
        assertArrayEquals(new float[] {1f, 1f}, read(reads, 1f, 0f), TOLERANCE);
    }

    /**
     * With the view's shape set, the image fills the part of each output the view shows: on a
     * preview output wider than the view, the middle 80% across, as a capture cut to the view
     * shows it whole.
     */
    @Test
    public void anImageFillsThePartOfTheOutputTheViewShows() {
        float[] reads = BackgroundReplacer.shownBackgroundMatrix(1000, 2000, 400, 1000, 0.4f);
        assertArrayEquals("the view's left edge reads the image's top left",
                new float[] {0f, 0f}, read(reads, 0.1f, 1f), TOLERANCE);
        assertArrayEquals("and its right edge the image's bottom right",
                new float[] {1f, 1f}, read(reads, 0.9f, 0f), TOLERANCE);

        reads = BackgroundReplacer.shownBackgroundMatrix(800, 2000, 400, 1000, 0.4f);
        assertArrayEquals("a capture of the view's shape shows it whole",
                new float[] {0f, 0f}, read(reads, 0f, 1f), TOLERANCE);
        assertArrayEquals(new float[] {1f, 1f}, read(reads, 1f, 0f), TOLERANCE);

        reads = BackgroundReplacer.shownBackgroundMatrix(1000, 1000, 2000, 1000, 0f);
        assertArrayEquals("with no shape, each output is filled whole as before",
                new float[] {0.25f, 0f}, read(reads, 0f, 1f), TOLERANCE);
    }

    @Test
    public void anImageOfTheFramesShapeIsShownWhole() {
        float[] reads = BackgroundReplacer.backgroundMatrix(960, 1280, 480, 640);
        assertArrayEquals(new float[] {0f, 0f}, read(reads, 0f, 1f), TOLERANCE);
        assertArrayEquals(new float[] {1f, 1f}, read(reads, 1f, 0f), TOLERANCE);
    }

    /**
     * A picture is drawn with the mask made nearest to it, though a newer one has arrived since.
     * Drawn with whichever came last, a picture taken just after a move kept the subject where
     * it had been.
     */
    @Test
    public void aPictureIsDrawnWithTheMaskMadeNearestToIt() {
        replacer.onRendererStarted();
        replacer.setMask(timedMask(3, 1, 100));
        replacer.setMask(timedMask(1, 2, 200));
        replacer.setMask(timedMask(2, 2, 300));
        frame.set(CAMERA_TEXTURE, mirror, GlMath.identity(), null, 1080, 1920, 190,
                new int[] {0, 0, 1080, 1920});

        replacer.onDrawFrame(frame);

        List<ShadowRecordingGles20.TextureUpload> uploads = ShadowRecordingGles20.uploads();
        assertEquals(1, uploads.size());
        assertEquals("the mask made at 200", 1, uploads.get(0).width);
        assertEquals(2, uploads.get(0).height);
    }

    /** A preview frame comes after every mask made so far, so it is drawn with the newest. */
    @Test
    public void aPreviewFrameIsDrawnWithTheNewestMask() {
        replacer.onRendererStarted();
        replacer.setMask(timedMask(3, 1, 100));
        replacer.setMask(timedMask(2, 2, 300));
        frame.set(CAMERA_TEXTURE, mirror, GlMath.identity(), null, 1080, 1920, 400,
                new int[] {0, 0, 1080, 1920});

        replacer.onDrawFrame(frame);

        assertEquals(2, ShadowRecordingGles20.uploads().get(0).width);
    }

    /**
     * A frame further than a second from every mask keeps another clock than the masks, and is
     * drawn with the newest rather than with whichever the numbers put nearest.
     */
    @Test
    public void aFrameFromAnotherClockIsDrawnWithTheNewestMask() {
        replacer.onRendererStarted();
        replacer.setMask(timedMask(3, 1, 5_000_000_000L));
        replacer.setMask(timedMask(2, 2, 5_100_000_000L));
        frame.set(CAMERA_TEXTURE, mirror, GlMath.identity(), null, 1080, 1920, 1_000L,
                new int[] {0, 0, 1080, 1920});

        replacer.onDrawFrame(frame);

        assertEquals(2, ShadowRecordingGles20.uploads().get(0).width);
    }

    /** The mask drawn last is not uploaded again for the next frame that wants it. */
    @Test
    public void aMaskAlreadyInTheTextureIsNotUploadedAgain() {
        replacer.onRendererStarted();
        replacer.setMask(timedMask(3, 1, 100));
        replacer.setMask(timedMask(2, 2, 300));
        frame.set(CAMERA_TEXTURE, mirror, GlMath.identity(), null, 1080, 1920, 120,
                new int[] {0, 0, 1080, 1920});
        replacer.onDrawFrame(frame);
        frame.set(CAMERA_TEXTURE, mirror, GlMath.identity(), null, 1080, 1920, 400,
                new int[] {0, 0, 1080, 1920});
        replacer.onDrawFrame(frame);
        replacer.onDrawFrame(frame);

        List<ShadowRecordingGles20.TextureUpload> uploads = ShadowRecordingGles20.uploads();
        assertEquals("the picture's mask, then the newest once", 2, uploads.size());
        assertEquals(3, uploads.get(0).width);
        assertEquals(2, uploads.get(1).width);
    }

    /**
     * A picture waits for a mask made at its moment or after, when the camera segments for the
     * replacer; with none expected, or masks that say nothing of time, it never waits.
     */
    @Test
    public void aPictureWaitsOnlyForTheCamerasMaskFromItsOwnMoment() {
        assertTrue("nothing segments for it", replacer.hasMaskFor(1_000));

        replacer.setSegmentedByCamera(true);
        assertFalse("no mask yet", replacer.hasMaskFor(1_000));
        replacer.setMask(timedMask(1, 1, 900));
        assertFalse("only one made before it", replacer.hasMaskFor(1_000));
        replacer.setMask(timedMask(1, 1, 1_000));
        assertTrue("one made at its moment", replacer.hasMaskFor(1_000));
        assertTrue("a frame with no time of its own", replacer.hasMaskFor(0));

        replacer.setMask(mask(1, 1, 1f));
        assertTrue("a mask that says nothing of time", replacer.hasMaskFor(5_000));

        replacer.setSegmentedByCamera(false);
        replacer.setMask(timedMask(1, 1, 100));
        assertTrue(replacer.hasMaskFor(5_000));
    }

    /** Stopping forgets the masks kept for pictures, which belong to the frames before it. */
    @Test
    public void stoppingForgetsTheKeptMasks() {
        replacer.setSegmentedByCamera(true);
        replacer.onRendererStarted();
        replacer.setMask(timedMask(1, 1, 1_000));
        assertTrue(replacer.hasMaskFor(1_000));

        replacer.onRendererStopped();

        assertFalse(replacer.hasMaskFor(1_000));
    }

    /** Where a column-major matrix takes a texture coordinate. */
    private static float[] read(float[] matrix, float s, float t) {
        return new float[] {
                matrix[0] * s + matrix[4] * t + matrix[12],
                matrix[1] * s + matrix[5] * t + matrix[13],
        };
    }

    /**
     * An HLG frame, which the library hands only to its own renderers, is replaced from its 2D
     * texture by a program of its own, with the same mask and the same background colour, which
     * the program moves into HLG itself.
     */
    @Test
    public void anHlgFrameIsReplacedFromItsTextureWithTheSameMaskAndColour() {
        replacer.setBackgroundColor(0xFF00FF00);
        replacer.onRendererStarted();
        replacer.setMask(mask(1, 1, 0f));
        replacer.onDrawFrame(frame);
        GlFrame hlg = new GlFrame(new OesTextureProgram());
        hlg.setHlg(77, mirror, GlMath.identity(), null, 1080, 1920, 1_000L,
                new int[] {0, 0, 1080, 1920});

        assertTrue(replacer.onDrawFrame(hlg));

        List<ShadowRecordingGles20.Draw> draws = ShadowRecordingGles20.draws();
        ShadowRecordingGles20.Draw sdr = draws.get(0);
        ShadowRecordingGles20.Draw drawn = draws.get(1);
        assertNotEquals("its own program", sdr.program, drawn.program);
        assertEquals("no external texture", 0, drawn.externalTexture);
        assertArrayEquals(new float[] {0f, 1f, 0f, 1f},
                ShadowRecordingGles20.uniform("uBackgroundColor"), TOLERANCE);
        assertArrayEquals(new float[] {1f}, ShadowRecordingGles20.uniform("uHasMask"), TOLERANCE);
        assertTrue("a library renderer", replacer instanceof HdrFrameRenderer);
    }

    /** A replacer that is only ever handed SDR builds only the programs it always has. */
    @Test
    public void aReplacerNeverHandedHlgBuildsNoHlgProgram() {
        replacer.onRendererStarted();
        replacer.setMask(mask(1, 1, 0f));
        replacer.onDrawFrame(frame);

        replacer.onRendererStopped();

        assertEquals("the replacing and look programs, and no HLG one", 2,
                ShadowRecordingGles20.deletedProgramCount());
    }

    /**
     * A background look draws the camera's own background through it, mixed with the subject by
     * the same mask, from a program of its own, so the replacing one is untouched.
     */
    @Test
    public void aBackgroundLookDrawsTheCamerasOwnBackgroundThroughIt() {
        replacer.onRendererStarted();
        replacer.setMask(mask(2, 1, 0f, 1f));
        replacer.onDrawFrame(frame);
        int replacing = ShadowRecordingGles20.draws().get(0).program;

        Look grey = new Look.Builder().setColorMatrix(ColorMatrix.grayscale())
                .setVignette(0.4f, 0.5f).build();
        replacer.setBackgroundLook(grey);
        assertTrue(replacer.onDrawFrame(frame));

        List<ShadowRecordingGles20.Draw> draws = ShadowRecordingGles20.draws();
        ShadowRecordingGles20.Draw looked = draws.get(draws.size() - 1);
        assertNotEquals("drawn by the look's own program", replacing, looked.program);
        assertArrayEquals("the camera frame through its own matrix", mirror,
                looked.textureMatrix, TOLERANCE);
        assertEquals(CAMERA_TEXTURE, looked.externalTexture);
        assertArrayEquals("mixed by the mask", new float[] {1f},
                ShadowRecordingGles20.uniform("uHasMask"), TOLERANCE);
        assertArrayEquals(new float[] {1080, 1920, LookShader.seed(1_000L), 1},
                ShadowRecordingGles20.uniform("uLookShape"), TOLERANCE);
        assertArrayEquals(new float[] {0.4f, 0.5f, 0f, 2.16f},
                ShadowRecordingGles20.uniform("uLookTexture"), 1e-5f);
        List<ShadowRecordingGles20.TextureUpload> uploads = ShadowRecordingGles20.uploads();
        assertArrayEquals("the grade goes up as a table", LookShader.texels(grey.table()),
                uploads.get(uploads.size() - 1).pixels);
        assertEquals(grey, replacer.getBackgroundLook());
    }

    /** A background look with halation draws the frame's highlight map first, then the look. */
    @Test
    public void aBackgroundLooksHalationDrawsItsMapFirst() {
        replacer.onRendererStarted();
        replacer.setMask(mask(2, 1, 0f, 1f));
        replacer.setBackgroundLook(new Look.Builder().setHalation(1f, 0.02f).build());

        assertTrue(replacer.onDrawFrame(frame));

        List<ShadowRecordingGles20.Draw> draws = ShadowRecordingGles20.draws();
        ShadowRecordingGles20.Draw map = draws.get(draws.size() - 2);
        ShadowRecordingGles20.Draw looked = draws.get(draws.size() - 1);
        assertNotEquals("the map has a framebuffer of its own", 0, map.framebuffer);
        assertArrayEquals(new int[] {0, 0, 135, 240}, map.viewport);
        assertEquals(CAMERA_TEXTURE, map.externalTexture);
        assertEquals(0, looked.framebuffer);
        assertArrayEquals(new int[] {0, 0, 1080, 1920}, looked.viewport);
        assertEquals(1f, ShadowRecordingGles20.uniform("uLookHalation")[0], 0f);
    }

    /** Taking the look away gives the colour or image back, through the replacing program. */
    @Test
    public void clearingTheBackgroundLookGivesTheColourBack() {
        replacer.onRendererStarted();
        replacer.onDrawFrame(frame);
        int replacing = ShadowRecordingGles20.draws().get(0).program;
        replacer.setBackgroundLook(new Look.Builder().setColorMatrix(ColorMatrix.sepia()).build());
        replacer.onDrawFrame(frame);

        replacer.setBackgroundLook(null);
        replacer.setBackgroundColor(0xFF00FF00);
        replacer.onDrawFrame(frame);

        List<ShadowRecordingGles20.Draw> draws = ShadowRecordingGles20.draws();
        assertEquals(replacing, draws.get(draws.size() - 1).program);
        assertArrayEquals(new float[] {0f, 1f, 0f, 1f},
                ShadowRecordingGles20.uniform("uBackgroundColor"), TOLERANCE);
    }

    /** Stopping gives back the look's program and table as well. */
    @Test
    public void stoppingGivesBackTheLooksProgramAndTable() {
        replacer.setBackgroundLook(new Look.Builder().setColorMatrix(ColorMatrix.sepia()).build());
        replacer.onRendererStarted();
        replacer.onDrawFrame(frame);
        List<ShadowRecordingGles20.Draw> draws = ShadowRecordingGles20.draws();
        int program = draws.get(draws.size() - 1).program;
        List<ShadowRecordingGles20.TextureUpload> uploads = ShadowRecordingGles20.uploads();
        int table = uploads.get(uploads.size() - 1).texture;

        replacer.onRendererStopped();

        assertTrue(ShadowRecordingGles20.isProgramDeleted(program));
        assertTrue(ShadowRecordingGles20.isTextureDeleted(table));
    }

    /** A look reads a library mask of another shape cropped to the frame, as the colour does. */
    @Test
    public void aLookCropsALibraryMaskOfAnotherShapeToTheFrame() {
        replacer.onRendererStarted();
        replacer.setBackgroundLook(new Look.Builder().setColorMatrix(ColorMatrix.grayscale())
                .build());
        replacer.setMask(timedMask(4, 3, 1_000L));
        frame.set(CAMERA_TEXTURE, mirror, GlMath.identity(), null, 1000, 1000, 1_000L,
                new int[] {0, 0, 1000, 1000});

        replacer.onDrawFrame(frame);

        float[] reads = ShadowRecordingGles20.uniform("uMaskMatrix");
        assertArrayEquals(new float[] {0.125f, 0f}, read(reads, 0f, 1f), TOLERANCE);
        assertArrayEquals(new float[] {0.875f, 1f}, read(reads, 1f, 0f), TOLERANCE);
    }

    /**
     * An HLG frame is drawn through the look too, from its 2D texture, by a look program of its
     * own, built when the first one comes.
     */
    @Test
    public void anHlgFrameIsDrawnThroughTheLookByItsOwnProgram() {
        Look grey = new Look.Builder().setColorMatrix(ColorMatrix.grayscale()).build();
        replacer.setBackgroundLook(grey);
        replacer.onRendererStarted();
        replacer.setMask(mask(1, 1, 0f));
        replacer.onDrawFrame(frame);
        int sdrLook = ShadowRecordingGles20.draws().get(0).program;
        GlFrame hlg = new GlFrame(new OesTextureProgram());
        hlg.setHlg(77, mirror, GlMath.identity(), null, 1080, 1920, 1_000L,
                new int[] {0, 0, 1080, 1920});

        assertTrue(replacer.onDrawFrame(hlg));

        List<ShadowRecordingGles20.Draw> draws = ShadowRecordingGles20.draws();
        ShadowRecordingGles20.Draw drawn = draws.get(draws.size() - 1);
        assertNotEquals("its own program", sdrLook, drawn.program);
        assertEquals("no external texture", 0, drawn.externalTexture);
        assertArrayEquals("the frame through its own matrix", mirror, drawn.textureMatrix,
                TOLERANCE);
        assertArrayEquals(new float[] {1f}, ShadowRecordingGles20.uniform("uHasMask"), TOLERANCE);
        assertArrayEquals(new float[] {1080, 1920, LookShader.seed(1_000L), 1},
                ShadowRecordingGles20.uniform("uLookShape"), TOLERANCE);

        replacer.onRendererStopped();
        assertTrue("given back on stop", ShadowRecordingGles20.isProgramDeleted(drawn.program));
    }

    /**
     * Where the driver refuses the HLG look program, an HLG frame gets the colour behind the
     * subject, as it would with no look, and SDR frames keep their look.
     */
    @Test
    public void anHlgLookTheDriverRefusesFallsBackToTheColour() {
        replacer.onRendererStarted();
        GlFrame hlg = new GlFrame(new OesTextureProgram());
        hlg.setHlg(77, mirror, GlMath.identity(), null, 1080, 1920, 1_000L,
                new int[] {0, 0, 1080, 1920});
        replacer.onDrawFrame(hlg);
        int hlgReplacing = ShadowRecordingGles20.draws().get(0).program;
        ShadowRecordingGles20.setShadersCompile(false);
        replacer.setBackgroundLook(new Look.Builder().setColorMatrix(ColorMatrix.grayscale())
                .build());

        assertTrue(replacer.onDrawFrame(hlg));

        List<ShadowRecordingGles20.Draw> draws = ShadowRecordingGles20.draws();
        assertEquals("the HLG replacing program", hlgReplacing,
                draws.get(draws.size() - 1).program);
    }

    /** A mask of these confidences, row major, in the native-order floats a model hands over. */
    private static SegmentationMask mask(int width, int height, float... confidences) {
        return new SegmentationMask(floats(confidences), width, height, false);
    }

    /** A mask of this size, all subject, made from a frame taken at this time. */
    private static SegmentationMask timedMask(int width, int height, long timestampNanos) {
        float[] confidences = new float[width * height];
        java.util.Arrays.fill(confidences, 1f);
        return new SegmentationMask(floats(confidences), width, height, false, timestampNanos);
    }

    /** {@link #mask}, made from a mirrored frame. */
    private static SegmentationMask mirroredMask(int width, int height, float... confidences) {
        return new SegmentationMask(floats(confidences), width, height, true);
    }

    /** Confidences as the native-order floats a model hands over. */
    private static ByteBuffer floats(float... confidences) {
        ByteBuffer buffer = ByteBuffer.allocateDirect(confidences.length * Float.BYTES)
                .order(ByteOrder.nativeOrder());
        for (float confidence : confidences) {
            buffer.putFloat(confidence);
        }
        buffer.rewind();
        return buffer;
    }
}
