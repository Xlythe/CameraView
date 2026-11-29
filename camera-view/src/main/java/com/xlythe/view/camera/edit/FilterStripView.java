package com.xlythe.view.camera.edit;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Build;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;

import androidx.annotation.FloatRange;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.xlythe.view.camera.gl.ColorMatrix;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * A row of thumbnails of a picture under each of a list of filters: tap one to choose it, and
 * drag up or down on the chosen one to set how strongly it applies, shown as how far a bar is
 * filled, with no number.
 *
 * <p>The filters are the colour matrices a live filter takes ({@link ColorMatrix}), drawn with
 * the same arithmetic {@link PictureEditor} saves with, so a thumbnail looks as the saved
 * picture will. The chosen one is ringed in the theme's {@code colorControlActivated}.</p>
 *
 * <p>Each choice, and each drag of the intensity, is a step that can be undone.</p>
 */
public class FilterStripView extends HorizontalScrollView {
    /** How large each thumbnail is, in density-independent pixels. */
    private static final float THUMB_DP = 64f;

    /** How far a drag must go, in the thumbnail's height, to take intensity from none to full. */
    private static final float DRAG_FOR_FULL = 1.5f;

    /** The filters offered, the first usually none. */
    private final List<float[]> mFilters = new ArrayList<>();
    /** The picture the thumbnails show, already sized and cropped, or null. */
    @Nullable private Bitmap mPicture;
    /** Which filter is chosen. */
    private int mSelected;
    /** How strongly it applies, 0 to 1. */
    private float mIntensity = 1f;
    /** The choices as steps, for undo. */
    private final History<Choice> mHistory = new History<>(new Choice(0, 1f),
            History.DEFAULT_CAPACITY);
    /** Whether a drag of the intensity has taken its step yet, so the rest amend it. */
    private boolean mDragStepTaken;
    /** Told about choices. */
    @Nullable private OnFilterSelectedListener mListener;
    /** Holds the thumbnails. */
    private final LinearLayout mRow;
    /** The theme's {@code colorControlActivated}, for the chosen thumbnail. */
    private final int mActivated;
    /** The theme's {@code colorControlNormal}, for a thumbnail with no picture yet. */
    private final int mNormal;

    public FilterStripView(@NonNull Context context) {
        this(context, null);
    }

    public FilterStripView(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        setHorizontalScrollBarEnabled(false);
        mActivated = Build.VERSION.SDK_INT >= 21 ? DrawingView.themeColor(context,
                android.R.attr.colorControlActivated, 0xFF1E88E5) : 0xFF1E88E5;
        mNormal = Build.VERSION.SDK_INT >= 21 ? DrawingView.themeColor(context,
                android.R.attr.colorControlNormal, Color.GRAY) : Color.GRAY;
        mRow = new LinearLayout(context);
        mRow.setOrientation(LinearLayout.HORIZONTAL);
        addView(mRow, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        setFilters(defaultFilters());
    }

    /** The filters offered unless the app gives its own: none, then the library's own. */
    @NonNull
    static List<float[]> defaultFilters() {
        return Arrays.asList(ColorMatrix.identity(), ColorMatrix.grayscale(), ColorMatrix.sepia(),
                ColorMatrix.saturation(1.6f), ColorMatrix.contrast(1.35f),
                ColorMatrix.tint(1.08f, 1f, 0.88f), ColorMatrix.tint(0.9f, 1f, 1.1f),
                ColorMatrix.invert());
    }

    /**
     * The picture to show the filters on: such as one made with {@link PictureEditor} at a small
     * size, already cropped as the edit crops it. It is drawn at the thumbnails' size.
     */
    @MainThread
    public void setPicture(@Nullable Bitmap picture) {
        mPicture = picture;
        for (int i = 0; i < mRow.getChildCount(); i++) {
            mRow.getChildAt(i).invalidate();
        }
    }

    /**
     * The filters offered, as {@link ColorMatrix} makes them. The first is chosen, with nothing
     * to undo.
     */
    @MainThread
    public void setFilters(@NonNull List<float[]> filters) {
        if (filters.isEmpty()) {
            throw new IllegalArgumentException("Offer at least one filter");
        }
        for (float[] filter : filters) {
            if (filter.length != ColorMatrix.SIZE) {
                throw new IllegalArgumentException("A filter is " + ColorMatrix.SIZE + " floats");
            }
        }
        mFilters.clear();
        for (float[] filter : filters) {
            mFilters.add(filter.clone());
        }
        mRow.removeAllViews();
        int size = Math.round(dp(THUMB_DP));
        for (int i = 0; i < mFilters.size(); i++) {
            Thumb thumb = new Thumb(getContext(), i);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(size, size);
            params.setMargins(Math.round(dp(4)), Math.round(dp(4)), Math.round(dp(4)),
                    Math.round(dp(4)));
            mRow.addView(thumb, params);
        }
        mSelected = 0;
        mIntensity = 1f;
        mHistory.reset(new Choice(0, 1f));
    }

    /** The filters offered, which cannot be changed. */
    @MainThread
    @NonNull
    public List<float[]> getFilters() {
        List<float[]> copies = new ArrayList<>(mFilters.size());
        for (float[] filter : mFilters) {
            copies.add(filter.clone());
        }
        return Collections.unmodifiableList(copies);
    }

    /** Chooses a filter by its place in the list, at full strength, with nothing to undo. */
    @MainThread
    public void setSelectedIndex(int index) {
        show(Math.max(0, Math.min(mFilters.size() - 1, index)), 1f);
        mHistory.reset(new Choice(mSelected, mIntensity));
    }

    @MainThread
    public int getSelectedIndex() {
        return mSelected;
    }

    /**
     * How strongly the chosen filter applies, from 0, not at all, to 1, as it is made, with
     * nothing to undo.
     */
    @MainThread
    public void setIntensity(@FloatRange(from = 0, to = 1) float intensity) {
        show(mSelected, intensity);
        mHistory.reset(new Choice(mSelected, mIntensity));
    }

    @MainThread
    public float getIntensity() {
        return mIntensity;
    }

    /**
     * The chosen filter at its intensity, to pass to {@link PictureEdits.Builder#setColorMatrix}
     * or a live filter.
     */
    @MainThread
    @NonNull
    public float[] getColorMatrix() {
        return blend(mFilters.get(mSelected), mIntensity);
    }

    /** Takes back the last choice, or drag of the intensity. */
    @MainThread
    public void undo() {
        if (mHistory.canUndo()) {
            mHistory.undo();
            restore();
        }
    }

    /** Puts back the last choice taken back. */
    @MainThread
    public void redo() {
        if (mHistory.canRedo()) {
            mHistory.redo();
            restore();
        }
    }

    @MainThread
    public boolean canUndo() {
        return mHistory.canUndo();
    }

    @MainThread
    public boolean canRedo() {
        return mHistory.canRedo();
    }

    /** The steps, for an {@link EditHistory} to keep in order with other views' steps. */
    @MainThread
    @NonNull
    History<Choice> history() {
        return mHistory;
    }

    private void restore() {
        Choice choice = mHistory.current();
        show(choice.index, choice.intensity);
        tell();
    }

    /** Hears a filter chosen, or its intensity changed. */
    @MainThread
    public void setOnFilterSelectedListener(@Nullable OnFilterSelectedListener listener) {
        mListener = listener;
    }

    /** A filter partly applied: the matrix part way from changing nothing to the filter. */
    @VisibleForTesting
    @NonNull
    static float[] blend(@NonNull float[] filter, float intensity) {
        float[] identity = ColorMatrix.identity();
        float amount = Brush.clamp(intensity, 0f, 1f);
        float[] blended = new float[ColorMatrix.SIZE];
        for (int i = 0; i < blended.length; i++) {
            blended[i] = identity[i] + (filter[i] - identity[i]) * amount;
        }
        return blended;
    }

    /**
     * Makes a choice by touch, as a step: a tap takes one, and a drag one for all of it.
     *
     * @param dragging whether this is part of a drag of the intensity
     */
    private void choose(int index, float intensity, boolean dragging) {
        if (!show(index, intensity)) {
            return;
        }
        Choice choice = new Choice(mSelected, mIntensity);
        if (dragging && mDragStepTaken) {
            mHistory.amend(choice);
        } else {
            mHistory.commit(choice);
            mDragStepTaken = dragging;
        }
        tell();
    }

    /** Shows a choice, returning whether it changed anything. */
    private boolean show(int index, float intensity) {
        float clamped = Brush.clamp(intensity, 0f, 1f);
        if (index == mSelected && clamped == mIntensity) {
            return false;
        }
        mSelected = index;
        mIntensity = clamped;
        for (int i = 0; i < mRow.getChildCount(); i++) {
            mRow.getChildAt(i).invalidate();
        }
        return true;
    }

    private void tell() {
        if (mListener != null) {
            mListener.onFilterSelected(mSelected, mIntensity, getColorMatrix());
        }
    }

    private float dp(float value) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics());
    }

    /** One thumbnail. */
    private final class Thumb extends View {
        /** Which filter it shows. */
        private final int mIndex;
        /** Draws the picture through the filter. */
        private final Paint mPicturePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        /** Rings the chosen thumbnail. */
        private final Paint mRing = new Paint(Paint.ANTI_ALIAS_FLAG);
        /** Fills the intensity bar, and a thumbnail with no picture. */
        private final Paint mFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        /** Where a drag on it began. */
        private float mDownY;
        /** The intensity when the drag began. */
        private float mDownIntensity;
        /** Whether the touch has moved far enough to be a drag. */
        private boolean mDragging;

        Thumb(@NonNull Context context, int index) {
            super(context);
            mIndex = index;
            mRing.setStyle(Paint.Style.STROKE);
            mRing.setStrokeWidth(dp(3));
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            RectF bounds = new RectF(0, 0, getWidth(), getHeight());
            Bitmap picture = mPicture;
            if (picture != null) {
                float[] matrix = mIndex == mSelected ? blend(mFilters.get(mIndex), mIntensity)
                        : mFilters.get(mIndex);
                mPicturePaint.setColorFilter(new ColorMatrixColorFilter(
                        Filters.toAndroid(matrix)));
                // Fills the square, cropping the picture's longer side.
                float scale = Math.max(bounds.width() / picture.getWidth(),
                        bounds.height() / picture.getHeight());
                float width = picture.getWidth() * scale;
                float height = picture.getHeight() * scale;
                int saved = canvas.save();
                canvas.clipRect(bounds);
                canvas.drawBitmap(picture, null, new RectF((bounds.width() - width) / 2,
                        (bounds.height() - height) / 2, (bounds.width() + width) / 2,
                        (bounds.height() + height) / 2), mPicturePaint);
                canvas.restoreToCount(saved);
            } else {
                mFill.setColor((mNormal & 0x00FFFFFF) | 0x40000000);
                canvas.drawRect(bounds, mFill);
            }
            if (mIndex == mSelected) {
                // How strongly it applies: a bar up the side, filled that far.
                float bar = dp(4);
                mFill.setColor((mActivated & 0x00FFFFFF) | 0x80000000);
                canvas.drawRect(getWidth() - bar, 0, getWidth(), getHeight(), mFill);
                mFill.setColor(mActivated);
                canvas.drawRect(getWidth() - bar, getHeight() * (1 - mIntensity), getWidth(),
                        getHeight(), mFill);
                mRing.setColor(mActivated);
                RectF ring = new RectF(bounds);
                ring.inset(mRing.getStrokeWidth() / 2, mRing.getStrokeWidth() / 2);
                canvas.drawRect(ring, mRing);
            }
        }

        @Override
        public boolean onTouchEvent(@NonNull MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    mDownY = event.getY();
                    mDownIntensity = mIntensity;
                    mDragging = false;
                    mDragStepTaken = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (mIndex != mSelected) {
                        return true;
                    }
                    float moved = mDownY - event.getY();
                    if (!mDragging && Math.abs(moved)
                            > ViewConfiguration.get(getContext()).getScaledTouchSlop()) {
                        mDragging = true;
                        if (getParent() != null) {
                            getParent().requestDisallowInterceptTouchEvent(true);
                        }
                    }
                    if (mDragging) {
                        choose(mIndex, mDownIntensity + moved / (getHeight() * DRAG_FOR_FULL),
                                true);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (!mDragging) {
                        choose(mIndex, mIndex == mSelected ? mIntensity : 1f, false);
                    }
                    return true;
                default:
                    return true;
            }
        }
    }

    /** A filter chosen at an intensity, as a step to undo. */
    static final class Choice {
        /** The filter's place in the list. */
        final int index;
        /** How strongly it applies. */
        final float intensity;

        Choice(int index, float intensity) {
            this.index = index;
            this.intensity = intensity;
        }
    }

    /** Hears a filter chosen. */
    public interface OnFilterSelectedListener {
        /** Called on the main thread with the filter's place, its intensity, and the result. */
        void onFilterSelected(int index, float intensity, @NonNull float[] colorMatrix);
    }
}
