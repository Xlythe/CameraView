package com.xlythe.view.camera.edit;

import android.graphics.Bitmap;
import android.graphics.RectF;

import androidx.annotation.AnyThread;
import androidx.annotation.FloatRange;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.TransformMath;
import com.xlythe.view.camera.gl.ColorMatrix;
import com.xlythe.view.camera.gl.FaceMask;
import com.xlythe.view.camera.gl.Look;

import java.util.Arrays;

/**
 * The changes to make to a picture. {@link PictureEditor} applies them.
 *
 * <p>They apply to the picture as it is meant to be seen, already turned the way its metadata
 * says, in this order: the perspective, then the quarter turn, then the flips, then the
 * straightening, then the crop. Each is described as it looks after the ones before it, the way
 * an editing screen shows them: a horizontal flip mirrors the turned picture left to right, and
 * the crop is a part of the turned, flipped and straightened picture.</p>
 *
 * <p>The perspective squares up something photographed at an angle, such as a page or a card:
 * four corners of the picture become the corners of a rectangle of the proportions the thing
 * really has.</p>
 *
 * <p>The colour matrix, then the look, apply to the picture alone unless
 * {@link #isOverlayFiltered()}, and the overlay is drawn over the picture before any of the
 * geometry, so a drawing on it stays where it was drawn when the picture is turned or cropped.
 * The look's vignette and grain are laid over the edited picture, centred on what the crop
 * keeps.</p>
 *
 * <p>A face mask is painted onto the faces in the picture before the geometry too, and beneath
 * the overlay, with the colour matrix applied to it as it is to the faces.</p>
 */
public final class PictureEdits {
    /** The clockwise quarter turn, in degrees: 0, 90, 180 or 270. */
    private final int mRotationDegrees;
    /** Whether the turned picture is mirrored left to right. */
    private final boolean mFlippedHorizontally;
    /** Whether the turned picture is mirrored top to bottom. */
    private final boolean mFlippedVertically;
    /** How far the picture is turned clockwise beneath the crop, in degrees. */
    private final float mStraightenDegrees;
    /** The part to keep, as fractions of the turned picture, or null for all of it. */
    @Nullable private final RectF mCrop;
    /** The colour matrix, as {@link ColorMatrix} defines one, or null for none. */
    @Nullable private final float[] mColorMatrix;
    /** What is drawn over the picture, stretched to cover it, or null for nothing. */
    @Nullable private final Bitmap mOverlay;
    /** Whether the colour matrix applies to the overlay as well. */
    private final boolean mOverlayFiltered;
    /**
     * The four corners that become the picture's, as fractions of the upright picture, top
     * left, top right, bottom right then bottom left, x before y; or null for none.
     */
    @Nullable private final float[] mPerspective;
    /** Whether the picture is cleaned up as a scanned page: paper whitened, ink darkened. */
    private final boolean mDocumentCleanup;
    /** The look the picture is finished with, after the colour matrix, or null for none. */
    @Nullable private final Look mLook;
    /** What is painted onto each face in the picture, or null for nothing. */
    @Nullable private final FaceMask mFaceMask;

    private PictureEdits(@NonNull Builder builder) {
        mRotationDegrees = builder.mRotationDegrees;
        mFlippedHorizontally = builder.mFlippedHorizontally;
        mFlippedVertically = builder.mFlippedVertically;
        mStraightenDegrees = builder.mStraightenDegrees;
        mCrop = builder.mCrop == null ? null : new RectF(builder.mCrop);
        mColorMatrix = builder.mColorMatrix == null ? null : builder.mColorMatrix.clone();
        mOverlay = builder.mOverlay;
        mOverlayFiltered = builder.mOverlayFiltered;
        mPerspective = builder.mPerspective == null ? null : builder.mPerspective.clone();
        mDocumentCleanup = builder.mDocumentCleanup;
        mLook = builder.mLook;
        mFaceMask = builder.mFaceMask;
    }

    /** How far the picture is turned clockwise: 0, 90, 180 or 270 degrees. */
    @AnyThread
    public int getRotationDegrees() {
        return mRotationDegrees;
    }

    /** Whether the turned picture is mirrored left to right. */
    @AnyThread
    public boolean isFlippedHorizontally() {
        return mFlippedHorizontally;
    }

    /** Whether the turned picture is mirrored top to bottom. */
    @AnyThread
    public boolean isFlippedVertically() {
        return mFlippedVertically;
    }

    /**
     * How far the picture is turned clockwise beneath the crop, in degrees between -45 and 45,
     * to level a horizon.
     */
    @AnyThread
    public float getStraightenDegrees() {
        return mStraightenDegrees;
    }

    /**
     * The part of the picture to keep, as fractions of the turned and flipped picture with
     * (0, 0) at its top left, or null to keep all of it.
     */
    @AnyThread
    @Nullable
    public RectF getCrop() {
        return mCrop == null ? null : new RectF(mCrop);
    }

    /** The colour matrix, as {@link ColorMatrix} defines one, or null for none. */
    @AnyThread
    @Nullable
    public float[] getColorMatrix() {
        return mColorMatrix == null ? null : mColorMatrix.clone();
    }

    /** What is drawn over the picture, stretched to cover it, or null for nothing. */
    @AnyThread
    @Nullable
    public Bitmap getOverlay() {
        return mOverlay;
    }

    /** Whether the colour matrix applies to the overlay as well as the picture. */
    @AnyThread
    public boolean isOverlayFiltered() {
        return mOverlayFiltered;
    }

    /**
     * The four corners of the upright picture that become the edited picture's corners, as
     * fractions of it: top left, top right, bottom right then bottom left, each x then y. Null
     * when the perspective is left as it is.
     */
    @AnyThread
    @Nullable
    public float[] getPerspective() {
        return mPerspective == null ? null : mPerspective.clone();
    }

    /** Whether the picture is cleaned up as a scanned page: paper whitened, ink darkened. */
    @AnyThread
    public boolean isDocumentCleanup() {
        return mDocumentCleanup;
    }

    /** The look the picture is finished with, after the colour matrix, or null for none. */
    @AnyThread
    @Nullable
    public Look getLook() {
        return mLook;
    }

    /** What is painted onto each face in the picture, or null for nothing. */
    @AnyThread
    @Nullable
    public FaceMask getFaceMask() {
        return mFaceMask;
    }

    /** Whether nothing changes at all. */
    @AnyThread
    boolean isEmpty() {
        return changesOnlyOrientation() && mRotationDegrees == 0 && !mFlippedHorizontally
                && !mFlippedVertically;
    }

    /**
     * Whether the only changes are quarter turns and flips, which a file can take by saying it
     * turns differently, leaving its pixels as they are.
     */
    @AnyThread
    boolean changesOnlyOrientation() {
        return keepsFraming() && mColorMatrix == null && mOverlay == null && !mDocumentCleanup
                && mLook == null && mFaceMask == null;
    }

    /**
     * Whether every pixel of the picture stays in the result, where it was: no crop, no
     * straightening and no perspective.
     */
    @AnyThread
    boolean keepsFraming() {
        return mCrop == null && mStraightenDegrees == 0f && mPerspective == null;
    }

    @Override
    public boolean equals(@Nullable Object other) {
        if (!(other instanceof PictureEdits)) {
            return false;
        }
        PictureEdits edits = (PictureEdits) other;
        return mRotationDegrees == edits.mRotationDegrees
                && mFlippedHorizontally == edits.mFlippedHorizontally
                && mFlippedVertically == edits.mFlippedVertically
                && Float.compare(mStraightenDegrees, edits.mStraightenDegrees) == 0
                && (mCrop == null ? edits.mCrop == null : mCrop.equals(edits.mCrop))
                && Arrays.equals(mColorMatrix, edits.mColorMatrix)
                && mOverlay == edits.mOverlay
                && mOverlayFiltered == edits.mOverlayFiltered
                && Arrays.equals(mPerspective, edits.mPerspective)
                && mDocumentCleanup == edits.mDocumentCleanup
                && (mLook == null ? edits.mLook == null : mLook.equals(edits.mLook))
                && mFaceMask == edits.mFaceMask;
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(new Object[] {mRotationDegrees, mFlippedHorizontally,
                mFlippedVertically, mStraightenDegrees, mCrop, Arrays.hashCode(mColorMatrix),
                mOverlay, mOverlayFiltered, Arrays.hashCode(mPerspective), mDocumentCleanup,
                mLook, mFaceMask});
    }

    @NonNull
    @Override
    public String toString() {
        return "PictureEdits{rotation=" + mRotationDegrees + ", flipH=" + mFlippedHorizontally
                + ", flipV=" + mFlippedVertically + ", straighten=" + mStraightenDegrees
                + ", crop=" + mCrop + ", filtered=" + (mColorMatrix != null) + ", overlay="
                + (mOverlay != null) + ", perspective=" + Arrays.toString(mPerspective)
                + ", documentCleanup=" + mDocumentCleanup + ", look=" + mLook + ", faceMask="
                + (mFaceMask != null) + "}";
    }

    /** Builds the changes. Nothing changes until something is set. */
    public static final class Builder {
        /** The quarter turn. */
        private int mRotationDegrees;
        /** The horizontal flip. */
        private boolean mFlippedHorizontally;
        /** The vertical flip. */
        private boolean mFlippedVertically;
        /** The straightening. */
        private float mStraightenDegrees;
        /** The crop, or null. */
        @Nullable private RectF mCrop;
        /** The colour matrix, or null. */
        @Nullable private float[] mColorMatrix;
        /** The overlay, or null. */
        @Nullable private Bitmap mOverlay;
        /** Whether the colour matrix applies to the overlay. */
        private boolean mOverlayFiltered;
        /** The perspective's four corners, or null. */
        @Nullable private float[] mPerspective;
        /** Whether the picture is cleaned up as a scanned page. */
        private boolean mDocumentCleanup;
        /** The look, or null. */
        @Nullable private Look mLook;
        /** The face mask, or null. */
        @Nullable private FaceMask mFaceMask;

        /** Starts with nothing changed. */
        public Builder() {}

        /** Starts from another set of changes. */
        public Builder(@NonNull PictureEdits edits) {
            mRotationDegrees = edits.mRotationDegrees;
            mFlippedHorizontally = edits.mFlippedHorizontally;
            mFlippedVertically = edits.mFlippedVertically;
            mStraightenDegrees = edits.mStraightenDegrees;
            mCrop = edits.mCrop == null ? null : new RectF(edits.mCrop);
            mColorMatrix = edits.mColorMatrix == null ? null : edits.mColorMatrix.clone();
            mOverlay = edits.mOverlay;
            mOverlayFiltered = edits.mOverlayFiltered;
            mPerspective = edits.mPerspective == null ? null : edits.mPerspective.clone();
            mDocumentCleanup = edits.mDocumentCleanup;
            mLook = edits.mLook;
            mFaceMask = edits.mFaceMask;
        }

        /**
         * Turns the picture clockwise by a right angle, counted the way Exif and the camera
         * count rotation; a negative angle turns it the other way.
         *
         * @throws IllegalArgumentException if the angle is not a multiple of 90
         */
        @NonNull
        public Builder setRotationDegrees(int degrees) {
            if (degrees % 90 != 0) {
                throw new IllegalArgumentException("Only quarter turns are allowed: " + degrees);
            }
            mRotationDegrees = TransformMath.within360(degrees);
            return this;
        }

        /** Mirrors the turned picture left to right. */
        @NonNull
        public Builder setFlippedHorizontally(boolean flipped) {
            mFlippedHorizontally = flipped;
            return this;
        }

        /** Mirrors the turned picture top to bottom. */
        @NonNull
        public Builder setFlippedVertically(boolean flipped) {
            mFlippedVertically = flipped;
            return this;
        }

        /**
         * Turns the picture clockwise beneath the crop by a small angle, to level a horizon.
         * Where the turned picture leaves the crop's corners empty, a format with transparency
         * leaves them transparent and any other fills them as it fills transparency.
         */
        @NonNull
        public Builder setStraightenDegrees(
                @FloatRange(from = -45, to = 45) float degrees) {
            if (!(degrees >= -45f && degrees <= 45f)) {
                throw new IllegalArgumentException("Straighten by -45 to 45 degrees: " + degrees);
            }
            mStraightenDegrees = degrees == 0f ? 0f : degrees;
            return this;
        }

        /**
         * Keeps only part of the turned, flipped and straightened picture, as fractions of it
         * with (0, 0) at the top left, or all of it for null.
         *
         * @throws IllegalArgumentException if the crop is empty or reaches outside the picture
         */
        @NonNull
        public Builder setCrop(@Nullable RectF crop) {
            if (crop != null && !(crop.left >= 0f && crop.top >= 0f && crop.right <= 1f
                    && crop.bottom <= 1f && crop.left < crop.right && crop.top < crop.bottom)) {
                throw new IllegalArgumentException(
                        "Crop must be a non-empty fraction of the picture: " + crop);
            }
            mCrop = crop == null || (crop.left == 0f && crop.top == 0f && crop.right == 1f
                    && crop.bottom == 1f) ? null : new RectF(crop);
            return this;
        }

        /**
         * Puts every pixel of the picture through a colour matrix, as {@link ColorMatrix} makes
         * them, the same ones a live filter takes, or none for null.
         *
         * @throws IllegalArgumentException if the matrix is not one {@link ColorMatrix} makes
         */
        @NonNull
        public Builder setColorMatrix(@Nullable float[] matrix) {
            if (matrix != null && matrix.length != ColorMatrix.SIZE) {
                throw new IllegalArgumentException("A colour matrix is " + ColorMatrix.SIZE
                        + " floats, not " + matrix.length);
            }
            mColorMatrix = matrix == null || Arrays.equals(matrix, ColorMatrix.identity())
                    ? null : matrix.clone();
            return this;
        }

        /**
         * Draws a picture over this one before it is turned or cropped, such as a drawing or
         * stickers, stretched to cover it: give it the picture's own proportions. It is read
         * while the edit runs, so leave it unchanged until the editor reports.
         */
        @NonNull
        public Builder setOverlay(@Nullable Bitmap overlay) {
            mOverlay = overlay;
            return this;
        }

        /**
         * Whether the colour matrix applies to the overlay too. By default it applies to the
         * picture alone, so a drawing keeps its colours under a black and white filter.
         */
        @NonNull
        public Builder setOverlayFiltered(boolean filtered) {
            mOverlayFiltered = filtered;
            return this;
        }

        /**
         * Squares up something photographed at an angle: four points of the upright picture,
         * as fractions of it, become the corners of the edited picture, which takes the
         * proportions of the rectangle they show. Give them clockwise from the top left: top
         * left, top right, bottom right, bottom left, each x then y. The picture's own corners,
         * or null, leave the perspective as it is.
         *
         * @throws IllegalArgumentException if there are not eight fractions, or the corners do
         *     not make a convex shape in that order
         */
        @NonNull
        public Builder setPerspective(@Nullable float[] corners) {
            if (corners == null || Arrays.equals(corners, Perspective.WHOLE)) {
                mPerspective = null;
                return this;
            }
            if (!Perspective.isValid(corners)) {
                throw new IllegalArgumentException("A perspective is four clockwise corners, "
                        + "as fractions of the picture: " + Arrays.toString(corners));
            }
            mPerspective = corners.clone();
            return this;
        }

        /**
         * Cleans the picture up as a scanned page: shadows and uneven light are lifted off the
         * paper, which turns white, and the ink is darkened, so text reads clearly. Meant for
         * documents, with the perspective set to the page.
         */
        @NonNull
        public Builder setDocumentCleanup(boolean cleanup) {
            mDocumentCleanup = cleanup;
            return this;
        }

        /**
         * Finishes the picture with a look, after the colour matrix, as {@link
         * com.xlythe.view.camera.gl.LookFilter} draws it live, or with none for null. It applies
         * to the overlay too only if {@link #setOverlayFiltered} says the colour matrix does.
         */
        @NonNull
        public Builder setLook(@Nullable Look look) {
            mLook = look;
            return this;
        }

        /**
         * Paints a mask onto each face in the picture, as {@link FaceMask} describes, or null for
         * none. The faces are found as the edit runs, with the mask's model, so the app must
         * include MediaPipe and the model; without them the editor reports a failure. Leave the
         * mask's texture unchanged until the editor reports.
         */
        @NonNull
        public Builder setFaceMask(@Nullable FaceMask mask) {
            mFaceMask = mask;
            return this;
        }

        @NonNull
        public PictureEdits build() {
            return new PictureEdits(this);
        }
    }
}
