package com.xlythe.view.camera.edit;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.media3.common.OverlaySettings;
import androidx.media3.common.VideoCompositorSettings;
import androidx.media3.common.util.Size;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.effect.StaticOverlaySettings;

import java.util.List;

/**
 * Where each clip of a crossfaded join sits in the output, and how the two layers it is drawn on
 * are mixed.
 *
 * <p>A crossfade needs two clips at once, so clips alternate between two sequences that play
 * side by side: the even clips on layer 0, which media3's compositor draws on top, and the odd
 * ones on layer 1 beneath. Each clip starts a crossfade before the one before it ends, and each
 * layer is padded with gaps between and after its clips. Layer 1 is always drawn opaque; layer
 * 0 is drawn as opaque as its clip's share of the picture: fully while it plays alone, not at all
 * in its gaps, and rising or falling across a crossfade. Blending one over the other that way
 * gives each clip exactly its share.</p>
 */
@OptIn(markerClass = UnstableApi.class)
final class VideoEditTimeline implements VideoCompositorSettings {
    /** The layer media3 draws on top, which holds the even clips. */
    static final int TOP = 0;

    /** Where each clip starts in the output, in microseconds. */
    @NonNull private final long[] mStartsUs;
    /** How long each clip plays in the output, in microseconds. */
    @NonNull private final long[] mDurationsUs;
    /** How long each crossfade lasts, in microseconds, after shortening to fit. */
    private final long mCrossfadeUs;

    private VideoEditTimeline(@NonNull long[] startsUs, @NonNull long[] durationsUs,
            long crossfadeUs) {
        mStartsUs = startsUs;
        mDurationsUs = durationsUs;
        mCrossfadeUs = crossfadeUs;
    }

    /**
     * Lays out clips of these lengths in the output, each fading into the next over a time, which
     * is shortened to half of the shortest clip so that no clip fades in and out at once.
     */
    @AnyThread
    @NonNull
    static VideoEditTimeline of(@NonNull long[] durationsUs, long crossfadeUs) {
        long crossfade = Math.max(0, crossfadeUs);
        for (long duration : durationsUs) {
            crossfade = Math.min(crossfade, duration / 2);
        }
        long[] starts = new long[durationsUs.length];
        for (int i = 1; i < durationsUs.length; i++) {
            starts[i] = starts[i - 1] + durationsUs[i - 1] - crossfade;
        }
        return new VideoEditTimeline(starts, durationsUs.clone(), crossfade);
    }

    /** The layer a clip is drawn on. */
    @AnyThread
    static int layerOf(int clip) {
        return clip % 2;
    }

    @AnyThread
    int clipCount() {
        return mStartsUs.length;
    }

    @AnyThread
    long crossfadeUs() {
        return mCrossfadeUs;
    }

    @AnyThread
    long startUs(int clip) {
        return mStartsUs[clip];
    }

    @AnyThread
    long durationUs(int clip) {
        return mDurationsUs[clip];
    }

    /** How long the output lasts, in microseconds. */
    @AnyThread
    long totalUs() {
        int last = mStartsUs.length - 1;
        return last < 0 ? 0 : mStartsUs[last] + mDurationsUs[last];
    }

    /** How long a clip's layer is empty before it, since the layer's clip before it ended. */
    @AnyThread
    long gapBeforeUs(int clip) {
        long previousEnd = clip < 2 ? 0 : mStartsUs[clip - 2] + mDurationsUs[clip - 2];
        return mStartsUs[clip] - previousEnd;
    }

    /** How long a layer is empty after its last clip, until the output ends. */
    @AnyThread
    long gapAfterUs(int layer) {
        int last = mStartsUs.length - 1;
        if (layerOf(last) != layer) {
            last--;
        }
        return last < 0 ? totalUs() : totalUs() - mStartsUs[last] - mDurationsUs[last];
    }

    /** How opaque the top layer is drawn at a moment of the output, from 0 to 1. */
    @AnyThread
    float topOpacityAt(long timeUs) {
        int last = mStartsUs.length - 1;
        for (int clip = 0; clip <= last; clip += 2) {
            long start = mStartsUs[clip];
            long end = start + mDurationsUs[clip];
            boolean lastShown = clip == last && timeUs >= end;
            if ((timeUs < start || timeUs >= end) && !lastShown) {
                continue;
            }
            if (clip > 0 && mCrossfadeUs > 0 && timeUs < start + mCrossfadeUs) {
                return (timeUs - start) / (float) mCrossfadeUs;
            }
            if (clip < last && mCrossfadeUs > 0 && timeUs >= mStartsUs[clip + 1]) {
                return 1f - (timeUs - mStartsUs[clip + 1]) / (float) mCrossfadeUs;
            }
            return 1f;
        }
        return 0f;
    }

    @NonNull
    @Override
    public Size getOutputSize(@NonNull List<Size> inputSizes) {
        return VideoCompositorSettings.DEFAULT.getOutputSize(inputSizes);
    }

    @NonNull
    @Override
    public OverlaySettings getOverlaySettings(int inputId, long presentationTimeUs) {
        float opacity = inputId == TOP ? topOpacityAt(presentationTimeUs) : 1f;
        return new StaticOverlaySettings.Builder().setAlphaScale(opacity).build();
    }
}
