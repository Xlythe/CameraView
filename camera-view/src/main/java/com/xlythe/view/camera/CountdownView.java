package com.xlythe.view.camera;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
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

import com.xlythe.view.camera.ui.Haptics;
import com.xlythe.view.camera.ui.LightLine;
import com.xlythe.view.camera.ui.Motion;
import com.xlythe.view.camera.ui.Palette;

import java.text.NumberFormat;

/**
 * The count {@link CameraView} shows while a delayed capture waits: a large number in the middle
 * of the preview, which fades in, then fades and shrinks away, once for each number shown.
 *
 * <p>The number is formatted for the locale. Its typeface and colour come from a text
 * appearance, the theme's {@code textAppearanceLarge} unless the layout names another, at a size
 * set by the preview rather than the appearance, with a soft shadow so it reads on any scene.</p>
 *
 * <p>It is drawn in the library's visual language: the number as light, with a glow in its own
 * colour that blooms as each second starts, and a ring of the same light round it that drains as
 * the second runs out. Each number settles in on the shared spring and lets go as the next is
 * due, and the last second ticks once. With the system's animations off, the number and its ring
 * simply show for their second.</p>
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

    /** How much larger a number starts than it settles. */
    private static final float ENTRY_SCALE = 1.25f;

    /** How long a number takes to settle in: half the shared pull, as a second is short. */
    private static final float ENTER_MILLIS = Motion.MORPH_MILLIS / 2f;

    /** The ring's radius, against the number's size. */
    private static final float RING_FRACTION = 0.62f;

    /** How wide the ring's stroke is, in dp. */
    private static final float RING_DP = 2f;

    /** How opaque the glow round the number and the ring is. */
    private static final float GLOW_ALPHA = 0.45f;

    /** How wide the bloom as a second starts is in time, after it starts, in ms. */
    private static final float BLOOM_MILLIS = 170f;

    /** How much brighter the glow is as a second starts. */
    private static final float BLOOM_GLOW = 0.8f;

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

    /** Draws the glow round the number and its ring. */
    private final LightLine mLight;

    /** Draws the ring's stroke. */
    private final Paint mRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** The number's outline, for its glow; reused. */
    private final Path mGlyphs = new Path();

    /** The ring, for its glow; reused. */
    private final Path mRing = new Path();

    /** Where a glow's path reaches; reused. */
    private final RectF mBounds = new RectF();

    /** The ring's bounds; reused. */
    private final RectF mRingBounds = new RectF();

    /** The system's animator duration scale, as of the number showing. */
    private float mScale = 1f;

    CountdownView(@NonNull Context context) {
        super(context);
        mPaint.setTextAlign(Paint.Align.CENTER);
        float density = getResources().getDisplayMetrics().density;
        mShadowRadius = SHADOW_RADIUS_DP * density;
        mShadowDrop = SHADOW_DROP_DP * density;
        mLight = new LightLine(context, new Palette(context));
        mRingPaint.setStyle(Paint.Style.STROKE);
        mRingPaint.setStrokeCap(Paint.Cap.ROUND);
        mRingPaint.setStrokeWidth(RING_DP * density);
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
        mScale = Motion.durationScale(getContext());
        if (seconds == 1) {
            // The last second: the one tick, as the capture is about to be taken.
            Haptics.found(this);
        }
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
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mLight.attach(this);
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
        boolean still = mScale <= 0f && mFrozenTime < 0;
        // In on the shared spring, quickly, from a little larger; out over the language's clear,
        // shrinking and fading mostly at the end, in time for the next number.
        float settle = still ? 1f : Motion.spring(Math.min(1f, elapsed / ENTER_MILLIS));
        float u = still ? 0f : Motion.smoothstep(NUMBER_MILLIS - Motion.CLEAR_MILLIS,
                NUMBER_MILLIS, elapsed);
        float fadeIn = still ? 1f : Math.min(1f, progress / FADE_IN_SHARE);
        float alpha = fadeIn * (1f - u * u * u);
        float scale = Motion.lerp(ENTRY_SCALE, 1f, settle) * Motion.lerp(1f, END_SCALE, u);
        float bloom = still ? 0f : (float) Math.exp(-Motion.sq(elapsed / BLOOM_MILLIS));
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
        float centreX = left + width / 2f;
        float centreY = top + height / 2f;
        mLight.beginFrame();

        // The ring drains clockwise from the top as the second runs out.
        float radius = mPaint.getTextSize() * RING_FRACTION;
        mRingBounds.set(centreX - radius, centreY - radius, centreX + radius, centreY + radius);
        float sweep = 360f * (still ? 1f : 1f - progress);
        mRing.rewind();
        mRing.addArc(mRingBounds, -90f, sweep);
        float glow = GLOW_ALPHA * shown * (1f + BLOOM_GLOW * bloom);
        mLight.drawPathGlow(canvas, mRing, mRingBounds, mColor,
                dp(LightLine.EDGE_GLOW_DP), glow);
        mRingPaint.setColor(Palette.mix(mColor | 0xFF000000, Color.WHITE, 0.85f * bloom));
        mRingPaint.setAlpha(Math.round(shown * Color.alpha(mColor)));
        canvas.drawArc(mRingBounds, -90f, sweep, false, mRingPaint);

        // The number as light: a glow round its outline, then the number over it.
        mPaint.getTextPath(text, 0, text.length(), centreX, baseline, mGlyphs);
        mGlyphs.computeBounds(mBounds, false);
        mLight.drawPathGlow(canvas, mGlyphs, mBounds, mColor, dp(LightLine.EDGE_GLOW_DP), glow);
        canvas.drawText(text, centreX, baseline, mPaint);
        if (mFrozenTime < 0) {
            ViewCompat.postInvalidateOnAnimation(this);
        }
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }
}
