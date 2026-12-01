package com.xlythe.view.camera;

import android.util.Range;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;

/**
 * What every backend decides the same way about a slow-motion recording: which frame rates to
 * offer, which of a camera's ranges to ask for, and which of its sizes to record at.
 *
 * <p>A camera publishes its high-speed choices as frame rate ranges and the sizes each one runs
 * at. A rate is offered once however many ranges reach it, and recorded through the range that
 * holds it: a camera free to drop its rate in a dim room writes the file as if every frame came
 * on time, so the recording plays back faster than it was shot.</p>
 */
@RequiresApi(21)
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class SlowMotion {
    /**
     * The frame rate a slow-motion recording plays back at on every backend, which is what makes
     * a rate a slowdown: CameraX encodes slow motion at thirty, and Camera2 asks MediaRecorder for
     * the same.
     */
    public static final int PLAYBACK_FRAME_RATE = 30;

    private SlowMotion() {}

    /**
     * The frame rates the ranges reach, slowest first, each once.
     *
     * <p>Only rates more than twice the playback rate count. MediaRecorder retimes the frames it is
     * given only past that point and records anything slower as it came, and a camera's high-speed
     * ranges start at 120 anyway.</p>
     */
    @NonNull
    public static List<Integer> frameRates(@Nullable Collection<Range<Integer>> ranges) {
        if (ranges == null) {
            return Collections.emptyList();
        }
        TreeSet<Integer> rates = new TreeSet<>();
        for (Range<Integer> range : ranges) {
            if (range != null && range.getUpper() > 2 * PLAYBACK_FRAME_RATE) {
                rates.add(range.getUpper());
            }
        }
        return Collections.unmodifiableList(new ArrayList<>(rates));
    }

    /**
     * The range to ask for to record at a frame rate: the one fixed at it where the camera has
     * one, and otherwise one that reaches it, or null where none does.
     */
    @Nullable
    public static Range<Integer> rangeFor(@Nullable Collection<Range<Integer>> ranges,
            int frameRate) {
        if (ranges == null) {
            return null;
        }
        Range<Integer> reaching = null;
        for (Range<Integer> range : ranges) {
            if (range == null || range.getUpper() != frameRate) {
                continue;
            }
            if (range.getLower() == frameRate) {
                return range;
            }
            if (reaching == null || range.getLower() > reaching.getLower()) {
                reaching = range;
            }
        }
        return reaching;
    }

    /**
     * The size to record at: the largest no taller than the quality allows, or the smallest where
     * every size is taller. Null where there are none.
     */
    @Nullable
    public static Size sizeFor(@Nullable Collection<Size> sizes,
            @NonNull CameraView.Quality quality) {
        if (sizes == null) {
            return null;
        }
        int tallest = tallestFor(quality);
        Size best = null;
        Size smallest = null;
        for (Size size : sizes) {
            if (smallest == null || pixels(size) < pixels(smallest)) {
                smallest = size;
            }
            if (Math.min(size.getWidth(), size.getHeight()) <= tallest
                    && (best == null || pixels(size) > pixels(best))) {
                best = size;
            }
        }
        return best != null ? best : smallest;
    }

    /** How many lines tall a frame at this quality may be, counted along its short side. */
    static int tallestFor(@NonNull CameraView.Quality quality) {
        switch (quality) {
            case LOW:
                return 480;
            case MEDIUM:
                return 720;
            case HIGH:
                return 1080;
            case MAX:
            default:
                return Integer.MAX_VALUE;
        }
    }

    private static long pixels(@NonNull Size size) {
        return (long) size.getWidth() * size.getHeight();
    }
}
