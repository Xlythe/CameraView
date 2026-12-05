package com.xlythe.view.camera.gl;

import android.graphics.Bitmap;

import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;

/**
 * A textured 3D model a {@link FaceMask} puts on every face, which turns and tilts with the
 * head: glasses, a hat, a halo. Where the face is in front of it, the face hides it, as it would
 * hide a real one.
 *
 * <p>The model is placed in the space of MediaPipe's canonical face: in centimetres, with the
 * origin inside the head, behind the nose; y up, through the forehead; z out of the face,
 * towards a camera it looks at; and x across it, to the subject's left, which is the camera's
 * right. The nose tip is at about (0, -0.5, 7.6), the outer corners of the eyes at about
 * (±4.4, 2.7, 3.2), the top of the forehead at (0, 8.3, 4.5), the chin at (0, -9.4, 4.3), and the
 * sides of the face at (±7.7, 1, -2.4).</p>
 *
 * <p>Only the face is modelled: the back and top of the head hide nothing.</p>
 */
public final class FaceProp {
    /** The floats each vertex's position has: x, y and z. */
    private static final int FLOATS_PER_POSITION = 3;

    /** The floats each vertex's texture coordinate has: u and v. */
    private static final int FLOATS_PER_COORDINATE = 2;

    /** The most vertices a model can have, which GL's 16-bit indices reach. */
    private static final int MAX_VERTICES = 65536;

    /** Each vertex's x, y and z in the canonical face's space, in centimetres. */
    @NonNull private final float[] mPositions;

    /** Each vertex's u and v on the texture, v growing downwards as its rows do. */
    @NonNull private final float[] mTextureCoordinates;

    /** The triangles, three vertex indices each, read as unsigned. */
    @NonNull private final short[] mTriangles;

    /** What the model is painted with. */
    @NonNull private final Bitmap mTexture;

    /**
     * @param positions each vertex's x, y and z in the canonical face's space, in centimetres
     * @param textureCoordinates each vertex's u and v on the texture, from 0 to 1, u from its
     *     left and v from its top
     * @param triangles three vertex indices to a triangle, read as unsigned, so a model can have
     *     up to 65,536 vertices. Either side of a triangle shows.
     * @param texture what the model is painted with, premultiplied as a bitmap is; read when the
     *     mask is drawn, so keep it valid while the prop is worn. It is never recycled for you.
     * @throws IllegalArgumentException if the arrays don't describe the same vertices, or a
     *     triangle names a vertex there isn't
     */
    public FaceProp(@NonNull float[] positions, @NonNull float[] textureCoordinates,
            @NonNull short[] triangles, @NonNull Bitmap texture) {
        int vertices = positions.length / FLOATS_PER_POSITION;
        if (positions.length % FLOATS_PER_POSITION != 0
                || textureCoordinates.length != vertices * FLOATS_PER_COORDINATE) {
            throw new IllegalArgumentException("Each vertex needs a position and a texture"
                    + " coordinate");
        }
        if (vertices > MAX_VERTICES) {
            throw new IllegalArgumentException("A prop can have at most " + MAX_VERTICES
                    + " vertices, not " + vertices);
        }
        if (triangles.length % 3 != 0) {
            throw new IllegalArgumentException("Triangles take three vertices each");
        }
        for (short index : triangles) {
            if ((index & 0xFFFF) >= vertices) {
                throw new IllegalArgumentException("A triangle names vertex " + (index & 0xFFFF)
                        + " of " + vertices);
            }
        }
        mPositions = positions.clone();
        mTextureCoordinates = textureCoordinates.clone();
        mTriangles = triangles.clone();
        mTexture = texture;
    }

    /** What the model is painted with. */
    @NonNull
    public Bitmap getTexture() {
        return mTexture;
    }

    /**
     * Each vertex's x, y and z. Read it; do not write to it.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @NonNull
    public float[] getPositions() {
        return mPositions;
    }

    /**
     * Each vertex's u and v. Read it; do not write to it.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @NonNull
    public float[] getTextureCoordinates() {
        return mTextureCoordinates;
    }

    /**
     * The triangles, three vertex indices each, read as unsigned. Read it; do not write to it.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @NonNull
    public short[] getTriangles() {
        return mTriangles;
    }

    /**
     * How many vertices the model has.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public int getVertexCount() {
        return mPositions.length / FLOATS_PER_POSITION;
    }
}
