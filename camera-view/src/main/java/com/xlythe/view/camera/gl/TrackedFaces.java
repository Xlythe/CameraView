package com.xlythe.view.camera.gl;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The faces found in one frame: each face's landmarks, and the frame they were found in.
 *
 * <p>A landmark's x and y are fractions of the upright frame the model was given, x from its
 * left and y from its top, and its z is a depth on roughly the scale of x, smaller nearer the
 * camera. The frame is never mirrored, since a model is given the camera's own frame; a frame
 * from a lens the preview mirrors says so, and is drawn mirrored as the preview is.</p>
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class TrackedFaces {
    /** The floats each landmark has: x, y and z. */
    public static final int FLOATS_PER_LANDMARK = 3;

    /** How the landmarks join into a surface, read from the model that found them. */
    @NonNull private final FaceTopology mTopology;
    /** Each face's landmarks, as x, y and z in turn. */
    @NonNull private final List<float[]> mFaces;
    /**
     * How far each face makes each of {@link FaceMask}'s expressions, from 0 to 1, in the order
     * of {@link #mFaces}.
     */
    @NonNull private final List<float[]> mExpressions;
    /** The width of the upright frame the faces were found in, in pixels. */
    private final int mFrameWidth;
    /** The height of the upright frame the faces were found in, in pixels. */
    private final int mFrameHeight;
    /** Whether the frame came from a lens the preview shows mirrored. */
    private final boolean mMirrored;
    /** When the frame was taken, on the camera's clock in nanoseconds, or 0 if not known. */
    private final long mTimestampNanos;

    /**
     * @param faces each face's landmarks, as x, y and z in turn, starting with the mesh's
     *     vertices; a face with fewer is left out
     */
    public TrackedFaces(@NonNull FaceTopology topology, @NonNull List<float[]> faces,
            int frameWidth, int frameHeight, boolean mirrored, long timestampNanos) {
        this(topology, faces, null, frameWidth, frameHeight, mirrored, timestampNanos);
    }

    /**
     * @param faces each face's landmarks, as x, y and z in turn, starting with the mesh's
     *     vertices; a face with fewer is left out
     * @param expressions how far each face makes each of {@link FaceMask}'s expressions, in the
     *     order of the faces, or null where they weren't found
     */
    public TrackedFaces(@NonNull FaceTopology topology, @NonNull List<float[]> faces,
            @Nullable List<float[]> expressions, int frameWidth, int frameHeight,
            boolean mirrored, long timestampNanos) {
        mTopology = topology;
        List<float[]> kept = new ArrayList<>(faces.size());
        List<float[]> keptExpressions = new ArrayList<>(faces.size());
        for (int i = 0; i < faces.size(); i++) {
            float[] face = faces.get(i);
            if (face.length >= topology.getVertexCount() * FLOATS_PER_LANDMARK) {
                kept.add(face);
                keptExpressions.add(expressions != null && i < expressions.size()
                        ? expressions.get(i) : new float[FaceMask.EXPRESSION_COUNT]);
            }
        }
        mFaces = Collections.unmodifiableList(kept);
        mExpressions = Collections.unmodifiableList(keptExpressions);
        mFrameWidth = frameWidth;
        mFrameHeight = frameHeight;
        mMirrored = mirrored;
        mTimestampNanos = timestampNanos;
    }

    @NonNull
    public FaceTopology getTopology() {
        return mTopology;
    }

    /** Each face's landmarks, as x, y and z in turn. Read them; do not write to them. */
    @NonNull
    public List<float[]> getFaces() {
        return mFaces;
    }

    /**
     * How far each face makes each of {@link FaceMask}'s expressions, from 0 to 1, by
     * {@link FaceMask.Expression}, in the order of {@link #getFaces()}; all 0 where they weren't
     * found. Read them; do not write to them.
     */
    @NonNull
    public List<float[]> getExpressions() {
        return mExpressions;
    }

    public int getFrameWidth() {
        return mFrameWidth;
    }

    public int getFrameHeight() {
        return mFrameHeight;
    }

    public boolean isMirrored() {
        return mMirrored;
    }

    public long getTimestampNanos() {
        return mTimestampNanos;
    }
}
