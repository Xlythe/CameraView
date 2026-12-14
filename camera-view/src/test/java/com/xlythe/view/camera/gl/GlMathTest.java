package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.graphics.Rect;
import android.util.Size;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.ICameraModule;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public final class GlMathTest {
    /** A sensor-oriented 16:9 frame, which is what a camera hands out for a 16:9 preview. */
    private static final Size LANDSCAPE_FRAME = new Size(1920, 1080);

    /** A portrait view of that frame, which is the shape a phone held upright asks for. */
    private static final Size PORTRAIT_OUTPUT = new Size(1080, 1920);

    /** Scales x by two and translates y by three, column-major as GL reads it. */
    private static final float[] SCALE_X_TRANSLATE_Y = {
            2f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 3f, 0f, 1f,
    };

    /** Flips s, which is the mirror a front camera's transform carries. */
    private static final float[] FLIP_S = {
            -1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            1f, 0f, 0f, 1f,
    };

    @Test
    public void identityIsTheOnlyMatrixThatChangesNothing() {
        assertArrayEquals(new float[] {
                1f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f,
                0f, 0f, 1f, 0f,
                0f, 0f, 0f, 1f,
        }, GlMath.identity(), 0f);
    }

    @Test
    public void identityIsAFreshArrayEachTime() {
        float[] first = GlMath.identity();
        first[0] = 7f;
        assertEquals(1f, GlMath.identity()[0], 0f);
    }

    @Test
    public void multiplyingByIdentityLeavesAMatrixAlone() {
        assertArrayEquals(SCALE_X_TRANSLATE_Y,
                GlMath.multiply(SCALE_X_TRANSLATE_Y, GlMath.identity()), 0f);
        assertArrayEquals(SCALE_X_TRANSLATE_Y,
                GlMath.multiply(GlMath.identity(), SCALE_X_TRANSLATE_Y), 0f);
    }

    /**
     * The right matrix acts first, which is the order that matters: a mirror applied before a
     * scale is not the same frame as one applied after, and getting it the wrong way round is how
     * a front camera comes out backwards.
     */
    @Test
    public void multiplyAppliesTheRightMatrixFirst() {
        float[] mirrorThenScale = GlMath.multiply(SCALE_X_TRANSLATE_Y, FLIP_S);
        float[] scaleThenMirror = GlMath.multiply(FLIP_S, SCALE_X_TRANSLATE_Y);

        // Column three is the translation, and it is where the two orders differ: the scale
        // doubles the mirror's translation only when the mirror came first.
        assertEquals(2f, mirrorThenScale[12], 0f);
        assertEquals(1f, scaleThenMirror[12], 0f);
    }

    @Test
    public void multiplyRefusesAMatrixThatIsNotFourByFour() {
        assertThrows(IllegalArgumentException.class,
                () -> GlMath.multiply(new float[9], GlMath.identity()));
        assertThrows(IllegalArgumentException.class,
                () -> GlMath.multiply(GlMath.identity(), new float[0]));
    }

    @Test
    public void multiplyLeavesItsArgumentsAlone() {
        float[] left = GlMath.identity();
        float[] right = SCALE_X_TRANSLATE_Y.clone();
        GlMath.multiply(left, right);
        assertArrayEquals(GlMath.identity(), left, 0f);
        assertArrayEquals(SCALE_X_TRANSLATE_Y, right, 0f);
    }

    @Test
    public void aFrameTheShapeOfItsOutputFillsItExactly() {
        for (GlMath.ScaleType scaleType : GlMath.ScaleType.values()) {
            assertArrayEquals("under " + scaleType,
                    new int[] {0, 0, 1080, 1920},
                    GlMath.viewport(scaleType, PORTRAIT_OUTPUT, PORTRAIT_OUTPUT));
        }
    }

    /**
     * A landscape frame in a portrait output is the ordinary case for a phone, and the one the two
     * scale types disagree about.
     */
    @Test
    public void fillCenterOverscansAndFitCenterLetterboxes() {
        int[] filled = GlMath.viewport(
                GlMath.ScaleType.FILL_CENTER, LANDSCAPE_FRAME, PORTRAIT_OUTPUT);
        // Scaled by 1920/1080 to cover the height, which leaves it wider than the output.
        assertArrayEquals(new int[] {-1166, 0, 3413, 1920}, filled);
        assertTrue("fill center must cover the output", filled[2] >= PORTRAIT_OUTPUT.getWidth());
        assertTrue("fill center must cover the output", filled[3] >= PORTRAIT_OUTPUT.getHeight());

        int[] fitted = GlMath.viewport(
                GlMath.ScaleType.FIT_CENTER, LANDSCAPE_FRAME, PORTRAIT_OUTPUT);
        // Scaled by 1080/1920 to fit the width, which leaves bands above and below.
        assertArrayEquals(new int[] {0, 656, 1080, 608}, fitted);
        assertTrue("fit center must stay inside the output", fitted[2] <= PORTRAIT_OUTPUT.getWidth());
        assertTrue("fit center must stay inside the output", fitted[3] <= PORTRAIT_OUTPUT.getHeight());
    }

    @Test
    public void bothScaleTypesKeepTheFramesAspectRatio() {
        for (GlMath.ScaleType scaleType : GlMath.ScaleType.values()) {
            int[] viewport = GlMath.viewport(scaleType, LANDSCAPE_FRAME, PORTRAIT_OUTPUT);
            assertEquals("under " + scaleType,
                    LANDSCAPE_FRAME.getWidth() / (float) LANDSCAPE_FRAME.getHeight(),
                    viewport[2] / (float) viewport[3], 0.01f);
        }
    }

    /** Within a pixel, because an odd margin cannot be split evenly between two edges. */
    @Test
    public void bothScaleTypesCenterTheFrame() {
        for (GlMath.ScaleType scaleType : GlMath.ScaleType.values()) {
            int[] viewport = GlMath.viewport(scaleType, LANDSCAPE_FRAME, PORTRAIT_OUTPUT);
            int trailingX = PORTRAIT_OUTPUT.getWidth() - (viewport[0] + viewport[2]);
            int trailingY = PORTRAIT_OUTPUT.getHeight() - (viewport[1] + viewport[3]);
            assertTrue("left and right margins differ under " + scaleType,
                    Math.abs(viewport[0] - trailingX) <= 1);
            assertTrue("top and bottom margins differ under " + scaleType,
                    Math.abs(viewport[1] - trailingY) <= 1);
        }
    }

    /** A frame whose size is not known yet gets the whole output, not a zero-sized viewport. */
    @Test
    public void anUnmeasuredFrameTakesTheWholeOutput() {
        assertArrayEquals(new int[] {0, 0, 1080, 1920},
                GlMath.viewport(GlMath.ScaleType.FILL_CENTER, new Size(0, 0), PORTRAIT_OUTPUT));
        assertArrayEquals(new int[] {0, 0, 1080, 1920},
                GlMath.viewport(GlMath.ScaleType.FIT_CENTER, new Size(-1, 100), PORTRAIT_OUTPUT));
        assertArrayEquals(new int[] {0, 0, 1080, 1920},
                GlMath.viewport(GlMath.ScaleType.FIT_CENTER, new Size(100, -1), PORTRAIT_OUTPUT));
    }

    /** An output with no size yet cannot be drawn into, and must not produce a negative one. */
    @Test
    public void anUnmeasuredOutputProducesNothingToDrawInto() {
        assertArrayEquals(new int[] {0, 0, 0, 0},
                GlMath.viewport(GlMath.ScaleType.FILL_CENTER, LANDSCAPE_FRAME, new Size(0, 0)));
        assertArrayEquals(new int[] {0, 0, 0, 0},
                GlMath.viewport(GlMath.ScaleType.FIT_CENTER, LANDSCAPE_FRAME, new Size(-4, -4)));
    }

    /**
     * Four vertices, interleaved as position and texture coordinate, covering all of clip space
     * and all of the texture. Everything else about the frame arrives as the matrix, so a change
     * to this array is a change to every frame the library draws.
     */
    @Test
    public void theQuadCoversClipSpaceAndTheWholeTexture() {
        float[] quad = GlMath.fullFrameQuad();
        assertEquals(16, quad.length);
        for (int vertex = 0; vertex < 4; vertex++) {
            float x = quad[vertex * 4];
            float y = quad[vertex * 4 + 1];
            float s = quad[vertex * 4 + 2];
            float t = quad[vertex * 4 + 3];
            assertEquals("vertex " + vertex + " is not on a corner of clip space", 1f, Math.abs(x), 0f);
            assertEquals("vertex " + vertex + " is not on a corner of clip space", 1f, Math.abs(y), 0f);
            // The texture coordinate of a corner is that corner mapped from [-1, 1] to [0, 1],
            // which is what makes an untransformed draw show the whole frame the right way round.
            assertEquals("vertex " + vertex + " samples the wrong corner", (x + 1f) / 2f, s, 0f);
            assertEquals("vertex " + vertex + " samples the wrong corner", (y + 1f) / 2f, t, 0f);
        }
    }

    @Test
    public void theQuadIsAFreshArrayEachTime() {
        float[] first = GlMath.fullFrameQuad();
        first[0] = 7f;
        assertEquals(-1f, GlMath.fullFrameQuad()[0], 0f);
    }

    /** The vertical flip a SurfaceTexture puts in front of every matrix it reports. */
    private static final float[] FLIP_T = {
            1f, 0f, 0f, 0f,
            0f, -1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f,
    };

    /** A SurfaceTexture's quarter turn, as it composes one for a rotated buffer. */
    private static final float[] ROTATE_90 = {
            0f, 1f, 0f, 0f,
            -1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f,
            1f, 0f, 0f, 1f,
    };

    /**
     * The half-texel crop a SurfaceTexture applies to a filtered 1280 by 720 buffer. It scales
     * each axis about the centre by a positive amount, which is the only thing the camera's
     * request is read back through.
     */
    private static final float[] HALF_TEXEL_CROP = {
            1f - 1f / 1280f, 0f, 0f, 0f,
            0f, 1f - 1f / 720f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0.5f / 1280f, 0.5f / 720f, 0f, 1f,
    };

    /** How far a point read through {@link #HALF_TEXEL_CROP} may land from one read without it. */
    private static final float CROP_TOLERANCE = 1f / 700f;

    /** Points in a frame as it is shown, none of them on an axis a mirror or a turn would fix. */
    private static final float[][] SHOWN_POINTS = {
            {0.1f, 0.2f}, {0.8f, 0.15f}, {0.3f, 0.9f}, {0.65f, 0.55f},
    };

    /**
     * Every request a camera can make of a SurfaceTexture is removed, leaving the flip and the
     * crop the SurfaceTexture adds - which draws the buffer exactly as the camera wrote it.
     */
    @Test
    public void everyCameraRequestComesBackOut() {
        float[] expected = GlMath.multiply(FLIP_T, HALF_TEXEL_CROP);
        for (int flags = 0; flags < 8; flags++) {
            float[] reported = surfaceTextureMatrix(flags);
            assertArrayEquals("for request flags " + flags, expected,
                    GlMath.withoutCameraTransform(reported), 1e-6f);
        }
    }

    @Test
    public void readingTheRequestLeavesTheMatrixAlone() {
        float[] reported = surfaceTextureMatrix(cameraRequest(90, true));
        float[] copy = reported.clone();
        GlMath.withoutCameraTransform(reported);
        assertArrayEquals(copy, reported, 0f);
    }

    @Test
    public void readingTheRequestRefusesAMatrixThatIsNotFourByFour() {
        assertThrows(IllegalArgumentException.class,
                () -> GlMath.withoutCameraTransform(new float[9]));
    }

    /** Across what is shown, which is across the stored frame's rows once it is turned to show. */
    @Test
    public void theDisplayMirrorFlipsWhicheverAxisIsShownLeftToRight() {
        float[] acrossColumns = {
                -1f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f,
                0f, 0f, 1f, 0f,
                1f, 0f, 0f, 1f,
        };
        assertArrayEquals(acrossColumns, GlMath.displayMirror(0), 0f);
        assertArrayEquals(acrossColumns, GlMath.displayMirror(180), 0f);
        assertArrayEquals(FLIP_T, GlMath.displayMirror(90), 0f);
        assertArrayEquals(FLIP_T, GlMath.displayMirror(270), 0f);
    }

    /**
     * The claim the recording rests on, for every sensor orientation, display rotation and lens:
     * a back recording drawn through GL shows every point where the camera's own recording would
     * have, and a front one shows it mirrored left to right, as its preview does.
     *
     * <p>The camera's own recording is the reference because it is what an encoder has always
     * been given: the buffer as the sensor wrote it, tagged with the turn that shows it upright.
     * Its preview differs from it by the mirror alone.</p>
     */
    @Test
    public void aRecordingIsShownAsTheCameraWroteItMirroredOnlyAtTheFront() {
        int[] angles = {0, 90, 180, 270};
        for (boolean front : new boolean[] {false, true}) {
            for (int sensor : angles) {
                for (int display : angles) {
                    int tag = ICameraModule.getRelativeImageOrientation(
                            display, sensor, front, false);
                    float[] drawn = GlMath.recordingMatrix(
                            surfaceTextureMatrix(cameraRequest(sensor, front)), tag, front);
                    for (float[] shown : SHOWN_POINTS) {
                        float[] expected = unturn(front ? mirror(shown) : shown, tag);
                        float[] actual = readThrough(drawn, unturn(shown, tag));
                        String where = (front ? "front" : "back") + " sensor " + sensor
                                + " display " + display + " at " + shown[0] + "," + shown[1];
                        assertEquals(where, expected[0], actual[0], CROP_TOLERANCE);
                        assertEquals(where, expected[1], actual[1], CROP_TOLERANCE);
                    }
                }
            }
        }
    }

    @Test
    public void anUnmirroredRecordingIsDrawnAsTheCameraWroteIt() {
        float[] reported = surfaceTextureMatrix(cameraRequest(270, false));
        assertArrayEquals(GlMath.withoutCameraTransform(reported),
                GlMath.recordingMatrix(reported, 90, false), 0f);
    }

    /**
     * A recording carried on to another camera keeps the tag it started with, so that camera's
     * frames are turned to it: every point is shown where that camera's own recording would have
     * shown it, mirrored at the front as its preview is - for every tag, every way the next
     * camera's sensor can be mounted, and every display rotation the tag was worked out at.
     */
    @Test
    public void aCarriedRecordingShowsTheNextCameraAsItsOwnRecordingWould() {
        int[] angles = {0, 90, 180, 270};
        for (int fileTag : angles) {
            for (boolean front : new boolean[] {false, true}) {
                for (int sensor : angles) {
                    for (int display : angles) {
                        int cameraTag = ICameraModule.getRelativeImageOrientation(
                                display, sensor, front, false);
                        float[] drawn = GlMath.carriedRecordingMatrix(
                                surfaceTextureMatrix(cameraRequest(sensor, front)),
                                fileTag, cameraTag, front);
                        for (float[] shown : SHOWN_POINTS) {
                            float[] expected = unturn(front ? mirror(shown) : shown, cameraTag);
                            float[] actual = readThrough(drawn, unturn(shown, fileTag));
                            String where = "tag " + fileTag + (front ? " front" : " back")
                                    + " sensor " + sensor + " display " + display + " at "
                                    + shown[0] + "," + shown[1];
                            assertEquals(where, expected[0], actual[0], CROP_TOLERANCE);
                            assertEquals(where, expected[1], actual[1], CROP_TOLERANCE);
                        }
                    }
                }
            }
        }
    }

    /** Carried on to a camera that would have tagged it the same, a recording is drawn as one. */
    @Test
    public void aRecordingCarriedAtItsOwnTagIsDrawnAsItWasStarted() {
        int[] angles = {0, 90, 180, 270};
        for (boolean front : new boolean[] {false, true}) {
            for (int sensor : angles) {
                float[] reported = surfaceTextureMatrix(cameraRequest(sensor, front));
                for (int tag : angles) {
                    assertArrayEquals((front ? "front" : "back") + " sensor " + sensor
                                    + " tag " + tag,
                            GlMath.recordingMatrix(reported, tag, front),
                            GlMath.carriedRecordingMatrix(reported, tag, tag, front), 1e-6f);
                }
            }
        }
    }

    /**
     * The next camera's frame is cut to the file's shape as the file shows it: nothing where the
     * shapes match, and the middle of it where the camera writes another shape or the turn
     * between the two tags stands it on end.
     */
    @Test
    public void aCarriedRecordingKeepsTheMiddleOfAFrameOfAnotherShape() {
        Size wide = new Size(1920, 1080);
        assertTrue("the same shape at a tag half a turn away",
                GlMath.isIdentity(GlMath.carriedCrop(wide, wide, null, 90, 270)));
        assertTrue("the same shape at a smaller size",
                GlMath.isIdentity(GlMath.carriedCrop(wide, new Size(1280, 720), null, 90, 90)));
        assertArrayEquals("a 4:3 frame loses its top and bottom",
                GlMath.centerCrop(1f, 0.75f),
                GlMath.carriedCrop(wide, new Size(1440, 1080), null, 90, 270), 1e-6f);
        assertArrayEquals("a frame stood on end by a quarter turn keeps its middle band",
                GlMath.centerCrop(1f, (9f / 16f) / (16f / 9f)),
                GlMath.carriedCrop(wide, wide, null, 90, 180), 1e-6f);
        assertArrayEquals("counted the other way round, the same",
                GlMath.centerCrop(1f, (9f / 16f) / (16f / 9f)),
                GlMath.carriedCrop(wide, wide, null, 180, 90), 1e-6f);
        assertArrayEquals("a file taller than the frame loses the frame's sides",
                GlMath.centerCrop((9f / 16f) / (16f / 9f), 1f),
                GlMath.carriedCrop(new Size(1080, 1920), wide, null, 0, 0), 1e-6f);
    }

    /**
     * A cut taken from the corner of a camera's frame is moved to the middle of what the camera
     * kept, unturned and unresized, and a cut already there stays put, whichever way it is turned.
     */
    @Test
    public void aCutIsMovedToTheMiddleOfTheFrame() {
        float[] flip = {1, 0, 0, 0, 0, -1, 0, 0, 0, 0, 1, 0, 0, 1, 0, 1};
        float[] top = {1, 0, 0, 0, 0, -0.8f, 0, 0, 0, 0, 1, 0, 0, 1, 0, 1};
        GlMath.centerOnFrame(top, flip);
        assertArrayEquals(new float[] {1, 0, 0, 0, 0, -0.8f, 0, 0, 0, 0, 1, 0, 0, 0.9f, 0, 1},
                top, 1e-6f);

        float[] middle = {1, 0, 0, 0, 0, -0.8f, 0, 0, 0, 0, 1, 0, 0, 0.9f, 0, 1};
        GlMath.centerOnFrame(middle, flip);
        assertArrayEquals(new float[] {1, 0, 0, 0, 0, -0.8f, 0, 0, 0, 0, 1, 0, 0, 0.9f, 0, 1},
                middle, 1e-6f);

        float[] turned = {0, 0.8f, 0, 0, -1, 0, 0, 0, 0, 0, 1, 0, 1, 0, 0, 1};
        GlMath.centerOnFrame(turned, flip);
        assertArrayEquals(new float[] {0, 0.8f, 0, 0, -1, 0, 0, 0, 0, 0, 1, 0, 1, 0.1f, 0, 1},
                turned, 1e-6f);

        // A camera that kept the middle 90% of its buffer, and a cut from that part's corner.
        float[] kept = {0.9f, 0, 0, 0, 0, -0.9f, 0, 0, 0, 0, 1, 0, 0.05f, 0.95f, 0, 1};
        float[] cornerOfKept = {0.9f, 0, 0, 0, 0, -0.72f, 0, 0, 0, 0, 1, 0, 0.05f, 0.95f, 0, 1};
        GlMath.centerOnFrame(cornerOfKept, kept);
        assertArrayEquals(new float[] {0.9f, 0, 0, 0, 0, -0.72f, 0, 0, 0, 0, 1, 0, 0.05f, 0.86f,
                0, 1}, cornerOfKept, 1e-6f);
    }

    /**
     * Where the preview shows only part of the next camera's frame, that part is drawn, as on the
     * camera the recording started on, and cut further about its centre only where its shape is
     * not the file's.
     */
    @Test
    public void aCarriedRecordingKeepsWhatThePreviewShows() {
        Size wide = new Size(1920, 1080);
        Rect shown = new Rect(24, 108, 1896, 972);
        assertArrayEquals("1872x864 of a 1920x1080 frame, into a file of that shape",
                GlMath.centerCrop(1872f / 1920, 864f / 1080),
                GlMath.carriedCrop(new Size(1872, 864), wide, shown, 90, 270), 1e-6f);
        assertArrayEquals("a smaller file of that shape scales the same part",
                GlMath.centerCrop(1872f / 1920, 864f / 1080),
                GlMath.carriedCrop(new Size(936, 432), wide, shown, 90, 90), 1e-6f);
        assertArrayEquals("stood on end by a quarter turn, its sides swap as the file lies",
                GlMath.centerCrop(864f / 1080, 1872f / 1920),
                GlMath.carriedCrop(new Size(864, 1872), wide, shown, 90, 180), 1e-6f);
        Size screen = new Size(2400, 1080);
        Rect shownOfScreen = new Rect(30, 0, 2370, 1080);
        assertArrayEquals("2340x1080 of a 20:9 frame, into a 16:9 file, keeps its middle 1920",
                GlMath.centerCrop(1920f / 2400, 1f),
                GlMath.carriedCrop(wide, screen, shownOfScreen, 90, 270), 1e-6f);
        assertArrayEquals("and into a 5:2 file, all of the part's width and 936 of its rows",
                GlMath.centerCrop(2340f / 2400, 936f / 1080),
                GlMath.carriedCrop(new Size(2500, 1000), screen, shownOfScreen, 90, 270), 1e-6f);
    }

    /** A frame a moment old on a phone that has slept for fifteen minutes since it booted. */
    @Test
    public void aTimestampIsOnWhicheverClockItIsNearer() {
        long monotonicNow = 5_000_000_000L;
        long realtimeNow = 905_000_000_000L;
        assertFalse(GlMath.isOnRealtimeClock(4_990_000_000L, monotonicNow, realtimeNow));
        assertTrue(GlMath.isOnRealtimeClock(904_990_000_000L, monotonicNow, realtimeNow));
    }

    /** A phone that has never slept has one clock, and nothing to move. */
    @Test
    public void clocksThatAgreeAreTakenAsMonotonic() {
        assertFalse(GlMath.isOnRealtimeClock(4_990_000_000L, 5_000_000_000L, 5_000_000_000L));
    }

    /** Every display rotation, and every way a sensor can be mounted. */
    private static final int[] ANGLES = {0, 90, 180, 270};

    /** A quarter turn clockwise, as shown, sends the left edge to the top. */
    @Test
    public void aQuarterTurnAsShownSendsTheLeftEdgeToTheTop() {
        float[] turned = GlMath.asShown(90, false);
        assertPoint(new float[] {0.5f, 1f}, apply(turned, new float[] {0f, 0.5f}));
        assertPoint(new float[] {1f, 0.5f}, apply(turned, new float[] {0.5f, 1f}));
    }

    @Test
    public void turningAsShownComesBackRoundAfterFourQuarterTurns() {
        float[] full = GlMath.identity();
        for (int i = 0; i < 4; i++) {
            full = GlMath.multiply(GlMath.asShown(90, false), full);
        }
        assertTrue(GlMath.isIdentity(full));
        assertArrayEquals(GlMath.asShown(180, false),
                GlMath.multiply(GlMath.asShown(90, false), GlMath.asShown(90, false)), 1e-6f);
        assertTrue(GlMath.isIdentity(GlMath.asShown(0, false)));
    }

    /** The mirror comes after the turn, across the picture as it is shown. */
    @Test
    public void aMirroredPictureIsMirroredAfterItIsTurned() {
        float[] shown = GlMath.asShown(90, true);
        // The left edge goes to the top, and then the top's left end goes to its right end.
        assertPoint(new float[] {0.75f, 1f}, apply(shown, new float[] {0f, 0.25f}));
    }

    @Test
    public void anInverseUndoesWhatItInverts() {
        float[] crop = HALF_TEXEL_CROP;
        assertTrue(GlMath.isIdentity(GlMath.multiply(GlMath.invertAffine(crop), crop)));
        float[] request = surfaceTextureMatrix(cameraRequest(270, true));
        assertTrue(GlMath.isIdentity(GlMath.multiply(request, GlMath.invertAffine(request))));
    }

    @Test
    public void aMatrixThatFlattensTheFrameHasNoInverse() {
        float[] flat = GlMath.identity();
        flat[5] = 0f;
        assertThrows(IllegalArgumentException.class, () -> GlMath.invertAffine(flat));
    }

    @Test
    public void onlyTheIdentityCountsAsTheIdentity() {
        assertTrue(GlMath.isIdentity(GlMath.identity()));
        assertFalse(GlMath.isIdentity(FLIP_S));
        assertFalse(GlMath.isIdentity(HALF_TEXEL_CROP));
    }

    /**
     * A Camera2 preview holds the frame turned upright for the device and is turned the rest of
     * the way by its view, which turns it back by the display's rotation and mirrors nothing - the
     * camera already mirrored it. Worked out from the preview's own matrix, that is what comes
     * out, for every sensor, display rotation and lens.
     */
    @Test
    public void aPreviewIsShownTurnedBackByTheDisplay() {
        for (boolean front : new boolean[] {false, true}) {
            for (int sensor : ANGLES) {
                for (int display : ANGLES) {
                    int shownRotation = ICameraModule.getRelativeImageOrientation(
                            display, sensor, front, false);
                    float[] preview = surfaceTextureMatrix(cameraRequest(sensor, front));
                    float[] asShown = GlMath.outputAsShown(
                            GlMath.outputToBuffer(preview, preview), shownRotation, front);
                    assertArrayEquals((front ? "front" : "back") + " sensor " + sensor
                                    + " display " + display,
                            GlMath.asShown((360 - display) % 360, false), asShown, 1e-6f);
                }
            }
        }
    }

    /** A recording is shown turned by its tag, and has already been mirrored on the way in. */
    @Test
    public void aRecordingIsShownTurnedByItsTag() {
        for (boolean front : new boolean[] {false, true}) {
            for (int sensor : ANGLES) {
                for (int display : ANGLES) {
                    int tag = ICameraModule.getRelativeImageOrientation(
                            display, sensor, front, false);
                    float[] reported = surfaceTextureMatrix(cameraRequest(sensor, front));
                    float[] recording = GlMath.recordingMatrix(reported, tag, front);
                    assertArrayEquals((front ? "front" : "back") + " sensor " + sensor
                                    + " display " + display,
                            GlMath.asShown(tag, false),
                            GlMath.outputAsShown(GlMath.outputToBuffer(recording, reported),
                                    tag, front),
                            1e-6f);
                }
            }
        }
    }

    /**
     * A picture drawn upright needs nothing done to it to be shown, and shows every point of the
     * buffer where the camera's own recording would, mirrored at the front.
     */
    @Test
    public void anUprightPictureIsShownAsItIsDrawn() {
        for (boolean front : new boolean[] {false, true}) {
            for (int sensor : ANGLES) {
                for (int display : ANGLES) {
                    int rotation = ICameraModule.getRelativeImageOrientation(
                            display, sensor, front, false);
                    float[] reported = surfaceTextureMatrix(cameraRequest(sensor, front));
                    float[] upright = GlMath.uprightMatrix(reported, rotation, front);
                    String where = (front ? "front" : "back") + " sensor " + sensor
                            + " display " + display;
                    assertTrue(where, GlMath.isIdentity(GlMath.outputAsShown(
                            GlMath.outputToBuffer(upright, reported), rotation, front)));
                    for (float[] shown : SHOWN_POINTS) {
                        float[] expected = unturn(front ? mirror(shown) : shown, rotation);
                        float[] actual = readThrough(upright, shown);
                        assertEquals(where, expected[0], actual[0], CROP_TOLERANCE);
                        assertEquals(where, expected[1], actual[1], CROP_TOLERANCE);
                    }
                }
            }
        }
    }

    /**
     * The preview's buffer is wide and holds a frame that is shown tall, so a renderer draws it
     * tall: the same pixels, the other way round.
     */
    @Test
    public void aSqueezedPreviewIsDrawnInTheShapeItIsShown() {
        float[] preview = surfaceTextureMatrix(cameraRequest(90, false));
        float[] toBuffer = GlMath.outputToBuffer(preview, preview);
        Size buffer = new Size(1280, 720);

        assertEquals(new Size(720, 1280), GlMath.shownSize(toBuffer, buffer, buffer, 90));
        assertEquals(new Size(1280, 720), GlMath.shownSize(toBuffer, buffer, buffer, 0));
    }

    /** A recording in the sensor's orientation is drawn at its own pixels, turned with its tag. */
    @Test
    public void aRecordingIsDrawnAtItsOwnSizeTurned() {
        float[] reported = surfaceTextureMatrix(cameraRequest(90, false));
        float[] toBuffer = GlMath.outputToBuffer(
                GlMath.recordingMatrix(reported, 90, false), reported);

        assertEquals(new Size(1080, 1920), GlMath.shownSize(
                toBuffer, new Size(1280, 720), new Size(1920, 1080), 90));
        assertEquals(new Size(1920, 1080), GlMath.shownSize(
                toBuffer, new Size(1280, 720), new Size(1920, 1080), 180));
    }

    /**
     * An output that reads a tall part of a wide buffer is shown tall even without a turn, which
     * is what a view port cut to a portrait screen does.
     */
    @Test
    public void theShapeShownIsThePartOfTheBufferThatIsRead() {
        float[] reported = surfaceTextureMatrix(0);
        float[] tallCrop = GlMath.multiply(reported, new float[] {
                0.25f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f,
                0f, 0f, 1f, 0f,
                0.375f, 0f, 0f, 1f,
        });
        float[] toBuffer = GlMath.outputToBuffer(tallCrop, reported);

        assertEquals(new Size(1080, 1920), GlMath.shownSize(
                toBuffer, new Size(1920, 1080), new Size(1920, 1080), 0));
        assertTrue("a crop is not a turn", GlMath.isIdentity(
                GlMath.outputAsShown(toBuffer, 0, false)));
    }

    /** A centre crop reads the middle of the frame into the whole output. */
    @Test
    public void aCenterCropReadsTheMiddleOfTheFrame() {
        float[] crop = GlMath.centerCrop(0.25f, 0.5f);

        assertPoint(new float[] {0.375f, 0.25f}, apply(crop, new float[] {0f, 0f}));
        assertPoint(new float[] {0.625f, 0.75f}, apply(crop, new float[] {1f, 1f}));
        assertPoint(new float[] {0.5f, 0.5f}, apply(crop, new float[] {0.5f, 0.5f}));
        assertTrue("keeping it all is no crop", GlMath.isIdentity(GlMath.centerCrop(1f, 1f)));
    }

    /**
     * A recording cut to a landscape view while the device is upright, as on a TV, is drawn at
     * the view's shape: a tall slice of the wide buffer, shown wide once the tag turns it, and
     * turned and mirrored as the whole recording is.
     */
    @Test
    public void aCroppedRecordingIsDrawnAtTheViewsShape() {
        for (boolean front : new boolean[] {false, true}) {
            int sensor = front ? 270 : 90;
            int tag = ICameraModule.getRelativeImageOrientation(0, sensor, front, false);
            float[] reported = surfaceTextureMatrix(cameraRequest(sensor, front));
            float[] recording = GlMath.multiply(GlMath.recordingMatrix(reported, tag, front),
                    GlMath.centerCrop(404f / 1280f, 1f));
            float[] toBuffer = GlMath.outputToBuffer(recording, reported);

            assertEquals(new Size(720, 404), GlMath.shownSize(
                    toBuffer, new Size(1280, 720), new Size(404, 720), tag));
            assertArrayEquals("a crop is not a turn", GlMath.asShown(tag, false),
                    GlMath.outputAsShown(toBuffer, tag, front), 1e-6f);
        }
    }

    @NonNull
    private static float[] apply(@NonNull float[] matrix, @NonNull float[] point) {
        return new float[] {
                matrix[0] * point[0] + matrix[4] * point[1] + matrix[12],
                matrix[1] * point[0] + matrix[5] * point[1] + matrix[13],
        };
    }

    /** A pinhole in the middle of a buffer, a quarter wider than it is tall, with no skew. */
    private static final float[] CENTRED_LENS = {0.8f, 1.4f, 0.5f, 0.5f, 0f};

    /** A pinhole off the middle and sheared, which every term of a projection has to carry. */
    private static final float[] SKEWED_LENS = {0.75f, 1.3f, 0.47f, 0.53f, 0.02f};

    /**
     * The request a camera makes is the one the camera service composes for its sensor and lens,
     * so a frame given it is drawn exactly as one straight from the camera.
     */
    @Test
    public void theCameraRequestIsTheOneTheCameraServiceMakes() {
        for (int orientation = 0; orientation < 360; orientation += 90) {
            for (boolean front : new boolean[] {false, true}) {
                assertArrayEquals(orientation + (front ? " front" : " back"),
                        surfaceTextureMatrix(cameraRequest(orientation, front)),
                        GlMath.multiply(GlMath.multiply(FLIP_T, HALF_TEXEL_CROP),
                                GlMath.cameraRequest(orientation, front)), 1e-6f);
            }
        }
    }

    /** A back camera's request turns the buffer upright, the reverse of how it is shown. */
    @Test
    public void aBackCamerasRequestUndoesHowItsBufferIsShown() {
        for (int orientation = 0; orientation < 360; orientation += 90) {
            assertArrayEquals("at " + orientation,
                    GlMath.invertAffine(GlMath.asShown(orientation, false)),
                    GlMath.cameraRequest(orientation, false), 1e-6f);
        }
        assertArrayEquals("a whole turn is no turn", GlMath.cameraRequest(0, false),
                GlMath.cameraRequest(360, false), 0f);
    }

    /** A point in front of the lens lands where the pinhole says, in the frame's clip space. */
    @Test
    public void aPointLandsWhereThePinholeSays() {
        float[] projection = GlMath.projection(SKEWED_LENS, GlMath.identity(), 0.1f, 100f);
        float x = 0.3f;
        float y = -0.2f;
        float z = -2f;
        float[] ndc = project(projection, x, y, z);
        // Measured from the top left as the camera wrote it, then counted up from the bottom.
        float right = SKEWED_LENS[0] * x / -z - SKEWED_LENS[4] * y / -z + SKEWED_LENS[2];
        float down = -SKEWED_LENS[1] * y / -z + SKEWED_LENS[3];
        assertEquals(right * 2f - 1f, ndc[0], 1e-5f);
        assertEquals((1f - down) * 2f - 1f, ndc[1], 1e-5f);
    }

    /** The optical axis meets the frame at the principal point, whatever the distance. */
    @Test
    public void theOpticalAxisMeetsThePrincipalPoint() {
        float[] projection = GlMath.projection(CENTRED_LENS, GlMath.identity(), 0.1f, 100f);
        for (float distance : new float[] {0.5f, 3f, 40f}) {
            float[] ndc = project(projection, 0f, 0f, -distance);
            assertEquals(0f, ndc[0], 1e-6f);
            assertEquals(0f, ndc[1], 1e-6f);
        }
    }

    /**
     * Through an output that turns the buffer, a point lands where the output shows the part of
     * the buffer the point is seen in.
     */
    @Test
    public void aTurnedOutputShowsThePointWhereItShowsThatPartOfTheBuffer() {
        float[] outputToBuffer = GlMath.cameraRequest(90, false);
        float[] projection = GlMath.projection(SKEWED_LENS, outputToBuffer, 0.1f, 100f);
        float[] ndc = project(projection, 0.25f, 0.4f, -1.5f);
        float[] direct = project(
                GlMath.projection(SKEWED_LENS, GlMath.identity(), 0.1f, 100f), 0.25f, 0.4f, -1.5f);
        float[] buffer = {(direct[0] + 1f) / 2f, (direct[1] + 1f) / 2f};
        float[] output = {(ndc[0] + 1f) / 2f, (ndc[1] + 1f) / 2f};
        assertPoint(buffer, readBy(outputToBuffer, output));
    }

    /** The near plane is at the front of the depth range and the far plane at the back. */
    @Test
    public void theClippingPlanesBoundTheDepthRange() {
        float[] projection = GlMath.projection(CENTRED_LENS, GlMath.identity(), 0.5f, 20f);
        assertEquals(-1f, project(projection, 0f, 0f, -0.5f)[2], 1e-5f);
        assertEquals(1f, project(projection, 0f, 0f, -20f)[2], 1e-5f);
    }

    @Test
    public void aProjectionNeedsPlanesInFrontAndInOrder() {
        assertThrows(IllegalArgumentException.class,
                () -> GlMath.projection(CENTRED_LENS, GlMath.identity(), 0f, 10f));
        assertThrows(IllegalArgumentException.class,
                () -> GlMath.projection(CENTRED_LENS, GlMath.identity(), 2f, 1f));
        assertThrows(IllegalArgumentException.class,
                () -> GlMath.projection(CENTRED_LENS, GlMath.identity(), Float.NaN, 1f));
    }

    @Test
    public void aProjectionNeedsALens() {
        assertThrows(IllegalArgumentException.class,
                () -> GlMath.projection(new float[4], GlMath.identity(), 0.1f, 10f));
        assertThrows(IllegalArgumentException.class, () -> GlMath.projection(
                new float[] {0f, 1f, 0.5f, 0.5f, 0f}, GlMath.identity(), 0.1f, 10f));
        assertThrows(IllegalArgumentException.class, () -> GlMath.projection(
                new float[] {1f, -1f, 0.5f, 0.5f, 0f}, GlMath.identity(), 0.1f, 10f));
    }

    /** A ray cast through a point of the buffer projects back onto that point. */
    @Test
    public void aRayThroughTheBufferProjectsBackOntoIt() {
        float[] projection = GlMath.projection(SKEWED_LENS, GlMath.identity(), 0.1f, 100f);
        float s = 0.31f;
        float t = 0.72f;
        float[] ray = GlMath.bufferRay(SKEWED_LENS, s, t);
        assertEquals(-1f, ray[2], 0f);
        for (float distance : new float[] {0.7f, 4f}) {
            float[] ndc = project(projection, ray[0] * distance, ray[1] * distance, -distance);
            assertEquals(s, (ndc[0] + 1f) / 2f, 1e-5f);
            assertEquals(t, (ndc[1] + 1f) / 2f, 1e-5f);
        }
    }

    /** Clip space to normalized device coordinates, as GL divides by w. */
    @NonNull
    private static float[] project(@NonNull float[] projection, float x, float y, float z) {
        float[] clip = new float[4];
        float[] point = {x, y, z, 1f};
        for (int row = 0; row < 4; row++) {
            for (int column = 0; column < 4; column++) {
                clip[row] += projection[column * 4 + row] * point[column];
            }
        }
        assertTrue("a point in front of the camera has a positive w", clip[3] > 0f);
        return new float[] {clip[0] / clip[3], clip[1] / clip[3], clip[2] / clip[3]};
    }

    /** Where a matrix that moves and turns texture coordinates takes a point. */
    @NonNull
    private static float[] readBy(@NonNull float[] matrix, @NonNull float[] point) {
        return new float[] {
                matrix[0] * point[0] + matrix[4] * point[1] + matrix[12],
                matrix[1] * point[0] + matrix[5] * point[1] + matrix[13],
        };
    }

    private static void assertPoint(@NonNull float[] expected, @NonNull float[] actual) {
        assertEquals(expected[0], actual[0], 1e-6f);
        assertEquals(expected[1], actual[1], 1e-6f);
    }

    /**
     * The request a camera makes of an output for its sensor orientation and lens, as the camera
     * service composes it: a turn for the sensor, and a flip before it at the front.
     *
     * @return the flags, as 1 for a horizontal flip, 2 for a vertical one and 4 for a quarter turn
     */
    private static int cameraRequest(int sensorOrientation, boolean front) {
        int flipH = 1;
        int rotate180 = 3;
        int rotate90 = 4;
        int rotate270 = rotate180 | rotate90;
        int turn;
        switch (sensorOrientation) {
            case 90:
                turn = front ? rotate270 : rotate90;
                break;
            case 180:
                turn = rotate180;
                break;
            case 270:
                turn = front ? rotate90 : rotate270;
                break;
            default:
                turn = 0;
                break;
        }
        return front ? flipH ^ turn : turn;
    }

    /**
     * What a SurfaceTexture reports for a buffer carrying these request flags, composed the way
     * it composes them: the request, then the crop, then its own vertical flip.
     */
    @NonNull
    private static float[] surfaceTextureMatrix(int flags) {
        float[] request = GlMath.identity();
        if ((flags & 1) != 0) {
            request = GlMath.multiply(request, FLIP_S);
        }
        if ((flags & 2) != 0) {
            request = GlMath.multiply(request, FLIP_T);
        }
        if ((flags & 4) != 0) {
            request = GlMath.multiply(request, ROTATE_90);
        }
        return GlMath.multiply(FLIP_T, GlMath.multiply(HALF_TEXEL_CROP, request));
    }

    /**
     * Where in the camera's buffer the encoder's frame shows a point, given the matrix it was
     * drawn with. Both frames are rows from the top; the output's GL coordinate counts from the
     * bottom, and a camera texture's from its first row.
     */
    @NonNull
    private static float[] readThrough(@NonNull float[] matrix, @NonNull float[] stored) {
        float s = stored[0];
        float t = 1f - stored[1];
        return new float[] {
                matrix[0] * s + matrix[4] * t + matrix[12],
                matrix[1] * s + matrix[5] * t + matrix[13],
        };
    }

    /** Where a point that is shown here is stored, in a frame turned clockwise to be shown. */
    @NonNull
    private static float[] unturn(@NonNull float[] shown, int clockwiseDegrees) {
        float[] point = shown;
        for (int turned = 0; turned < clockwiseDegrees; turned += 90) {
            point = new float[] {point[1], 1f - point[0]};
        }
        return point;
    }

    @NonNull
    private static float[] mirror(@NonNull float[] shown) {
        return new float[] {1f - shown[0], shown[1]};
    }

    @Test
    public void aQuarterTurnIsOneOfTheFourTurns() {
        assertEquals(0, GlMath.quarterTurn(0));
        assertEquals(90, GlMath.quarterTurn(90));
        assertEquals(180, GlMath.quarterTurn(180));
        assertEquals(270, GlMath.quarterTurn(270));
        assertEquals("a whole turn more", 90, GlMath.quarterTurn(450));
        assertEquals("counted the other way", 270, GlMath.quarterTurn(-90));
        assertEquals("not a quarter turn at all", 0, GlMath.quarterTurn(45));
    }
}
