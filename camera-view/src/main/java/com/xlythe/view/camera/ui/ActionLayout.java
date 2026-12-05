package com.xlythe.view.camera.ui;

import android.graphics.RectF;

import androidx.annotation.AnyThread;
import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * Where a subject's actions go: round buttons beside it, as a text selection's toolbar floats
 * beside the selection. A row above it where there is room, which is where the toolbar goes
 * first; else a row below; else a column at its end, then at its start; else a row over its lower
 * edge. The buttons always stay inside the safe area, centred on the subject as far as that
 * allows, so they follow it.
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
@AnyThread
public final class ActionLayout {
    /** A row above the subject. */
    public static final int ABOVE = 0;
    /** A row below the subject. */
    public static final int BELOW = 1;
    /** A column after the subject, on its right unless the layout runs right to left. */
    public static final int END = 2;
    /** A column before the subject. */
    public static final int START = 3;
    /** A row over the subject's lower edge, when there is room nowhere beside it. */
    public static final int OVER = 4;

    /** Which side of the subject the buttons are on. */
    @IntDef({ABOVE, BELOW, END, START, OVER})
    @Retention(RetentionPolicy.SOURCE)
    public @interface Side {}

    private ActionLayout() {}

    /**
     * How many buttons fit in a line this long.
     *
     * @param length the room along the line
     * @param size a button's diameter
     * @param gap the space between two buttons
     */
    public static int fit(float length, float size, float gap) {
        if (size <= 0f || length < size) {
            return 0;
        }
        return 1 + (int) Math.floor((length - size) / (size + gap));
    }

    /**
     * Lays out buttons beside a subject.
     *
     * @param subject the subject's bounds as drawn
     * @param safe where the buttons may go: the view, less its insets and margin
     * @param count how many buttons, no more than {@link #fit} allows across the safe area
     * @param size a button's diameter
     * @param gap the space between two buttons
     * @param margin the space between the subject and the buttons
     * @param rtl whether the layout runs right to left, which puts its first button on the right
     *     and its end on the left
     * @param out each button's centre, x then y, in order
     * @return which side of the subject they are on
     */
    @Side
    public static int place(@NonNull RectF subject, @NonNull RectF safe, int count, float size,
            float gap, float margin, boolean rtl, @NonNull float[] out) {
        float half = size / 2f;
        float line = count * size + Math.max(0, count - 1) * gap;
        if (line <= safe.width()) {
            float above = subject.top - margin - half;
            if (within(above, half, safe.top, safe.bottom)) {
                row(subject.centerX(), above, safe, count, size, gap, rtl, out);
                return ABOVE;
            }
            float below = subject.bottom + margin + half;
            if (within(below, half, safe.top, safe.bottom)) {
                row(subject.centerX(), below, safe, count, size, gap, rtl, out);
                return BELOW;
            }
        }
        if (line <= safe.height()) {
            float right = subject.right + margin + half;
            float left = subject.left - margin - half;
            boolean rightFits = within(right, half, safe.left, safe.right);
            boolean leftFits = within(left, half, safe.left, safe.right);
            if (rtl ? leftFits : rightFits) {
                column(rtl ? left : right, subject.centerY(), safe, count, size, gap, out);
                return END;
            }
            if (rtl ? rightFits : leftFits) {
                column(rtl ? right : left, subject.centerY(), safe, count, size, gap, out);
                return START;
            }
        }
        float over = clamp(subject.bottom - margin - half, safe.top + half, safe.bottom - half);
        row(subject.centerX(), over, safe, count, size, gap, rtl, out);
        return OVER;
    }

    /** A row centred on {@code x} as far as the safe area allows, at height {@code y}. */
    private static void row(float x, float y, @NonNull RectF safe, int count, float size,
            float gap, boolean rtl, @NonNull float[] out) {
        float line = count * size + Math.max(0, count - 1) * gap;
        float first = clamp(x, safe.left + line / 2f, safe.right - line / 2f) - line / 2f
                + size / 2f;
        for (int i = 0; i < count; i++) {
            int slot = rtl ? count - 1 - i : i;
            out[i * 2] = first + slot * (size + gap);
            out[i * 2 + 1] = y;
        }
    }

    /** A column centred on {@code y} as far as the safe area allows, at {@code x}. */
    private static void column(float x, float y, @NonNull RectF safe, int count, float size,
            float gap, @NonNull float[] out) {
        float line = count * size + Math.max(0, count - 1) * gap;
        float first = clamp(y, safe.top + line / 2f, safe.bottom - line / 2f) - line / 2f
                + size / 2f;
        for (int i = 0; i < count; i++) {
            out[i * 2] = x;
            out[i * 2 + 1] = first + i * (size + gap);
        }
    }

    /** Whether a button centred at {@code middle} lies between {@code min} and {@code max}. */
    private static boolean within(float middle, float half, float min, float max) {
        return middle - half >= min && middle + half <= max;
    }

    /**
     * {@code value} within {@code min} and {@code max}; their middle if there is no room between
     * them.
     */
    private static float clamp(float value, float min, float max) {
        if (max < min) {
            return (min + max) / 2f;
        }
        return Math.max(min, Math.min(max, value));
    }
}
