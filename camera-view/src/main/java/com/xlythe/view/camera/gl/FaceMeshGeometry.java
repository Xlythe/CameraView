package com.xlythe.view.camera.gl;

import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;

import java.util.Arrays;

/**
 * Lays a face's mesh over a picture: where each landmark lands on it, and which triangles to draw
 * in which order. The live renderer and the picture editor both draw from this, so a mask sits
 * on a picture where it sat in the preview.
 *
 * <p>The landmarks are found in an analysis frame, which may be another shape from the picture
 * drawn: a camera may have no small size of the preview's shape. Each stream is the sensor's
 * picture cropped to its own shape about the same centre, so a landmark is moved the same way.
 * </p>
 *
 * <p>Triangles turned away from the camera are left out, and the rest are drawn furthest first,
 * so the nose covers the cheek behind it on a face in profile without a depth buffer, which the
 * camera's output surfaces do not have.</p>
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class FaceMeshGeometry {
    /** The floats each projected vertex has: x and y. */
    public static final int FLOATS_PER_POINT = 2;

    /** Where each vertex lands, as fractions of the picture, x from the left and y from the top. */
    @NonNull private final float[] mPoints;
    /** The triangles to draw, furthest first, as vertex indices in threes. */
    @NonNull private final short[] mIndices;
    /** Each visible triangle's sort key: its depth in the high half, its index in the low. */
    @NonNull private final long[] mOrder;
    /** How many of {@link #mIndices} are set: three for each triangle drawn. */
    private int mIndexCount;

    public FaceMeshGeometry(@NonNull FaceTopology topology) {
        mPoints = new float[topology.getVertexCount() * FLOATS_PER_POINT];
        mIndices = new short[topology.getTriangleCount() * 3];
        mOrder = new long[topology.getTriangleCount()];
    }

    /**
     * Lays one face over a picture of the given shape.
     *
     * @param face the face's landmarks, from {@code faces}
     * @param width the picture's width, in any unit, as long as the height is in the same one
     */
    public void layOut(@NonNull TrackedFaces faces, @NonNull float[] face, float width,
            float height) {
        FaceTopology topology = faces.getTopology();
        int vertices = Math.min(topology.getVertexCount(), mPoints.length / FLOATS_PER_POINT);
        float frameShape = faces.getFrameHeight() > 0
                ? (float) faces.getFrameWidth() / faces.getFrameHeight() : 0f;
        float pictureShape = height > 0 ? width / height : 0f;
        // How far a landmark moves from the centre: a frame wider than the picture shows more
        // across it, so the picture's own width is a smaller part of the frame.
        float across = 1f;
        float down = 1f;
        if (frameShape > 0f && pictureShape > 0f) {
            across = Math.max(1f, frameShape / pictureShape);
            down = Math.max(1f, pictureShape / frameShape);
        }
        boolean mirrored = faces.isMirrored();
        for (int v = 0; v < vertices; v++) {
            float x = 0.5f + (face[v * TrackedFaces.FLOATS_PER_LANDMARK] - 0.5f) * across;
            float y = 0.5f + (face[v * TrackedFaces.FLOATS_PER_LANDMARK + 1] - 0.5f) * down;
            mPoints[v * FLOATS_PER_POINT] = mirrored ? 1f - x : x;
            mPoints[v * FLOATS_PER_POINT + 1] = y;
        }

        int visible = 0;
        int triangles = Math.min(topology.getTriangleCount(), mOrder.length);
        for (int t = 0; t < triangles; t++) {
            int a = topology.getVertex(t, 0) * TrackedFaces.FLOATS_PER_LANDMARK;
            int b = topology.getVertex(t, 1) * TrackedFaces.FLOATS_PER_LANDMARK;
            int c = topology.getVertex(t, 2) * TrackedFaces.FLOATS_PER_LANDMARK;
            // Read off the frame itself, unmirrored, which is how the texture lies.
            if (!topology.facesCamera(t, face[a], face[a + 1], face[b], face[b + 1], face[c],
                    face[c + 1])) {
                continue;
            }
            float depth = face[a + 2] + face[b + 2] + face[c + 2];
            // Furthest first: a larger z is further away, so it sorts by -z ascending.
            mOrder[visible++] = ((long) sortable(-depth) << 32) | t;
        }
        Arrays.sort(mOrder, 0, visible);
        mIndexCount = 0;
        for (int i = 0; i < visible; i++) {
            int t = (int) (mOrder[i] & 0xFFFFFFFFL);
            mIndices[mIndexCount++] = (short) topology.getVertex(t, 0);
            mIndices[mIndexCount++] = (short) topology.getVertex(t, 1);
            mIndices[mIndexCount++] = (short) topology.getVertex(t, 2);
        }
    }

    /**
     * Where each vertex landed, as x and y in turn: fractions of the picture, x from the left and
     * y from the top. The array is this object's own, rewritten by the next {@link #layOut}.
     */
    @NonNull
    public float[] getPoints() {
        return mPoints;
    }

    /**
     * The triangles to draw, furthest first, as vertex indices in threes; the first
     * {@link #getIndexCount} are set. The array is this object's own.
     */
    @NonNull
    public short[] getIndices() {
        return mIndices;
    }

    /** How many indices {@link #getIndices} holds: three for each triangle drawn. */
    public int getIndexCount() {
        return mIndexCount;
    }

    /** A float's bits as an int that sorts as the float does. */
    private static int sortable(float value) {
        int bits = Float.floatToIntBits(value);
        return bits ^ ((bits >> 31) & 0x7FFFFFFF);
    }
}
