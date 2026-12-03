package com.xlythe.view.camera.gl;

import com.xlythe.view.camera.ui.Motion;

/**
 * How a face mask comes and goes, in the library's motion. When faces are found it grows from a
 * seed at each face's middle onto the face, with the spring every highlight pulls onto its real
 * shape with. When they are lost it lets go: the pull runs partly backwards as it fades, as a
 * highlight clears. With animations off it is put on and taken off at once.
 *
 * <p>Used on the renderer's thread only.</p>
 */
final class FaceMaskMotion {
    /** When the faces now shown were found, in uptime milliseconds, or -1 while none are. */
    private long mRevealStart = -1;
    /** When the faces went and the mask began to let go, or -1 while they are found. */
    private long mClearStart = -1;
    /** The system's animator duration scale, 0 when animations are off. */
    private float mDurationScale = 1f;
    /** How large the mask is drawn about each face's middle: 1 for the face's own size. */
    private float mScale;
    /** How opaque the mask is drawn, from 0 to 1. */
    private float mOpacity;

    /** Sets the animator duration scale every duration is multiplied by; 0 turns motion off. */
    void setDurationScale(float durationScale) {
        mDurationScale = durationScale;
    }

    /**
     * Moves on to a frame drawn at a time, with faces found in it or not.
     *
     * @return whether the mask is drawn on this frame: while faces are found, and while it lets
     *     go of the last ones
     */
    boolean update(boolean found, long nowMillis) {
        if (found) {
            if (mRevealStart < 0) {
                mRevealStart = nowMillis;
            }
            // Faces found again while letting go are held again, at their full size.
            mClearStart = -1;
            mScale = Motion.pull(Motion.elapsed(nowMillis, mRevealStart, mDurationScale), 0f);
            mOpacity = 1f;
            return true;
        }
        if (mRevealStart < 0) {
            return false;
        }
        if (mClearStart < 0) {
            mClearStart = nowMillis;
        }
        float letGo = Math.min(1f,
                Motion.elapsed(nowMillis, mClearStart, mDurationScale) / Motion.CLEAR_MILLIS);
        if (letGo >= 1f) {
            reset();
            return false;
        }
        mScale = Motion.pull(Motion.elapsed(nowMillis, mRevealStart, mDurationScale), letGo);
        mOpacity = 1f - letGo * letGo * letGo;
        return true;
    }

    /** Forgets the faces shown, so the next found are revealed afresh. */
    void reset() {
        mRevealStart = -1;
        mClearStart = -1;
        mScale = 0f;
        mOpacity = 0f;
    }

    /** How large the mask is drawn about each face's middle, as of the last update. */
    float getScale() {
        return mScale;
    }

    /** How opaque the mask is drawn, as of the last update. */
    float getOpacity() {
        return mOpacity;
    }
}
