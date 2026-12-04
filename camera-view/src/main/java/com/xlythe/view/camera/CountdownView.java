package com.xlythe.view.camera;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.text.TextPaint;
import android.text.style.TextAppearanceSpan;
import android.util.TypedValue;
import android.view.View;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StyleRes;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;
import androidx.core.view.ViewCompat;

import java.text.NumberFormat;

/**
 * The count {@link CameraView} shows while a delayed capture waits: a large number in the middle
 * of the preview, which fades in, then fades and shrinks away, once for each number shown.
 *
 * <p>The number is formatted for the locale. Its typeface and colour come from a text
 * appearance, the theme's {@code textAppearanceLarge} unless the layout names another, at a size
 * set by the preview rather than the appearance, with a soft shadow so it reads on any scene.</p>
 */
final class CountdownView extends View {
    /** How long one number takes to come and go. */
    static final long NUMBER_MILLIS = 900;

    /** The share of a number's time spent fading in; the rest it spends fading out. */
    private static final float FADE_IN_SHARE = 0.15f;

    /** A number's height, as a fraction of the preview's shorter side. */
    private static final float TEXT_FRACTION = 0.3f;

    /** How small a number has shrunk to by the time it has gone. */
    private static final float END_SCALE = 0.6f;

    /** How far the shadow spreads, in dp. */
    private static final float SHADOW_RADIUS_DP = 6f;

    /** How far below the number the shadow falls, in dp. */
    private static final float SHADOW_DROP_DP = 1.5f;

    /** The shadow's colour. */
    @ColorInt
    private static final int SHADOW_COLOR = 0x99000000;

    /** The number's colour when the text appearance has none. */
    @ColorInt
    static final int FALLBACK_COLOR = 0xFFFFFFFF;

    /** Draws the number. */
    private final TextPaint mPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);

    /** How far the shadow spreads, in pixels. */
    private final float mShadowRadius;

    /** How far below the number the shadow falls, in pixels. */
    private final float mShadowDrop;

    /** The part of the view the preview shows in, whose middle the number sits in. */
    private final RectF mArea = new RectF();

    /** Formats the number for the locale. */
    private final NumberFormat mFormat = NumberFormat.getIntegerInstance();

    /** The number's colour, from the text appearance. */
    @ColorInt
    private int mColor = FALLBACK_COLOR;

    /** The number showing, formatted, or null for none. */
    @Nullable
    private String mText;

    /** When the number showing appeared, in {@link SystemClock#uptimeMillis()}. */
    private long mShownAt;

    /** A moment to draw at instead of now, for tests; -1 to follow the clock. */
    private long mFrozenTime = -1;

    CountdownView(@NonNull Context context) {
        super(context);
        mPaint.setTextAlign(Paint.Align.CENTER);
        float density = getResources().getDisplayMetrics().density;
        mShadowRadius = SHADOW_RADIUS_DP * density;
        mShadowDrop = SHADOW_DROP_DP * density;
        TypedValue value = new TypedValue();
        if (context.getTheme().resolveAttribute(android.R.attr.textAppearanceLarge, value, true)
                && value.resourceId != 0) {
            setTextAppearance(value.resourceId);
        }
    }

    /** Takes the number's typeface and colour from a text appearance. */
    @UiThread
    void setTextAppearance(@StyleRes int appearance) {
        TextAppearanceSpan span = new TextAppearanceSpan(getContext(), appearance);
        span.updateMeasureState(mPaint);
        ColorStateList colors = span.getTextColor();
        mColor = colors != null ? colors.getDefaultColor() : FALLBACK_COLOR;
        invalidate();
    }

    @ColorInt
    int getColor() {
        return mColor;
    }

    /** Sets where the preview shows in this view, so the number sits in its middle. */
    @UiThread
    void setArea(float left, float top, float right, float bottom) {
        mArea.set(left, top, right, bottom);
        invalidate();
    }

    /** Shows a number of seconds, which then fades away by itself. */
    @UiThread
    void show(int seconds) {
        mText = mFormat.format(seconds);
        mShownAt = SystemClock.uptimeMillis();
        ViewCompat.postInvalidateOnAnimation(this);
    }

    /** Takes away whatever number shows. */
    @UiThread
    void clear() {
        mText = null;
        invalidate();
    }

    /** The number showing, formatted, or null, for tests. */
    @VisibleForTesting
    @Nullable
    String getText() {
        return mText;
    }

    /** Draws as if this long after the number appeared, rather than now, for tests. */
    @VisibleForTesting
    void freezeAt(long millisAfterShown) {
        mFrozenTime = millisAfterShown;
        invalidate();
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        String text = mText;
        if (text == null) {
            return;
        }
        long elapsed = mFrozenTime >= 0 ? mFrozenTime : SystemClock.uptimeMillis() - mShownAt;
        float progress = elapsed / (float) NUMBER_MILLIS;
        if (progress >= 1f) {
            return;
        }
        float alpha = progress < FADE_IN_SHARE ? progress / FADE_IN_SHARE
                : 1f - (progress - FADE_IN_SHARE) / (1f - FADE_IN_SHARE);
        float scale = 1f - (1f - END_SCALE) * progress;
        float left = mArea.isEmpty() ? 0 : mArea.left;
        float top = mArea.isEmpty() ? 0 : mArea.top;
        float width = mArea.isEmpty() ? getWidth() : mArea.width();
        float height = mArea.isEmpty() ? getHeight() : mArea.height();
        mPaint.setTextSize(Math.min(width, height) * TEXT_FRACTION * scale);
        float shown = Math.max(0f, Math.min(1f, alpha));
        mPaint.setColor(mColor);
        mPaint.setAlpha(Math.round(shown * Color.alpha(mColor)));
        // The shadow fades with the number, or it would linger as a smudge.
        mPaint.setShadowLayer(mShadowRadius, 0, mShadowDrop,
                Color.argb(Math.round(shown * Color.alpha(SHADOW_COLOR)), 0, 0, 0));
        // Centred on its digits' height rather than its line's, so it sits in the middle.
        float baseline = top + height / 2f - (mPaint.ascent() + mPaint.descent()) / 2f;
        canvas.drawText(text, left + width / 2f, baseline, mPaint);
        if (mFrozenTime < 0) {
            ViewCompat.postInvalidateOnAnimation(this);
        }
    }
}
