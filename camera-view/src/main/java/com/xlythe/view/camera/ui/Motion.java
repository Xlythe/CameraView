package com.xlythe.view.camera.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.os.Build;
import android.provider.Settings;

import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;

/**
 * The library's timings and easing, shared by every overlay it draws, so they all move alike. The
 * durations here are in unscaled milliseconds: each transition multiplies them by the system's
 * animator duration scale, read as it starts, and shows its end at once when that scale is 0.
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class Motion {
    /** How long a lifted loop takes to close up, in milliseconds. */
    public static final long CLOSE_MILLIS = 280;
    /** How long a shimmer takes to run once round a waiting line, in milliseconds. */
    public static final long SHIMMER_MILLIS = 1100;
    /** How long a waiting line's glow takes to breathe in and out, in milliseconds. */
    public static final long BREATH_MILLIS = 1600;
    /** How long a highlight takes to pull onto the real shape it found, in milliseconds. */
    public static final long MORPH_MILLIS = 900;
    /** How long light from a tap takes to spread through what it found, in milliseconds. */
    public static final long RIPPLE_MILLIS = 760;
    /** How long the scrim takes to dim what isn't the subject, in milliseconds. */
    public static final long SCRIM_MILLIS = 450;
    /** When the light sweeps across a revealed subject, after the reveal starts, in ms. */
    public static final long SWEEP_DELAY_MILLIS = 520;
    /** How long the light takes to sweep across a revealed subject, in milliseconds. */
    public static final long SWEEP_MILLIS = 800;
    /** How quickly colours stop flowing once something settles, in milliseconds. */
    public static final long SETTLE_MILLIS = 320;
    /** How long a reveal lasts, to the end of its sweep, in milliseconds. */
    public static final long REVEAL_MILLIS = SWEEP_DELAY_MILLIS + SWEEP_MILLIS;
    /** How long a highlight takes to let go and fade away when cleared, in milliseconds. */
    public static final long CLEAR_MILLIS = 360;
    /** How long an abandoned gesture takes to fade away, in milliseconds. */
    public static final long FADE_MILLIS = 220;
    /** How long a waiting gesture waits for its answer before it lets go, in milliseconds. */
    public static final long WAIT_TIMEOUT_MILLIS = 12000;
    /** How far through the pull a highlight lands on its subject: the moment of the tick. */
    public static final float ARRIVAL = 0.62f;
    /**
     * How far back towards where it came from a highlight goes as it clears: the reveal run partly
     * backwards, so letting go reads as the opposite of catching hold.
     */
    public static final float CLEAR_REVERSE = 0.6f;
    /** How many times a second colours flow along a live line. */
    public static final float FLOW_PER_SECOND = 0.7f;
    /** The time passed in when animations are off, past the end of every transition. */
    public static final float ENDED = 1e9f;
    /** How wide the bloom at arrival is in time, in milliseconds either side of its peak. */
    private static final float BLOOM_WIDTH_MILLIS = 170f;

    private Motion() {}

    /** The system's animator duration scale for this process, 0 when animations are off. */
    public static float durationScale(@NonNull Context context) {
        if (Build.VERSION.SDK_INT >= 33) {
            return ValueAnimator.getDurationScale();
        }
        if (Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled()) {
            // Off for this process, which battery saver does without touching the setting.
            return 0f;
        }
        if (Build.VERSION.SDK_INT >= 17) {
            return Settings.Global.getFloat(context.getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
        }
        // Animators had no scale to turn them off with before API 17 kept it here.
        return 1f;
    }

    /**
     * How far into a transition {@code now} is, in its unscaled milliseconds; far past its end
     * when animations are off.
     */
    public static float elapsed(long now, long start, float scale) {
        if (scale <= 0f) {
            return ENDED;
        }
        return Math.max(0f, (now - start) / scale);
    }

    /**
     * A spring pulling from 0 to 1 over a span of 1: quick through the middle, a touch past the
     * end and back, and still by the end of the span.
     */
    public static float spring(float t) {
        if (t >= 1f) {
            return 1f;
        }
        if (t <= 0f) {
            return 0f;
        }
        double damping = 0.74;
        double frequency = 5.6;
        double damped = frequency * Math.sqrt(1 - damping * damping);
        double decay = Math.exp(-damping * frequency * t);
        float free = (float) (1 - decay * (Math.cos(damped * t)
                + damping * frequency / damped * Math.sin(damped * t)));
        // What's left of the swing is drawn in over the last quarter, so the span ends at rest
        // rather than snapping the last couple of percent.
        return lerp(free, 1f, smoothstep(0.75f, 1f, t));
    }

    /**
     * How far a highlight has come from where it started onto its subject: the spring on the way
     * in, and partly back as it lets go.
     *
     * @param t how far into the reveal, in unscaled milliseconds
     * @param letGo how far through clearing, from 0 to 1
     */
    public static float pull(float t, float letGo) {
        // Back at a pace that reads before it fades, which it does mostly at the end.
        float back = CLEAR_REVERSE * letGo * letGo * (3 - 2 * letGo);
        return spring(Math.min(1f, t / MORPH_MILLIS)) * (1f - back);
    }

    /** How strong the bloom of a highlight landing is, peaking at the moment it lands. */
    public static float bloom(float t) {
        return (float) Math.exp(-sq((t - ARRIVAL * MORPH_MILLIS) / BLOOM_WIDTH_MILLIS));
    }

    /**
     * How far colours have flowed once something started settling: on from where they were, at a
     * speed that eases to a stop.
     *
     * @param from how far they had flowed as it started, in cycles
     * @param t how long ago it started, in unscaled milliseconds
     */
    public static float settlingFlow(float from, float t) {
        return from + FLOW_PER_SECOND * SETTLE_MILLIS / 1000f
                * (1f - (float) Math.exp(-t / SETTLE_MILLIS));
    }

    public static float lerp(float from, float to, float amount) {
        return from + (to - from) * amount;
    }

    public static float sq(float value) {
        return value * value;
    }

    public static float smoothstep(float from, float to, float value) {
        if (to <= from) {
            return value >= to ? 1f : 0f;
        }
        float t = Math.max(0f, Math.min(1f, (value - from) / (to - from)));
        return t * t * (3 - 2 * t);
    }

    public static float easeOut(float t) {
        float u = 1f - Math.max(0f, Math.min(1f, t));
        return 1f - u * u * u;
    }

    public static float easeInOut(float t) {
        t = Math.max(0f, Math.min(1f, t));
        return t < 0.5f ? 4 * t * t * t : 1f - (float) Math.pow(-2 * t + 2, 3) / 2f;
    }

    /** Eases out past 1 a little and back, as something thrown open does. */
    public static float easeOutBack(float t) {
        t = Math.max(0f, Math.min(1f, t));
        float c = 1.6f;
        float u = t - 1f;
        return 1f + (c + 1f) * u * u * u + c * u * u;
    }
}
