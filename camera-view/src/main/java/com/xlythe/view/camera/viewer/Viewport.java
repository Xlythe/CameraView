package com.xlythe.view.camera.viewer;

import androidx.annotation.NonNull;

/**
 * Where an upright picture sits in a view: how far it is zoomed and how far it is panned, kept
 * within what makes sense for the picture.
 *
 * <p>A picture smaller than the view on one axis rests where its placement aligns it, centred
 * unless told otherwise; a larger one cannot be panned past its edges. A picture that wraps, a
 * panorama that goes all the way round, has no edges across: it repeats, and the offset is kept
 * within one repeat so it never runs away.</p>
 *
 * <p>A picture can be stretched, as {@code ImageView}'s FIT_XY stretches it: the scale is then
 * the larger of its two axes' scales, and each axis is that times its stretch.</p>
 */
final class Viewport {
    /**
     * The most a picture is zoomed beyond its smallest scale, unless that is still less than
     * {@link #MAX_PIXEL_SCALE}.
     */
    static final float MAX_ZOOM = 4f;

    /** How many screen pixels a picture's pixel may be stretched over at most. */
    static final float MAX_PIXEL_SCALE = 2f;

    /** The view's width, in pixels. */
    private int mViewWidth;

    /** The view's height. */
    private int mViewHeight;

    /** The upright picture's width, in its pixels. */
    private int mImageWidth;

    /** The upright picture's height. */
    private int mImageHeight;

    /** Whether the picture repeats across, its right edge meeting its left. */
    private boolean mWraps;

    /** What the scale is multiplied by across, at most 1: less than 1 for a picture squeezed. */
    private float mStretchX = 1f;

    /** And down. */
    private float mStretchY = 1f;

    /**
     * Where a picture narrower than the view rests across it: 0 at its left edge, 0.5 in the
     * middle, 1 at its right edge.
     */
    private float mAlignX = 0.5f;

    /** And a picture shorter than the view, down it: 0 at its top, 1 at its bottom. */
    private float mAlignY = 0.5f;

    /** Whether a picture smaller than the view rests on whole pixels, as ImageView rounds. */
    private boolean mWholePixels;

    /** The smallest scale, at which the picture fits the view the way the viewer wants. */
    private float mMinScale = 1f;

    /** The largest scale. */
    private float mMaxScale = MAX_PIXEL_SCALE;

    /**
     * The scale the picture opens at, which a double tap returns to: the smallest scale, or
     * larger for a viewer that opens filling the view.
     */
    private float mStartScale = 1f;

    /** View pixels per picture pixel. */
    private float mScale = 1f;

    /** Where the picture's left edge is in the view, for the repeat at or left of the origin. */
    private float mX;

    /** Where its top edge is. */
    private float mY;

    void setViewSize(int width, int height) {
        mViewWidth = width;
        mViewHeight = height;
    }

    void setImage(int width, int height, boolean wraps) {
        mImageWidth = width;
        mImageHeight = height;
        mWraps = wraps;
    }

    /**
     * How the picture is stretched and where it rests while smaller than the view, until set
     * again. Set before the scales below are read, since they follow from the stretch.
     *
     * @param stretchX what the scale is multiplied by across; 1 for a picture not stretched
     * @param stretchY and down; the larger of the two is 1
     * @param alignX where a picture narrower than the view rests, from 0 at its left to 1
     * @param alignY where a shorter one rests, from 0 at its top to 1
     * @param wholePixels whether a picture smaller than the view rests on whole pixels
     */
    void setPlacement(float stretchX, float stretchY, float alignX, float alignY,
            boolean wholePixels) {
        mStretchX = stretchX;
        mStretchY = stretchY;
        mAlignX = alignX;
        mAlignY = alignY;
        mWholePixels = wholePixels;
    }

    /** Whether both the view and the picture have a size, without which nothing is placed. */
    boolean isReady() {
        return mViewWidth > 0 && mViewHeight > 0 && mImageWidth > 0 && mImageHeight > 0;
    }

    /** The scale at which the whole picture fits inside the view. */
    float fitScale() {
        return Math.min(mViewWidth / (mImageWidth * mStretchX),
                mViewHeight / (mImageHeight * mStretchY));
    }

    /** The scale at which the picture fills the view from top to bottom. */
    float fillHeightScale() {
        return mViewHeight / (mImageHeight * mStretchY);
    }

    /**
     * The scale at which the picture covers the whole view, cropped evenly on the axis that
     * overflows, as a camera preview is.
     */
    float fillScale() {
        return Math.max(mViewWidth / (mImageWidth * mStretchX),
                mViewHeight / (mImageHeight * mStretchY));
    }

    /**
     * Zooms all the way out and centres on a point.
     *
     * @param minScale the smallest scale the picture may have from now on
     * @param centerX the picture's pixel to put in the middle of the view, across
     * @param centerY and down
     */
    void reset(float minScale, float centerX, float centerY) {
        reset(minScale, minScale, centerX, centerY);
    }

    /**
     * Opens at a scale, which may be larger than the smallest, and centres on a point. The
     * picture can be zoomed out from there to the smallest scale, and as far in again beyond the
     * starting scale as it could beyond the smallest.
     *
     * @param minScale the smallest scale the picture may have from now on
     * @param startScale the scale to open at, and to return to on a double tap
     * @param centerX the picture's pixel to put in the middle of the view, across
     * @param centerY and down
     */
    void reset(float minScale, float startScale, float centerX, float centerY) {
        setScales(minScale, startScale);
        mX = mViewWidth / 2f - centerX * getScaleX();
        mY = mViewHeight / 2f - centerY * getScaleY();
        clamp();
    }

    /**
     * Opens at a scale, as {@link #reset(float, float, float, float)} does, with the picture's
     * top left corner at a point of the view rather than a pixel of it in the middle.
     *
     * @param left where the picture's left edge goes in the view
     * @param top and its top edge
     */
    void place(float minScale, float startScale, float left, float top) {
        setScales(minScale, startScale);
        mX = left;
        mY = top;
        clamp();
    }

    private void setScales(float minScale, float startScale) {
        mMinScale = minScale;
        mStartScale = Math.max(minScale, startScale);
        mMaxScale = Math.max(mStartScale * MAX_ZOOM, MAX_PIXEL_SCALE);
        mScale = mStartScale;
    }

    /** The scale of the axis stretched the most, which says how much detail the view needs. */
    float getScale() {
        return mScale;
    }

    /** View pixels per picture pixel across. */
    float getScaleX() {
        return mScale * mStretchX;
    }

    /** View pixels per picture pixel down. */
    float getScaleY() {
        return mScale * mStretchY;
    }

    float getMinScale() {
        return mMinScale;
    }

    float getStartScale() {
        return mStartScale;
    }

    float getMaxScale() {
        return mMaxScale;
    }

    float getX() {
        return mX;
    }

    float getY() {
        return mY;
    }

    boolean wraps() {
        return mWraps;
    }

    /** Zooms by a factor, keeping the picture's pixel under a point of the view where it is. */
    void scaleBy(float factor, float focusX, float focusY) {
        scaleTo(mScale * factor, focusX, focusY);
    }

    /** Zooms to a scale, within the limits, keeping the pixel under a point where it is. */
    void scaleTo(float scale, float focusX, float focusY) {
        float clamped = Math.max(mMinScale, Math.min(mMaxScale, scale));
        float ratio = clamped / mScale;
        mX = focusX - (focusX - mX) * ratio;
        mY = focusY - (focusY - mY) * ratio;
        mScale = clamped;
        clamp();
    }

    /** Moves the picture by some view pixels. */
    void panBy(float dx, float dy) {
        mX += dx;
        mY += dy;
        clamp();
    }

    /** Puts the picture's left and top edges at a place in the view, within the limits. */
    void moveTo(float x, float y) {
        mX = x;
        mY = y;
        clamp();
    }

    /** The picture's width at the current scale, which is how far apart its repeats are. */
    float scaledWidth() {
        return mImageWidth * getScaleX();
    }

    float scaledHeight() {
        return mImageHeight * getScaleY();
    }

    /**
     * The last repeat that shows, counting the one at the origin as 0. The origin's is always the
     * first, since the offset is kept within one repeat of the left edge.
     */
    int lastCopy() {
        if (!mWraps) {
            return 0;
        }
        return (int) Math.floor((mViewWidth - mX) / scaledWidth() - 1e-6);
    }

    /**
     * The part of the upright picture a repeat shows, cut to the picture.
     *
     * @return {left, top, right, bottom} in the picture's pixels, empty if none of it shows
     */
    @NonNull
    double[] visible(int copy) {
        double originX = mX + copy * (double) scaledWidth();
        double scaleX = getScaleX();
        double scaleY = getScaleY();
        double left = Math.max(0, -originX / scaleX);
        double top = Math.max(0, -mY / scaleY);
        double right = Math.min(mImageWidth, (mViewWidth - originX) / scaleX);
        double bottom = Math.min(mImageHeight, (mViewHeight - mY) / scaleY);
        return new double[] {left, top, Math.max(left, right), Math.max(top, bottom)};
    }

    /**
     * The window the view looks through onto the upright picture, not cut to the picture: past
     * its edges where the picture is smaller than the view, and past its right edge onto the
     * next repeat for one that wraps.
     *
     * @return {left, top, right, bottom} in the picture's pixels
     */
    @NonNull
    double[] window() {
        double scaleX = getScaleX();
        double scaleY = getScaleY();
        return new double[] {-mX / scaleX, -mY / scaleY, (mViewWidth - mX) / scaleX,
                (mViewHeight - mY) / scaleY};
    }

    /** A viewport placed as this one is, to try a move or a zoom on without making it. */
    @NonNull
    Viewport copy() {
        Viewport copy = new Viewport();
        copy.mViewWidth = mViewWidth;
        copy.mViewHeight = mViewHeight;
        copy.mImageWidth = mImageWidth;
        copy.mImageHeight = mImageHeight;
        copy.mWraps = mWraps;
        copy.mStretchX = mStretchX;
        copy.mStretchY = mStretchY;
        copy.mAlignX = mAlignX;
        copy.mAlignY = mAlignY;
        copy.mWholePixels = mWholePixels;
        copy.mMinScale = mMinScale;
        copy.mMaxScale = mMaxScale;
        copy.mStartScale = mStartScale;
        copy.mScale = mScale;
        copy.mX = mX;
        copy.mY = mY;
        return copy;
    }

    /** Whether there is anywhere to pan, which is when a drag belongs to this view. */
    boolean canPan() {
        return mWraps || scaledWidth() > mViewWidth + 0.5f || scaledHeight() > mViewHeight + 0.5f;
    }

    /** How far the picture can be panned across, from its left limit. 0 if it cannot. */
    float panRangeX() {
        return Math.max(0, scaledWidth() - mViewWidth);
    }

    /** How far it can be panned down. */
    float panRangeY() {
        return Math.max(0, scaledHeight() - mViewHeight);
    }

    private void clamp() {
        if (!isReady()) {
            return;
        }
        float width = scaledWidth();
        if (mWraps) {
            // Kept within one repeat: whichever repeat is under the left edge is the origin.
            mX = (float) (mX - Math.floor(mX / width) * width);
            if (mX > 0) {
                mX -= width;
            }
        } else {
            mX = clampAxis(mX, width, mViewWidth, mAlignX);
        }
        mY = clampAxis(mY, scaledHeight(), mViewHeight, mAlignY);
    }

    /** Aligns a picture shorter than the view, and keeps a longer one covering it. */
    private float clampAxis(float position, float size, int viewSize, float align) {
        if (size <= viewSize) {
            float aligned = (viewSize - size) * align;
            return mWholePixels ? Math.round(aligned) : aligned;
        }
        return Math.max(viewSize - size, Math.min(0, position));
    }
}
