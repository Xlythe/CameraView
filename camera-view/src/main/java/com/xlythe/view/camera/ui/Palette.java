package com.xlythe.view.camera.ui;

import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Color;
import android.os.Build;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;

/**
 * The library's colours, taken from the theme: the highlight ({@code colorControlActivated})
 * flowing into the theme's second colour ({@code colorAccent} or {@code colorPrimary}) and a third
 * hue, round and round, each drawn vivid enough to read as light.
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class Palette {
    /** How far a line's core is mixed towards white, which makes it read as light. */
    public static final float CORE_WHITE = 0.4f;
    /** The least saturation a theme colour needs to join the palette rather than read as grey. */
    private static final float MIN_HUE_SATURATION = 0.15f;
    /** The least brightness a theme colour needs to join the palette rather than read as black. */
    private static final float MIN_HUE_VALUE = 0.2f;
    /** How far apart, summed over red, green and blue, two colours must be to count as two. */
    private static final int DISTINCT = 60;
    /** How far round the colour wheel the second colour is, when the theme has none of its own. */
    private static final float SECOND_TURN = 42f;
    /** How far round the colour wheel the third colour is. */
    private static final float THIRD_TURN = -38f;

    /** The colours a line's colour flows through, round and round. */
    private final int[] mColours = new int[3];
    /** The theme's second colour, which the highlight flows into, or 0 for none. */
    @ColorInt
    private final int mThemeSecond;
    /** The highlight, as given, before it's made vivid. */
    @ColorInt
    private int mHighlight;

    /** The theme's palette. */
    public Palette(@NonNull Context context) {
        int highlight = Build.VERSION.SDK_INT >= 21
                ? themeColor(context, android.R.attr.colorControlActivated, Color.WHITE)
                : Color.WHITE;
        mThemeSecond = Build.VERSION.SDK_INT >= 21 ? second(context, highlight) : 0;
        setHighlight(highlight);
    }

    /** Leads the palette with another colour; the theme's second colour still follows it. */
    public void setHighlight(@ColorInt int color) {
        mHighlight = color | 0xFF000000;
        int second = mThemeSecond != 0 && distance(mThemeSecond, mHighlight) > DISTINCT
                ? mThemeSecond : rotateHue(mHighlight, SECOND_TURN);
        mColours[0] = vivid(mHighlight);
        mColours[1] = vivid(second);
        mColours[2] = vivid(rotateHue(mHighlight, THIRD_TURN));
    }

    /** The highlight, as given. */
    @ColorInt
    public int getHighlight() {
        return mHighlight;
    }

    /** The highlight, made vivid: the colour of light drawn without flowing colours. */
    @ColorInt
    public int lead() {
        return mColours[0];
    }

    /** The palette's colour at a point of its cycle, which repeats every 1. */
    @ColorInt
    public int at(float phase) {
        float p = (phase - (float) Math.floor(phase)) * mColours.length;
        int i = Math.min(mColours.length - 1, (int) p);
        float f = p - i;
        f = f * f * (3 - 2 * f);
        return mix(mColours[i], mColours[(i + 1) % mColours.length], f);
    }

    /** A line's core in a palette colour: mixed towards white, more so where it's white-hot. */
    @ColorInt
    public static int core(@ColorInt int color, float heat) {
        return mix(color, Color.WHITE, CORE_WHITE + (1f - CORE_WHITE) * Math.min(1f, heat) * 0.85f);
    }

    /** A light wash for passing through a subject: the highlight, mostly white. */
    @ColorInt
    public int wash() {
        return mix(mHighlight, Color.WHITE, 0.65f);
    }

    /** A colour at its hue, saturated and bright enough to read as light; a grey stays grey. */
    @ColorInt
    public static int vivid(@ColorInt int color) {
        float[] hsv = new float[3];
        Color.colorToHSV(color, hsv);
        if (hsv[1] < 0.06f) {
            return color;
        }
        hsv[1] = Math.max(hsv[1], 0.7f);
        hsv[2] = Math.max(hsv[2], 0.95f);
        return Color.HSVToColor(hsv);
    }

    /** A colour turned round the colour wheel. */
    @ColorInt
    public static int rotateHue(@ColorInt int color, float degrees) {
        float[] hsv = new float[3];
        Color.colorToHSV(color, hsv);
        hsv[0] = (hsv[0] + degrees + 360f) % 360f;
        return Color.HSVToColor(Color.alpha(color), hsv);
    }

    /** Mixes one opaque colour into another. */
    @ColorInt
    public static int mix(@ColorInt int from, @ColorInt int to, float amount) {
        return Color.rgb(Math.round(Motion.lerp(Color.red(from), Color.red(to), amount)),
                Math.round(Motion.lerp(Color.green(from), Color.green(to), amount)),
                Math.round(Motion.lerp(Color.blue(from), Color.blue(to), amount)));
    }

    /** A colour at an opacity, out of 1. */
    @ColorInt
    public static int withAlpha(@ColorInt int color, float alpha) {
        return (Math.round(255 * alpha) << 24) | (color & 0x00FFFFFF);
    }

    /** A colour from the theme, or the fallback if the theme has none. */
    @ColorInt
    public static int themeColor(@NonNull Context context, int attribute, @ColorInt int fallback) {
        TypedArray array = context.obtainStyledAttributes(new int[] {attribute});
        try {
            return array.getColor(0, fallback);
        } finally {
            array.recycle();
        }
    }

    /** A number from the theme, or the fallback if the theme has none. */
    public static float themeFloat(@NonNull Context context, int attribute, float fallback) {
        TypedArray array = context.obtainStyledAttributes(new int[] {attribute});
        try {
            return array.getFloat(0, fallback);
        } finally {
            array.recycle();
        }
    }

    /** The theme's second colour that differs from the highlight, or 0 if there is none. */
    @RequiresApi(21)
    @ColorInt
    private static int second(@NonNull Context context, @ColorInt int highlight) {
        return second(themeColor(context, android.R.attr.colorAccent, 0),
                themeColor(context, android.R.attr.colorPrimary, 0), highlight);
    }

    /**
     * The first of the theme's accent and primary colours that has a hue of its own and differs
     * from the highlight, or 0 if neither does. A dark theme's grey primary would otherwise
     * glow as a dark band.
     */
    @VisibleForTesting
    @ColorInt
    static int second(@ColorInt int accent, @ColorInt int primary, @ColorInt int highlight) {
        for (int colour : new int[] {accent, primary}) {
            if (colour != 0 && hasHue(colour) && distance(colour, highlight) > DISTINCT) {
                return colour;
            }
        }
        return 0;
    }

    /** Whether a colour is saturated and bright enough to have a hue that reads as light. */
    private static boolean hasHue(@ColorInt int colour) {
        float[] hsv = new float[3];
        Color.colorToHSV(colour, hsv);
        return hsv[1] >= MIN_HUE_SATURATION && hsv[2] >= MIN_HUE_VALUE;
    }

    /** How far apart two colours are, summed over red, green and blue. */
    private static int distance(@ColorInt int a, @ColorInt int b) {
        return Math.abs(Color.red(a) - Color.red(b)) + Math.abs(Color.green(a) - Color.green(b))
                + Math.abs(Color.blue(a) - Color.blue(b));
    }
}
