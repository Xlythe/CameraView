package com.xlythe.view.camera.gl;

import android.opengl.Matrix;

import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;

/**
 * Places a {@link FaceProp} on a face in a picture: through the head's pose, MediaPipe's face
 * geometry camera, and then the picture's view of the analysis frame. The live renderer and the
 * picture editor both place props with this, so a prop sits on a picture where it sat in the
 * preview.
 *
 * <p>A head's pose takes the canonical face's space to the space of a pinhole camera at the
 * origin, looking down -z with y up, whose vertical field of view is MediaPipe's
 * {@value #VERTICAL_FIELD_OF_VIEW_DEGREES} degrees across the upright frame the face was found
 * in. The picture shows that frame cropped to its own shape about the same centre, as
 * {@link FaceMeshGeometry} lays the landmarks out, and mirrored where the preview is.</p>
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class FacePropGeometry {
    /** The vertical field of view of MediaPipe's face geometry camera, in degrees. */
    public static final float VERTICAL_FIELD_OF_VIEW_DEGREES = 63f;

    /** The near plane of MediaPipe's face geometry camera, in centimetres. */
    static final float NEAR = 1f;

    /** The far plane of MediaPipe's face geometry camera, in centimetres. */
    static final float FAR = 10000f;

    /** The floats each projected point has: x and y as fractions of the picture, then depth. */
    public static final int FLOATS_PER_PROJECTED = 3;

    private FacePropGeometry() {}

    /**
     * The 4x4 column-major matrix from the canonical face's space to a picture's clip space.
     *
     * @param transform the face's pose, 4x4 column-major, as {@link TrackedFaces#getTransforms}
     *     gives it
     * @param faces the faces the pose came with, for the frame they were found in
     * @param pictureWidth the picture's width, in any unit, as long as the height is in the same
     * @param scale how much larger to draw the prop, about the head's origin, as the mask grows
     *     onto the face
     */
    @NonNull
    public static float[] faceToClip(@NonNull float[] transform, @NonNull TrackedFaces faces,
            float pictureWidth, float pictureHeight, float scale) {
        int frameWidth = faces.getFrameWidth();
        int frameHeight = faces.getFrameHeight();
        float aspect = frameHeight > 0 ? (float) frameWidth / frameHeight : 1f;
        float[] projection = new float[16];
        Matrix.perspectiveM(projection, 0, VERTICAL_FIELD_OF_VIEW_DEGREES, aspect, NEAR, FAR);

        // How far the picture's edges are from the centre, as shares of the frame's: a frame
        // wider than the picture shows more across it, so a point moves further from the middle.
        float frameShape = aspect;
        float pictureShape = pictureHeight > 0 ? pictureWidth / pictureHeight : 0f;
        float across = 1f;
        float down = 1f;
        if (frameHeight > 0 && pictureShape > 0f) {
            across = Math.max(1f, frameShape / pictureShape);
            down = Math.max(1f, pictureShape / frameShape);
        }
        float[] crop = new float[16];
        Matrix.setIdentityM(crop, 0);
        Matrix.scaleM(crop, 0, faces.isMirrored() ? -across : across, down, 1f);

        float[] model = new float[16];
        Matrix.setIdentityM(model, 0);
        Matrix.scaleM(model, 0, scale, scale, scale);

        float[] posed = new float[16];
        Matrix.multiplyMM(posed, 0, transform, 0, model, 0);
        float[] projected = new float[16];
        Matrix.multiplyMM(projected, 0, projection, 0, posed, 0);
        float[] clip = new float[16];
        Matrix.multiplyMM(clip, 0, crop, 0, projected, 0);
        return clip;
    }

    /**
     * Projects points through a matrix {@link #faceToClip} made: each lands as x and y fractions
     * of the picture, x from the left and y from the top, then its distance from the camera,
     * which is larger further away and not above 0 behind it.
     *
     * @param positions x, y and z in turn
     * @param out {@link #FLOATS_PER_PROJECTED} floats for each point
     */
    public static void project(@NonNull float[] matrix, @NonNull float[] positions,
            @NonNull float[] out) {
        float[] point = new float[4];
        float[] clip = new float[4];
        point[3] = 1f;
        int count = positions.length / 3;
        for (int v = 0; v < count; v++) {
            point[0] = positions[v * 3];
            point[1] = positions[v * 3 + 1];
            point[2] = positions[v * 3 + 2];
            Matrix.multiplyMV(clip, 0, matrix, 0, point, 0);
            float w = clip[3];
            int at = v * FLOATS_PER_PROJECTED;
            if (w <= 0f) {
                out[at] = 0f;
                out[at + 1] = 0f;
                out[at + 2] = w;
                continue;
            }
            out[at] = (clip[0] / w + 1f) / 2f;
            out[at + 1] = (1f - clip[1] / w) / 2f;
            out[at + 2] = w;
        }
    }
}
