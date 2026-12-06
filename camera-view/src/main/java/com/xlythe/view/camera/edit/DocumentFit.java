package com.xlythe.view.camera.edit;

import android.graphics.Matrix;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.ui.Motion;

/**
 * How a page found in a picture is shown being squared up in {@link CropView}, in the library's
 * visual language. An outline pulls from the frame onto the page on the shared spring, and as it
 * lands the page squares up into its new frame on the same spring, while the rest of the picture
 * fades under the scrim.
 *
 * <p>Times are in unscaled milliseconds from the start; corners are four points, x then y, in the
 * view's pixels.</p>
 */
final class DocumentFit {
    /** When the page starts squaring up: as the outline lands on it. */
    static final float SQUARE_START_MILLIS = Motion.ARRIVAL * Motion.MORPH_MILLIS;
    /** When it's all over, and the view draws the squared-up picture as it always does. */
    static final float END_MILLIS = SQUARE_START_MILLIS + Motion.MORPH_MILLIS;

    /** Maps the upright picture to the view as it was shown before the fit. */
    @NonNull final Matrix mPictureToView;
    /** The frame's corners before the fit, matched to the page's nearest corners. */
    @NonNull private final float[] mFrom;
    /** The page's corners as shown before the fit. */
    @NonNull final float[] mPage;
    /** The page's corners once squared up. */
    @NonNull private final float[] mTo;

    DocumentFit(@NonNull Matrix pictureToView, @NonNull float[] frame, @NonNull float[] page,
            @NonNull float[] to) {
        mPictureToView = new Matrix(pictureToView);
        mPage = page.clone();
        mFrom = match(frame, mPage);
        mTo = to.clone();
    }

    /** How far the outline has pulled onto the page, from 0 to 1. */
    static float pull(float t) {
        return Motion.spring(Math.min(1f, t / Motion.MORPH_MILLIS));
    }

    /** How far the page has squared up into its new frame, from 0 to 1. */
    static float squared(float t) {
        return Motion.spring(Math.max(0f, Math.min(1f,
                (t - SQUARE_START_MILLIS) / Motion.MORPH_MILLIS)));
    }

    /** The outline at a time: from the frame onto the page, then with the page into its frame. */
    void outline(float t, @NonNull float[] out) {
        float pull = pull(t);
        float squared = squared(t);
        for (int i = 0; i < 8; i++) {
            float onPage = Motion.lerp(mFrom[i], mPage[i], pull);
            out[i] = Motion.lerp(onPage, mTo[i], squared);
        }
    }

    /**
     * Takes the page from where it was shown onto the outline, for drawing the picture through
     * after {@link #mPictureToView}.
     *
     * @return false where the outline has folded over, and no such mapping exists
     */
    boolean warp(@NonNull float[] outline, @NonNull Matrix out) {
        return out.setPolyToPoly(mPage, 0, outline, 0, 4);
    }

    /**
     * The frame's corners in the order that takes each the shortest way to the page's: the four
     * turns of the frame each way round, since a turned or mirrored picture lists its page's
     * corners from another one.
     */
    @NonNull
    static float[] match(@NonNull float[] frame, @NonNull float[] page) {
        float[] best = frame.clone();
        float bestDistance = Float.MAX_VALUE;
        for (int direction = 0; direction < 2; direction++) {
            for (int shift = 0; shift < 4; shift++) {
                float[] candidate = new float[8];
                float distance = 0;
                for (int i = 0; i < 4; i++) {
                    int from = direction == 0 ? (i + shift) % 4 : (shift - i + 4) % 4;
                    candidate[2 * i] = frame[2 * from];
                    candidate[2 * i + 1] = frame[2 * from + 1];
                    distance += (float) Math.hypot(candidate[2 * i] - page[2 * i],
                            candidate[2 * i + 1] - page[2 * i + 1]);
                }
                if (distance < bestDistance) {
                    bestDistance = distance;
                    best = candidate;
                }
            }
        }
        return best;
    }
}
