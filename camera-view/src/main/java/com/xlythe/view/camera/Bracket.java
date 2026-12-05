package com.xlythe.view.camera;

import android.net.Uri;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;

import java.io.File;
import java.util.Arrays;

/**
 * A series of pictures, each a step apart in exposure or in focus, for
 * {@link CameraView#takeBracket}: the darker and brighter frames an HDR merge is made from, or the
 * slices of a focus stack.
 */
public final class Bracket {
    /** What a bracket's steps change from one picture to the next. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public enum Kind {
        /** Each step is an exposure, in stops from the camera's own. */
        EXPOSURE,
        /** Each step is a focus distance, in diopters. */
        FOCUS
    }

    /** What the steps change. */
    @NonNull private final Kind mKind;

    /** The steps, one picture each, in the order they are taken. */
    @NonNull private final float[] mSteps;

    private Bracket(@NonNull Kind kind, @NonNull float[] steps) {
        if (steps.length == 0) {
            throw new IllegalArgumentException("A bracket takes at least one step");
        }
        mKind = kind;
        mSteps = steps.clone();
    }

    /**
     * One picture per step, each exposed that many stops from what the camera meters, such as
     * {@code exposure(-2, 0, 2)} for an HDR merge. The camera holds the ISO and changes the
     * exposure time, raising or lowering the ISO only where the time runs out of range; a camera
     * that cannot expose by hand steps its exposure compensation instead.
     */
    @NonNull
    public static Bracket exposure(@NonNull float... evSteps) {
        return new Bracket(Kind.EXPOSURE, evSteps);
    }

    /**
     * One picture per step, each focused at that many diopters (one over the distance in metres),
     * from 0, infinity, to {@link CameraView#getMinimumFocusDistance()}, for a focus stack. Only a
     * camera with {@link CameraView#isManualFocusSupported()} takes one.
     */
    @NonNull
    public static Bracket focus(@NonNull float... diopters) {
        return new Bracket(Kind.FOCUS, diopters);
    }

    /** What the steps change. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @NonNull
    public Kind getKind() {
        return mKind;
    }

    /** The steps, in the order the pictures are taken. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @NonNull
    public float[] getSteps() {
        return mSteps.clone();
    }

    @NonNull
    @Override
    public String toString() {
        return "Bracket{" + mKind + " " + Arrays.toString(mSteps) + "}";
    }

    /** Hears a bracket's pictures, and its end, on the main thread. */
    public interface Callback {
        /**
         * A picture has been written into the directory the bracket was given.
         *
         * @param step what it was taken at: the stops from the metered exposure, or the
         *     diopters, as the camera could take it, which may differ from the step asked for
         */
        @MainThread
        default void onBracketImageCaptured(@NonNull File file, float step) {}

        /**
         * A picture has been filed in the gallery.
         *
         * @param step what it was taken at, as for {@link #onBracketImageCaptured}
         */
        @MainThread
        default void onBracketImageSaved(@NonNull Uri uri, float step) {}

        /**
         * The bracket is over, and count pictures arrived: fewer than its steps where some
         * failed, and 0 where it could not start. Nothing arrives after this.
         */
        @MainThread
        void onBracketFinished(int count);
    }
}
