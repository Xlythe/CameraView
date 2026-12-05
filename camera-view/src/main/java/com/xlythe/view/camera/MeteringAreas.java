package com.xlythe.view.camera;

import android.graphics.Rect;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Where auto-exposure meters for each {@link CameraView.Metering}, in the coordinates
 * {@link CameraView#focus(Rect, Rect)} takes: -1000 to 1000 across the preview each way.
 *
 * <p>Each backend turns these into its own regions, and the weights are the old camera API's and
 * Camera2's, from 1 to 1000. A camera that weighs no regions, as CameraX does, takes only the
 * first, which is always the one that matters most.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
@AnyThread
public final class MeteringAreas {
    /** The edge of the coordinate space, each way. */
    private static final int EDGE = 1000;

    /** Half the side of the middle a centre-weighted metering favours: the middle 40%. */
    private static final int CENTER_HALF_SIDE = 400;

    /**
     * Half the side of a spot: 4% of the preview across, about the size of a camera app's spot
     * reticle.
     */
    private static final int SPOT_HALF_SIDE = 40;

    /** The heaviest weight a region can carry. */
    public static final int MAX_WEIGHT = 1000;

    /**
     * The weight of the whole frame behind a centre-weighted middle: a tenth of the middle's,
     * so the edges still count.
     */
    private static final int SURROUND_WEIGHT = 100;

    private MeteringAreas() {}

    /** One region to meter, and how much it counts. */
    public static final class Area {
        /** The region, in {@link CameraView#focus(Rect, Rect)}'s coordinates. */
        @NonNull public final Rect rect;

        /** How much it counts, from 1 to {@link #MAX_WEIGHT}. */
        public final int weight;

        Area(@NonNull Rect rect, int weight) {
            this.rect = rect;
            this.weight = weight;
        }

        @Override
        public boolean equals(@Nullable Object other) {
            return other instanceof Area && ((Area) other).rect.equals(rect)
                    && ((Area) other).weight == weight;
        }

        @Override
        public int hashCode() {
            return 31 * rect.hashCode() + weight;
        }

        @NonNull
        @Override
        public String toString() {
            return rect.toShortString() + " x" + weight;
        }
    }

    /**
     * The regions auto-exposure meters, heaviest first.
     *
     * @param metering how the app asked for the scene to be metered
     * @param focused the metering area of the point last focused on, or null for none
     * @param maxAreas how many regions the camera takes at once
     * @return the regions, or none to leave metering to the camera
     */
    @NonNull
    public static List<Area> forMetering(@NonNull CameraView.Metering metering,
            @Nullable Rect focused, int maxAreas) {
        if (maxAreas <= 0) {
            return Collections.emptyList();
        }
        List<Area> areas = new ArrayList<>();
        switch (metering) {
            case CENTER_WEIGHTED:
                areas.add(new Area(new Rect(-CENTER_HALF_SIDE, -CENTER_HALF_SIDE,
                        CENTER_HALF_SIDE, CENTER_HALF_SIDE), MAX_WEIGHT));
                if (maxAreas >= 2) {
                    areas.add(new Area(new Rect(-EDGE, -EDGE, EDGE, EDGE), SURROUND_WEIGHT));
                }
                break;
            case SPOT:
                int x = focused == null ? 0 : focused.centerX();
                int y = focused == null ? 0 : focused.centerY();
                areas.add(new Area(spotAt(x, y), MAX_WEIGHT));
                break;
            case MATRIX:
            default:
                // The camera meters the whole frame itself, except where a tap asked otherwise,
                // as it always has.
                if (focused != null) {
                    areas.add(new Area(new Rect(focused), MAX_WEIGHT));
                }
                break;
        }
        return areas;
    }

    /** A spot centred on a point, moved in from the edges rather than cut off by them. */
    @NonNull
    static Rect spotAt(int x, int y) {
        int centerX = Math.max(-EDGE + SPOT_HALF_SIDE, Math.min(EDGE - SPOT_HALF_SIDE, x));
        int centerY = Math.max(-EDGE + SPOT_HALF_SIDE, Math.min(EDGE - SPOT_HALF_SIDE, y));
        return new Rect(centerX - SPOT_HALF_SIDE, centerY - SPOT_HALF_SIDE,
                centerX + SPOT_HALF_SIDE, centerY + SPOT_HALF_SIDE);
    }
}
