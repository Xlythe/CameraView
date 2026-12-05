package com.xlythe.view.camera.text;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Build;
import android.util.AttributeSet;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.animation.AnimationUtils;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.view.ViewCompat;

import com.xlythe.view.camera.ui.LightWash;
import com.xlythe.view.camera.ui.Motion;
import com.xlythe.view.camera.ui.Palette;

/**
 * Draws {@link TranslatedText} over whatever its text was recognised in: the camera preview, or a
 * picture. Each block is filled with the colour around it and the app's text is drawn in it, so
 * the picture reads in another language, Google Lens style.
 *
 * <p>Give it text in its own coordinates. Text from
 * {@link com.xlythe.view.camera.CameraView#enterTextRecognizer} is in the camera view's, so lay
 * this over the camera view at the same size; text from a picture is in the picture's pixels, so
 * map it with {@link TranslatedText#transform} to where the picture is shown. It draws only the
 * app's text and takes no touches, so a {@link TextSelectionView} or the preview beneath still
 * gets them. Accessibility services read the app's text.</p>
 *
 * <p>Text given where there was none resolves in over the picture, with one sweep of light
 * across it; text taken away fades back to the picture. Text swapped for other text, as a live
 * translation updates, changes at once. With the system's animations off, all of it is at
 * once.</p>
 */
public class TranslatedTextView extends View {
    /** The narrowest the light sweeping new text is, in density-independent pixels. */
    private static final float SWEEP_BAND_DP = 24f;

    /** The text drawn, or null for none. */
    @Nullable private TranslatedText mText;
    /** Text taken away, while it fades; null otherwise. */
    @Nullable private TranslatedText mLeaving;
    /** Light sweeping across text as it resolves in. */
    private final LightWash mWash;
    /** The blocks' shapes, for the sweep; reused. */
    private final Path mShapes = new Path();
    /** The blocks' bounds; reused. */
    private final RectF mShapesBounds = new RectF();
    /** Pixels per density-independent pixel. */
    private final float mDensity;
    /** When text appeared where there was none, or -1 if it never has. */
    private long mShownAt = -1;
    /** When the text was taken away, while it fades. */
    private long mLeftAt;
    /** The system's animator duration scale, as of the last change. */
    private float mScale = 1f;

    public TranslatedTextView(@NonNull Context context) {
        this(context, null);
    }

    public TranslatedTextView(@NonNull Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public TranslatedTextView(@NonNull Context context, @Nullable AttributeSet attrs,
            int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        mWash = new LightWash(new Palette(context));
        mDensity = context.getResources().getDisplayMetrics().density;
    }

    /** The text to draw, in this view's coordinates, or null for none. */
    @MainThread
    public void setText(@Nullable TranslatedText text) {
        boolean had = mText != null && !mText.isEmpty();
        boolean has = text != null && !text.isEmpty();
        mScale = Motion.durationScale(getContext());
        long now = AnimationUtils.currentAnimationTimeMillis();
        if (had && !has) {
            mLeaving = mText;
            mLeftAt = now;
        } else if (!had && has) {
            mLeaving = null;
            mShownAt = now;
        }
        mText = text;
        invalidate();
    }

    /** The text being drawn, or null. */
    @MainThread
    @Nullable
    public TranslatedText getText() {
        return mText;
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        long now = AnimationUtils.currentAnimationTimeMillis();
        boolean animating = false;
        TranslatedText leaving = mLeaving;
        if (leaving != null) {
            float u = Math.min(1f, Motion.elapsed(now, mLeftAt, mScale) / Motion.CLEAR_MILLIS);
            if (u >= 1f) {
                mLeaving = null;
            } else {
                drawFaded(canvas, leaving, 1f - u * u * u);
                animating = true;
            }
        }
        TranslatedText text = mText;
        if (text != null && !text.isEmpty()) {
            float t = mShownAt < 0 ? Motion.ENDED : Motion.elapsed(now, mShownAt, mScale);
            drawFaded(canvas, text, Motion.easeOut(t / Motion.SCRIM_MILLIS));
            if (t < Motion.REVEAL_MILLIS) {
                // One sweep of light across the new text, as it lands.
                mShapes.rewind();
                text.addShapes(mShapes);
                mShapes.computeBounds(mShapesBounds, false);
                mWash.drawSweep(canvas, mShapes, mShapesBounds,
                        (t - Motion.SWEEP_DELAY_MILLIS) / Motion.SWEEP_MILLIS,
                        SWEEP_BAND_DP * mDensity, 1f);
                animating = true;
            }
        }
        if (animating) {
            ViewCompat.postInvalidateOnAnimation(this);
        }
    }

    /** Draws text at an opacity, through a layer only while it is part way. */
    private void drawFaded(@NonNull Canvas canvas, @NonNull TranslatedText text, float opacity) {
        if (opacity <= 0.004f) {
            return;
        }
        if (opacity >= 0.996f) {
            text.draw(canvas);
            return;
        }
        int saved = saveLayerAlpha(canvas, getWidth(), getHeight(), Math.round(255 * opacity));
        text.draw(canvas);
        canvas.restoreToCount(saved);
    }

    /** A layer the size of the view at an opacity, through whichever call this release has. */
    @SuppressWarnings("deprecation")
    private static int saveLayerAlpha(@NonNull Canvas canvas, float width, float height,
            int alpha) {
        if (Build.VERSION.SDK_INT >= 21) {
            return canvas.saveLayerAlpha(0, 0, width, height, alpha);
        }
        return canvas.saveLayerAlpha(0, 0, width, height, alpha, Canvas.ALL_SAVE_FLAG);
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(@NonNull AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        TranslatedText text = mText;
        if (text != null && !text.isEmpty()) {
            // The app's own text, which reads as the picture now does.
            info.setText(text.getText());
        }
    }
}
