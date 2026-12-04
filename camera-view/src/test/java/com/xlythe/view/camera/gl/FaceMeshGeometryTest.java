package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Arrays;

/**
 * Where a face's mesh lands on a picture, and which of its triangles are drawn in which order:
 * the analysis frame cropped to the picture's shape about the shared centre, mirrored where the
 * preview is, triangles turned away left out and the rest drawn furthest first.
 */
public class FaceMeshGeometryTest {
    private static final float TOLERANCE = 1e-5f;

    @Test
    public void aFrameOfThePicturesShapeMapsStraightAcross() {
        FaceMeshGeometry geometry = layOut(FaceMeshFixtures.face(1f), 360, 640, false, 1080,
                1920);

        assertPoint(geometry, 0, 0.25f, 0.25f);
        assertPoint(geometry, 2, 0.75f, 0.75f);
    }

    @Test
    public void aFrameWiderThanThePictureIsCroppedAcrossAboutItsCentre() {
        // A 4:3 frame over a 16:9 picture held upright: the picture shows the middle three
        // quarters of the frame's width, so a landmark a quarter in lands a third further out.
        FaceMeshGeometry geometry = layOut(FaceMeshFixtures.face(1f), 480, 640, false, 1080,
                1920);

        float across = (480f / 640f) / (1080f / 1920f);
        assertPoint(geometry, 0, 0.5f - 0.25f * across, 0.25f);
        assertPoint(geometry, 2, 0.5f + 0.25f * across, 0.75f);
    }

    @Test
    public void aFrameTallerThanThePictureIsCroppedDownAboutItsCentre() {
        FaceMeshGeometry geometry = layOut(FaceMeshFixtures.face(1f), 360, 640, false, 1080,
                1440);

        float down = (1080f / 1440f) / (360f / 640f);
        assertPoint(geometry, 0, 0.25f, 0.5f - 0.25f * down);
        assertPoint(geometry, 2, 0.75f, 0.5f + 0.25f * down);
    }

    @Test
    public void aMirroredFrameIsDrawnMirroredAndKeepsItsTriangles() {
        FaceMeshGeometry geometry = layOut(FaceMeshFixtures.face(1f), 360, 640, true, 1080,
                1920);

        assertPoint(geometry, 0, 0.75f, 0.25f);
        assertPoint(geometry, 1, 0.25f, 0.25f);
        assertEquals("a front camera's face still faces it", 6, geometry.getIndexCount());
    }

    @Test
    public void aFaceSeenFromBehindDrawsNothing() {
        FaceMeshGeometry geometry = layOut(FaceMeshFixtures.faceFromBehind(), 360, 640, false,
                1080, 1920);

        assertEquals(0, geometry.getIndexCount());
    }

    @Test
    public void theFurthestTriangleIsDrawnFirst() {
        // Vertex 1 is only in the first triangle, so pushing it back puts that one behind.
        FaceMeshGeometry back = layOut(FaceMeshFixtures.face(1f, 0f, 1f, 0f, 0f), 360, 640,
                false, 1080, 1920);
        // Vertex 3 is only in the second.
        FaceMeshGeometry front = layOut(FaceMeshFixtures.face(1f, 0f, 0f, 0f, 1f), 360, 640,
                false, 1080, 1920);

        assertArrayEquals(new short[] {0, 1, 2, 0, 3, 2},
                Arrays.copyOf(back.getIndices(), back.getIndexCount()));
        assertArrayEquals(new short[] {0, 3, 2, 0, 1, 2},
                Arrays.copyOf(front.getIndices(), front.getIndexCount()));
    }

    @Test
    public void nearerMeansASmallerDepthEvenBelowZero() {
        FaceMeshGeometry geometry = layOut(FaceMeshFixtures.face(1f, 0f, -0.5f, 0f, -0.1f), 360,
                640, false, 1080, 1920);

        assertArrayEquals("the second triangle is further, at -0.1 rather than -0.5",
                new short[] {0, 3, 2, 0, 1, 2},
                Arrays.copyOf(geometry.getIndices(), geometry.getIndexCount()));
    }

    private static FaceMeshGeometry layOut(float[] face, int frameWidth, int frameHeight,
            boolean mirrored, int width, int height) {
        TrackedFaces faces = FaceMeshFixtures.tracked(face, frameWidth, frameHeight, mirrored,
                1_000L);
        FaceMeshGeometry geometry = new FaceMeshGeometry(faces.getTopology());
        geometry.layOut(faces, face, width, height);
        return geometry;
    }

    private static void assertPoint(FaceMeshGeometry geometry, int vertex, float x, float y) {
        assertEquals("x of " + vertex, x, geometry.getPoints()[vertex * 2], TOLERANCE);
        assertEquals("y of " + vertex, y, geometry.getPoints()[vertex * 2 + 1], TOLERANCE);
    }
}
