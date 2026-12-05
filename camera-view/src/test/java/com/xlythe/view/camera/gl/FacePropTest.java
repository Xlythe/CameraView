package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.opengl.Matrix;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.Arrays;
import java.util.Collections;

/**
 * A prop's model, the head poses it is worn on, and where the face geometry camera puts it in a
 * picture: in the middle for a head straight ahead, mirrored as the preview is, and cropped as
 * the picture crops the frame.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class FacePropTest {
    /** How far in front of the camera the head in these tests is, in centimetres. */
    private static final float DISTANCE = 50f;

    /** The face geometry camera's focal length, in clip units across its height. */
    private static final float FOCAL = (float) (1 / Math.tan(Math.toRadians(
            FacePropGeometry.VERTICAL_FIELD_OF_VIEW_DEGREES / 2)));

    private final Bitmap texture = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);

    @Test
    public void aPropKeepsItsOwnCopyOfItsModel() {
        float[] positions = {0, 0, 0, 1, 0, 0, 0, 1, 0};
        FaceProp prop = new FaceProp(positions, new float[] {0, 0, 1, 0, 0, 1},
                new short[] {0, 1, 2}, texture);
        positions[0] = 9f;

        assertEquals(0f, prop.getPositions()[0], 0f);
        assertNotSame(positions, prop.getPositions());
        assertEquals(3, prop.getVertexCount());
        assertEquals(texture, prop.getTexture());
    }

    @Test
    public void aModelThatDoesNotHangTogetherIsRefused() {
        assertThrows("a texture coordinate short", IllegalArgumentException.class,
                () -> new FaceProp(new float[9], new float[4], new short[] {0, 1, 2}, texture));
        assertThrows("a position cut short", IllegalArgumentException.class,
                () -> new FaceProp(new float[8], new float[6], new short[] {0, 1, 2}, texture));
        assertThrows("a triangle of two", IllegalArgumentException.class,
                () -> new FaceProp(new float[9], new float[6], new short[] {0, 1}, texture));
        assertThrows("a vertex that isn't there", IllegalArgumentException.class,
                () -> new FaceProp(new float[9], new float[6], new short[] {0, 1, 3}, texture));
    }

    @Test
    public void indicesAreReadUnsignedSoAModelCanPassThirtyTwoThousandVertices() {
        int vertices = 40_000;
        short last = (short) (vertices - 1);
        FaceProp prop = new FaceProp(new float[vertices * 3], new float[vertices * 2],
                new short[] {0, 1, last}, texture);
        assertEquals(vertices, prop.getVertexCount());
        assertThrows(IllegalArgumentException.class, () -> new FaceProp(new float[9],
                new float[6], new short[] {0, 1, (short) 40_000}, texture));
    }

    @Test
    public void theCanonicalFaceComesOutOfTheModelBundleWithItsShape() {
        FaceTopology topology = FaceMeshFixtures.topology();

        assertTrue(topology.hasPositions());
        assertArrayEquals(new float[] {-1, 1, 0, 1, 1, 0, 1, -1, 0, -1, -1, 0},
                topology.getPositions(), 0f);
    }

    @Test
    public void eachFaceKeepsItsPoseAndAPoseOfTheWrongSizeIsNone() {
        float[] pose = straightAhead();
        TrackedFaces faces = new TrackedFaces(FaceMeshFixtures.topology(),
                Arrays.asList(FaceMeshFixtures.face(1f), FaceMeshFixtures.face(0.5f)), null,
                Arrays.asList(pose, new float[3]), 480, 640, false, 0L);

        assertArrayEquals(pose, faces.getTransforms().get(0), 0f);
        assertEquals("a pose that isn't a 4x4 matrix is none", 0,
                faces.getTransforms().get(1).length);
        TrackedFaces unposed = FaceMeshFixtures.tracked(FaceMeshFixtures.face(1f), 480, 640,
                false, 0L);
        assertEquals(0, unposed.getTransforms().get(0).length);
    }

    @Test
    public void aHeadStraightAheadIsInTheMiddleAtItsDistance() {
        float[] matrix = FacePropGeometry.faceToClip(straightAhead(), faces(480, 640, false),
                480, 640, 1f);
        float[] projected = new float[6];

        FacePropGeometry.project(matrix, new float[] {0, 0, 0, 5, 0, 0}, projected);

        assertEquals(0.5f, projected[0], 1e-4f);
        assertEquals(0.5f, projected[1], 1e-4f);
        assertEquals(DISTANCE, projected[2], 1e-3f);
        // Five centimetres to the subject's left lands to the right, by the camera's optics.
        float expected = 0.5f + FOCAL / (480f / 640f) * 5f / DISTANCE / 2f;
        assertEquals(expected, projected[3], 1e-4f);
        assertEquals(0.5f, projected[4], 1e-4f);
    }

    @Test
    public void upIsUpInThePicture() {
        float[] matrix = FacePropGeometry.faceToClip(straightAhead(), faces(480, 640, false),
                480, 640, 1f);
        float[] projected = new float[3];

        FacePropGeometry.project(matrix, new float[] {0, 5, 0}, projected);

        assertEquals(0.5f - FOCAL * 5f / DISTANCE / 2f, projected[1], 1e-4f);
    }

    @Test
    public void aMirroredFramesPropIsMirroredAsThePreviewIs() {
        float[] matrix = FacePropGeometry.faceToClip(straightAhead(), faces(480, 640, true),
                480, 640, 1f);
        float[] projected = new float[3];

        FacePropGeometry.project(matrix, new float[] {5, 0, 0}, projected);

        float unmirrored = 0.5f + FOCAL / (480f / 640f) * 5f / DISTANCE / 2f;
        assertEquals(1f - unmirrored, projected[0], 1e-4f);
    }

    @Test
    public void aPictureNarrowerThanTheFrameShowsTheMiddleOfItLarger() {
        float[] matrix = FacePropGeometry.faceToClip(straightAhead(), faces(640, 480, false),
                480, 640, 1f);
        float[] projected = new float[3];

        FacePropGeometry.project(matrix, new float[] {5, 0, 0}, projected);

        float inFrame = FOCAL / (640f / 480f) * 5f / DISTANCE;
        float across = (640f / 480f) / (480f / 640f);
        assertEquals(0.5f + inFrame * across / 2f, projected[0], 1e-4f);
    }

    @Test
    public void aPropGrowsAboutTheHeadAsTheMaskComesIn() {
        float[] matrix = FacePropGeometry.faceToClip(straightAhead(), faces(480, 640, false),
                480, 640, 0.5f);
        float[] projected = new float[3];

        FacePropGeometry.project(matrix, new float[] {10, 0, 0}, projected);

        assertEquals(0.5f + FOCAL / (480f / 640f) * 5f / DISTANCE / 2f, projected[0], 1e-4f);
    }

    @Test
    public void somethingBehindTheCameraIsSaidToBe() {
        float[] behind = new float[16];
        Matrix.setIdentityM(behind, 0);
        Matrix.translateM(behind, 0, 0f, 0f, DISTANCE);
        float[] matrix = FacePropGeometry.faceToClip(behind, faces(480, 640, false), 480, 640,
                1f);
        float[] projected = new float[3];

        FacePropGeometry.project(matrix, new float[] {0, 0, 0}, projected);

        assertFalse(projected[2] > 0f);
    }

    /** A head looking straight at the camera from {@link #DISTANCE} in front of it. */
    static float[] straightAhead() {
        float[] pose = new float[16];
        Matrix.setIdentityM(pose, 0);
        Matrix.translateM(pose, 0, 0f, 0f, -DISTANCE);
        return pose;
    }

    private static TrackedFaces faces(int width, int height, boolean mirrored) {
        return new TrackedFaces(FaceMeshFixtures.topology(),
                Collections.singletonList(FaceMeshFixtures.face(1f)), null,
                Collections.singletonList(straightAhead()), width, height, mirrored, 0L);
    }
}
