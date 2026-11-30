package com.xlythe.view.camera.edit;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Build;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;

/**
 * The overlay a user picks an object with: a tap on it, or a loop drawn around it. It sits over
 * the picture, as {@link OverlayView} does, at the picture's size set with
 * {@link #setCanvasSize}, and reports the tap or the loop in the picture's pixels, ready for
 * {@link ObjectSelector}. Once the app has the {@link Selection}, {@link #setSelection} shows it.
 *
 * <p>The loop is drawn as the finger goes, and a selection is shown as a tint over the object, in
 * the theme's {@code colorControlActivated} unless {@link #setHighlightColor} says otherwise.
 * There is no text.</p>
 */
@UiThread
public class SelectionView extends View {
    /** How opaque the tint over a selected object is, out of 255. */
    private static final int TINT_ALPHA = 0x66;
    /** How wide the loop is drawn, in dp. */
    private static final float LOOP_WIDTH_DP = 3f;
    /**
     * How far apart, in pixels of the view, the points kept from a loop are, so a slow finger does
     * not fill the loop with points a few pixels apart.
     */
    private static final float LOOP_SPACING_PX = 4f;

    /** Hears what the user picks, in the picture's pixels. */
    public interface OnSelectListener {
        /** A tap, at a point of the picture. */
        @UiThread
        void onTap(float x, float y);

        /**
         * A loop drawn around something.
         *
         * @param loop its points, x then y, in the picture's pixels; it closes from the last back
         *     to the first
         */
        @UiThread
        void onLoop(@NonNull float[] loop);
    }

    /** Maps the picture onto the view, fitted inside it and centred. */
    private final Matrix mCanvasToView = new Matrix();
    /** Maps the view back onto the picture. */
    private final Matrix mViewToCanvas = new Matrix();
    /** The loop as it is drawn, in the view's pixels. */
    private final Path mLoopPath = new Path();
    /** Draws the loop. */
    private final Paint mLoopPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Tints the selected object. */
    private final Paint mTintPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    /** How far a finger may move and still be tapping, in the view's pixels. */
    private final int mTouchSlop;

    /** The picture's width, in its pixels. */
    private float mCanvasWidth;
    /** The picture's height, in its pixels. */
    private float mCanvasHeight;
    /** The loop's points so far, x then y, in the view's pixels. */
    private float[] mLoop = new float[64];
    /** How many numbers of {@link #mLoop} are in use, twice the points. */
    private int mLoopLength;
    /** Whether the finger has moved beyond the touch slop, making this a loop and not a tap. */
    private boolean mDrawingLoop;
    /** The selection shown, or null for none. */
    @Nullable
    private Selection mSelection;
    /** Hears what the user picks. */
    @Nullable
    private OnSelectListener mListener;

    public SelectionView(@NonNull Context context) {
        this(context, null);
    }

    public SelectionView(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        mTouchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        mLoopPaint.setStyle(Paint.Style.STROKE);
        mLoopPaint.setStrokeWidth(LOOP_WIDTH_DP * getResources().getDisplayMetrics().density);
        mLoopPaint.setStrokeCap(Paint.Cap.ROUND);
        mLoopPaint.setStrokeJoin(Paint.Join.ROUND);
        setHighlightColor(Build.VERSION.SDK_INT >= 21 ? DrawingView.themeColor(context,
                android.R.attr.colorControlActivated, Color.WHITE) : Color.WHITE);
    }

    /** Says how big the picture is, in its pixels, which is what touches are reported in. */
    public void setCanvasSize(float width, float height) {
        mCanvasWidth = Math.max(0, width);
        mCanvasHeight = Math.max(0, height);
        layoutCanvas();
        invalidate();
    }

    /** Colours the loop and the tint over a selection; the theme's accent by default. */
    public void setHighlightColor(@ColorInt int color) {
        mLoopPaint.setColor(color);
        mTintPaint.setColor(color);
        mTintPaint.setAlpha(TINT_ALPHA);
        invalidate();
    }

    /** The colour of the loop and of the tint over a selection. */
    @ColorInt
    public int getHighlightColor() {
        return mLoopPaint.getColor();
    }

    /** Shows a selection as a tint over its object, or nothing for null. */
    public void setSelection(@Nullable Selection selection) {
        mSelection = selection;
        invalidate();
    }

    /** The selection shown, or null. */
    @Nullable
    public Selection getSelection() {
        return mSelection;
    }

    /** Sets who hears what the user picks. */
    public void setOnSelectListener(@Nullable OnSelectListener listener) {
        mListener = listener;
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        layoutCanvas();
    }

    /** Fits the picture inside the view, centred, as {@link OverlayView} does. */
    private void layoutCanvas() {
        mCanvasToView.reset();
        float width = getWidth();
        float height = getHeight();
        if (mCanvasWidth > 0 && mCanvasHeight > 0 && width > 0 && height > 0) {
            float scale = Math.min(width / mCanvasWidth, height / mCanvasHeight);
            mCanvasToView.setScale(scale, scale);
            mCanvasToView.postTranslate((width - mCanvasWidth * scale) / 2f,
                    (height - mCanvasHeight * scale) / 2f);
        }
        mCanvasToView.invert(mViewToCanvas);
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        Selection selection = mSelection;
        if (selection != null) {
            canvas.save();
            canvas.concat(mCanvasToView);
            // An alpha-only bitmap is drawn in the paint's colour, which is the tint.
            canvas.drawBitmap(selection.getMask(), 0, 0, mTintPaint);
            canvas.restore();
        }
        if (mDrawingLoop) {
            canvas.drawPath(mLoopPath, mLoopPaint);
        }
    }

    @Override
    public boolean onTouchEvent(@NonNull MotionEvent event) {
        if (mCanvasWidth <= 0 || mCanvasHeight <= 0) {
            return false;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mLoopLength = 0;
                mDrawingLoop = false;
                mLoopPath.reset();
                mLoopPath.moveTo(event.getX(), event.getY());
                addPoint(event.getX(), event.getY());
                return true;
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < event.getHistorySize(); i++) {
                    follow(event.getHistoricalX(i), event.getHistoricalY(i));
                }
                follow(event.getX(), event.getY());
                return true;
            case MotionEvent.ACTION_UP:
                follow(event.getX(), event.getY());
                finish(event.getX(), event.getY());
                return true;
            case MotionEvent.ACTION_CANCEL:
                mDrawingLoop = false;
                mLoopLength = 0;
                invalidate();
                return true;
            default:
                return true;
        }
    }

    /** Follows the finger, turning a tap into a loop once it strays past the touch slop. */
    private void follow(float x, float y) {
        if (!mDrawingLoop && Math.hypot(x - mLoop[0], y - mLoop[1]) > mTouchSlop) {
            mDrawingLoop = true;
        }
        float lastX = mLoop[mLoopLength - 2];
        float lastY = mLoop[mLoopLength - 1];
        if (Math.hypot(x - lastX, y - lastY) >= LOOP_SPACING_PX) {
            addPoint(x, y);
            mLoopPath.lineTo(x, y);
            if (mDrawingLoop) {
                invalidate();
            }
        }
    }

    private void addPoint(float x, float y) {
        if (mLoopLength + 2 > mLoop.length) {
            float[] grown = new float[mLoop.length * 2];
            System.arraycopy(mLoop, 0, grown, 0, mLoopLength);
            mLoop = grown;
        }
        mLoop[mLoopLength++] = x;
        mLoop[mLoopLength++] = y;
    }

    /** Reports the tap or the loop the touch made, in the picture's pixels. */
    private void finish(float x, float y) {
        OnSelectListener listener = mListener;
        boolean loop = mDrawingLoop;
        mDrawingLoop = false;
        invalidate();
        if (listener == null) {
            return;
        }
        if (!loop) {
            // Announced as a click, so accessibility services and an app's click listener hear
            // the tap too.
            performClick();
            float[] point = {x, y};
            mViewToCanvas.mapPoints(point);
            listener.onTap(point[0], point[1]);
            return;
        }
        float[] points = new float[mLoopLength];
        mViewToCanvas.mapPoints(points, 0, mLoop, 0, mLoopLength / 2);
        listener.onLoop(points);
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    /** The loop drawn so far, in the view's pixels, for a test to watch it grow. */
    @VisibleForTesting
    int getLoopPointCount() {
        return mLoopLength / 2;
    }

    /** Whether a loop is being drawn now, which is when the view draws one. */
    @VisibleForTesting
    boolean isDrawingLoop() {
        return mDrawingLoop;
    }

    /** Where the picture lands in the view, which the loop and the tint are drawn through. */
    @VisibleForTesting
    @NonNull
    Matrix getCanvasToView() {
        return new Matrix(mCanvasToView);
    }
}
