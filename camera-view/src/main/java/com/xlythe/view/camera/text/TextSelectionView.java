package com.xlythe.view.camera.text;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.util.AttributeSet;
import android.view.ActionMode;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.ColorInt;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.customview.widget.ExploreByTouchHelper;

import java.util.List;

/**
 * Lets the user select and copy recognised text, laid over whatever it was read from: the camera
 * preview, held on a frame, or a picture.
 *
 * <p>Long-press a word to select it, drag the handles to take in more, and copy it from the
 * platform's own text-selection toolbar, the one a text view shows. Only the selection is drawn:
 * highlighted in the theme's {@code android:textColorHighlight}, with the theme's
 * {@code android:textSelectHandleLeft} and {@code android:textSelectHandleRight}. Every
 * recognised block is read out by accessibility services.</p>
 *
 * <p>Give it text in its own coordinates. Text from
 * {@link com.xlythe.view.camera.CameraView#enterTextRecognizer} is in the camera view's, so lay
 * this over the camera view at the same size; text from a picture is in the picture's pixels, so
 * map it with {@link RecognizedText#transform} to where the picture is shown. Stop handing it new
 * text while the user selects, such as by pausing the camera, or the words move under the
 * finger.</p>
 *
 * <p>Touches that land on no word, with nothing selected, go through to the view underneath, so
 * the preview can still be tapped to focus.</p>
 */
public class TextSelectionView extends View {
    /** Told what the user has selected. */
    public interface OnSelectionChangedListener {
        /** The selected text, as it reads, or empty once nothing is selected. */
        @MainThread
        void onSelectionChanged(@NonNull String selectedText);
    }

    /** How far, in density-independent pixels, a finger may land off a word and still take it. */
    private static final float TOUCH_SLOP_DP = 12f;

    /** The highlight's alpha when the theme gives a colour with none, out of 255. */
    private static final int DEFAULT_HIGHLIGHT_ALPHA = 0x66;

    /** The words and which are selected, or null with no text. */
    @Nullable private TextSelection mSelection;
    /** The text given, or null. */
    @Nullable private RecognizedText mText;
    /** Maps the text given into this view, where something it was read from moves. */
    private final Matrix mTextMatrix = new Matrix();
    /** Fills the selected words. */
    private final Paint mHighlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Reused to outline each selected word. */
    private final Path mPath = new Path();
    /** The handle at the start of the selection, or null where the theme has none. */
    @Nullable private final Drawable mStartHandle;
    /** The handle at the end of the selection, or null where the theme has none. */
    @Nullable private final Drawable mEndHandle;
    /** Turns a held finger into a selection and a tap into clearing it. */
    private final GestureDetector mGestures;
    /** How far a finger may land off a word, in pixels. */
    private final float mTouchSlop;
    /** Reads the blocks out to accessibility services. */
    private final TextAccessibility mAccessibility;
    /** Which handle is being dragged: none, the start's or the end's. */
    private int mDragging = DRAG_NONE;
    /** The toolbar offering to copy, while it is showing. */
    @Nullable private ActionMode mActionMode;
    /** Told what is selected, or null. */
    @Nullable private OnSelectionChangedListener mListener;

    /** No handle is being dragged. */
    private static final int DRAG_NONE = 0;
    /** The start handle is being dragged. */
    private static final int DRAG_START = 1;
    /** The end handle is being dragged. */
    private static final int DRAG_END = 2;

    /** Offers to copy the selection, and to select everything. */
    @VisibleForTesting
    final ActionMode.Callback mActionModeCallback;

    public TextSelectionView(@NonNull Context context) {
        this(context, null);
    }

    public TextSelectionView(@NonNull Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public TextSelectionView(@NonNull Context context, @Nullable AttributeSet attrs,
            int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        TypedArray theme = context.obtainStyledAttributes(new int[] {
                android.R.attr.textColorHighlight,
                android.R.attr.textSelectHandleLeft,
                android.R.attr.textSelectHandleRight,
        });
        try {
            mHighlightPaint.setColor(highlight(theme.getColor(0, Color.TRANSPARENT), context));
            mStartHandle = theme.getDrawable(1);
            mEndHandle = theme.getDrawable(2);
        } finally {
            theme.recycle();
        }
        mHighlightPaint.setStyle(Paint.Style.FILL);
        mTouchSlop = TOUCH_SLOP_DP * context.getResources().getDisplayMetrics().density;
        mGestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(@NonNull MotionEvent event) {
                return true;
            }

            @Override
            public void onLongPress(@NonNull MotionEvent event) {
                selectWordAt(event.getX(), event.getY());
            }

            @Override
            public boolean onSingleTapUp(@NonNull MotionEvent event) {
                performClick();
                return true;
            }
        });
        mActionModeCallback = Build.VERSION.SDK_INT >= 23
                ? new FloatingCallback() : new SelectionCallback();
        mAccessibility = new TextAccessibility();
        ViewCompat.setAccessibilityDelegate(this, mAccessibility);
    }

    /**
     * The text to select from, in this view's coordinates, or null for none. Clears any
     * selection.
     */
    @MainThread
    public void setText(@Nullable RecognizedText text) {
        mText = text;
        mSelection = text == null ? null : new TextSelection(shown(text));
        mDragging = DRAG_NONE;
        finishActionMode();
        mAccessibility.invalidateRoot();
        notifySelectionChanged();
        invalidate();
    }

    /** The text being selected from, or null. */
    @MainThread
    @Nullable
    public RecognizedText getText() {
        return mText;
    }

    /**
     * Moves the text with what it was read from, such as a picture being zoomed, keeping what is
     * selected: the text given is mapped through the matrix into this view.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public void setTextMatrix(@NonNull Matrix matrix) {
        if (matrix.equals(mTextMatrix)) {
            return;
        }
        mTextMatrix.set(matrix);
        TextSelection old = mSelection;
        RecognizedText text = mText;
        if (old == null || text == null) {
            return;
        }
        TextSelection moved = new TextSelection(shown(text));
        if (old.hasSelection()) {
            moved.select(old.getStart(), old.getEnd());
        }
        mSelection = moved;
        mAccessibility.invalidateRoot();
        if (mActionMode != null && Build.VERSION.SDK_INT >= 23) {
            mActionMode.invalidateContentRect();
        }
        invalidate();
    }

    /**
     * Whether a touch at a point is the selection's: a handle, or anywhere while something is
     * selected, where a tap clears it. A view beneath that pans and zooms keeps the others.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public boolean claimsTouchAt(float x, float y) {
        TextSelection selection = mSelection;
        return isEnabled() && selection != null
                && (selection.hasSelection() || handleAt(x, y) != DRAG_NONE);
    }

    /**
     * Selects the word at a point, as a long press on it does, for a view that decides for itself
     * which touches are a long press.
     *
     * @return whether there was a word there
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public boolean selectWordIfAt(float x, float y) {
        TextSelection selection = mSelection;
        if (!isEnabled() || selection == null || selection.wordAt(x, y, mTouchSlop) < 0) {
            return false;
        }
        selectWordAt(x, y);
        return true;
    }

    /** The text as it shows in this view. */
    @NonNull
    private RecognizedText shown(@NonNull RecognizedText text) {
        return mTextMatrix.isIdentity() ? text : text.transform(mTextMatrix);
    }

    /** What is selected, as it reads, or empty for nothing. */
    @MainThread
    @NonNull
    public String getSelectedText() {
        return mSelection == null ? "" : mSelection.getSelectedText();
    }

    /** Selects every word. */
    @MainThread
    public void selectAll() {
        if (mSelection == null || mSelection.size() == 0) {
            return;
        }
        mSelection.selectAll();
        onSelectionChanged();
    }

    /** Selects nothing, and puts the toolbar away. */
    @MainThread
    public void clearSelection() {
        if (mSelection == null || !mSelection.hasSelection()) {
            return;
        }
        mSelection.clear();
        mDragging = DRAG_NONE;
        finishActionMode();
        notifySelectionChanged();
        invalidate();
    }

    /** Copies what is selected to the clipboard, as the toolbar's copy does. */
    @MainThread
    public void copySelection() {
        String selected = getSelectedText();
        if (selected.isEmpty()) {
            return;
        }
        ClipboardManager clipboard =
                (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            // No label: the clip is the user's own text, and a label would be the library's.
            clipboard.setPrimaryClip(ClipData.newPlainText(null, selected));
        }
    }

    /** Told what the user selects, or null to stop. */
    @MainThread
    public void setOnSelectionChangedListener(@Nullable OnSelectionChangedListener listener) {
        mListener = listener;
    }

    @Override
    public boolean onTouchEvent(@NonNull MotionEvent event) {
        TextSelection selection = mSelection;
        if (selection == null || !isEnabled()) {
            return false;
        }
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            mDragging = handleAt(event.getX(), event.getY());
            boolean onWord = selection.wordAt(event.getX(), event.getY(), mTouchSlop) >= 0;
            if (mDragging == DRAG_NONE && !onWord && !selection.hasSelection()) {
                // Nothing here to select, so the preview underneath gets the touch.
                return false;
            }
        }
        if (mDragging != DRAG_NONE) {
            dragHandle(event);
            return true;
        }
        mGestures.onTouchEvent(event);
        return true;
    }

    /** A tap clears the selection, as tapping away from a text view's selection does. */
    @Override
    public boolean performClick() {
        boolean handled = super.performClick();
        clearSelection();
        return handled;
    }

    @Override
    protected boolean dispatchHoverEvent(@NonNull MotionEvent event) {
        return mAccessibility.dispatchHoverEvent(event) || super.dispatchHoverEvent(event);
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        TextSelection selection = mSelection;
        if (selection == null || !selection.hasSelection()) {
            return;
        }
        // One run per line, from its first selected word's left edge to its last's right edge,
        // so the spaces between words are highlighted too, as a text view highlights them.
        int index = selection.getStart();
        while (index <= selection.getEnd()) {
            TextSelection.Slot first = selection.slot(index);
            int last = index;
            while (last + 1 <= selection.getEnd() && selection.slot(last + 1).block == first.block
                    && selection.slot(last + 1).line == first.line) {
                last++;
            }
            float[] start = first.piece.corners();
            float[] end = selection.slot(last).piece.corners();
            mPath.reset();
            mPath.moveTo(start[0], start[1]);
            mPath.lineTo(end[2], end[3]);
            mPath.lineTo(end[4], end[5]);
            mPath.lineTo(start[6], start[7]);
            mPath.close();
            canvas.drawPath(mPath, mHighlightPaint);
            index = last + 1;
        }
        drawHandle(canvas, mStartHandle, startHandlePoint(selection), true);
        drawHandle(canvas, mEndHandle, endHandlePoint(selection), false);
    }

    /** Selects the word under a point, as a long press does, and offers to copy it. */
    @VisibleForTesting
    void selectWordAt(float x, float y) {
        TextSelection selection = mSelection;
        if (selection == null) {
            return;
        }
        int word = selection.wordAt(x, y, mTouchSlop);
        if (word < 0) {
            return;
        }
        selection.select(word, word);
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        onSelectionChanged();
    }

    /** Draws the new selection, says what it is, and shows the toolbar. */
    private void onSelectionChanged() {
        notifySelectionChanged();
        invalidate();
        startActionModeIfNeeded();
    }

    private void notifySelectionChanged() {
        if (mListener != null) {
            mListener.onSelectionChanged(getSelectedText());
        }
    }

    private void startActionModeIfNeeded() {
        if (mActionMode != null) {
            if (Build.VERSION.SDK_INT >= 23) {
                mActionMode.invalidateContentRect();
            }
            return;
        }
        mActionMode = Build.VERSION.SDK_INT >= 23
                ? startActionMode(mActionModeCallback, ActionMode.TYPE_FLOATING)
                : startActionMode(mActionModeCallback);
    }

    private void finishActionMode() {
        ActionMode mode = mActionMode;
        mActionMode = null;
        if (mode != null) {
            mode.finish();
        }
    }

    /** Which handle a point lands on, if either. */
    private int handleAt(float x, float y) {
        TextSelection selection = mSelection;
        if (selection == null || !selection.hasSelection()) {
            return DRAG_NONE;
        }
        if (handleBounds(mStartHandle, startHandlePoint(selection), true).contains(x, y)) {
            return DRAG_START;
        }
        if (handleBounds(mEndHandle, endHandlePoint(selection), false).contains(x, y)) {
            return DRAG_END;
        }
        return DRAG_NONE;
    }

    private void dragHandle(@NonNull MotionEvent event) {
        TextSelection selection = mSelection;
        if (selection == null) {
            return;
        }
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) {
            // The handle hangs below the text, so the finger is a little under the word it means.
            float y = event.getY() - handleHeight() / 2f;
            int word = selection.nearestWord(event.getX(), y);
            int start = selection.getStart();
            int end = selection.getEnd();
            if (mDragging == DRAG_START) {
                selection.moveStart(word);
            } else {
                selection.moveEnd(word);
            }
            if (selection.getStart() != start || selection.getEnd() != end) {
                notifySelectionChanged();
                invalidate();
            }
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            mDragging = DRAG_NONE;
            startActionModeIfNeeded();
        }
    }

    /** Where the start handle points: the bottom left of the first selected word. */
    @NonNull
    private static float[] startHandlePoint(@NonNull TextSelection selection) {
        float[] corners = selection.slot(selection.getStart()).piece.corners();
        return new float[] {corners[6], corners[7]};
    }

    /** Where the end handle points: the bottom right of the last selected word. */
    @NonNull
    private static float[] endHandlePoint(@NonNull TextSelection selection) {
        float[] corners = selection.slot(selection.getEnd()).piece.corners();
        return new float[] {corners[4], corners[5]};
    }

    private int handleHeight() {
        Drawable handle = mEndHandle != null ? mEndHandle : mStartHandle;
        return handle == null ? Math.round(mTouchSlop * 2) : handle.getIntrinsicHeight();
    }

    /**
     * Where a handle is drawn: hanging below the point, its tip three quarters of the way across
     * for the start handle and a quarter for the end one, as a text view hangs its own.
     */
    @NonNull
    private RectF handleBounds(@Nullable Drawable handle, @NonNull float[] point, boolean start) {
        float width = handle == null ? mTouchSlop * 2 : handle.getIntrinsicWidth();
        float height = handle == null ? mTouchSlop * 2 : handle.getIntrinsicHeight();
        float left = point[0] - (start ? width * 3 / 4 : width / 4);
        return new RectF(left, point[1], left + width, point[1] + height);
    }

    private void drawHandle(@NonNull Canvas canvas, @Nullable Drawable handle,
            @NonNull float[] point, boolean start) {
        RectF bounds = handleBounds(handle, point, start);
        if (handle != null) {
            handle.setBounds(Math.round(bounds.left), Math.round(bounds.top),
                    Math.round(bounds.right), Math.round(bounds.bottom));
            handle.draw(canvas);
        } else {
            canvas.drawCircle(bounds.centerX(), bounds.centerY(), bounds.width() / 4,
                    mHighlightPaint);
        }
    }

    /**
     * The highlight: the theme's, or where it gives none, its activated control colour made
     * translucent, as text highlights are.
     */
    @ColorInt
    private static int highlight(@ColorInt int themed, @NonNull Context context) {
        if (Color.alpha(themed) != 0) {
            return themed;
        }
        int activated = 0xFF1E88E5;
        if (Build.VERSION.SDK_INT >= 21) {
            TypedArray array = context.obtainStyledAttributes(
                    new int[] {android.R.attr.colorControlActivated});
            try {
                activated = array.getColor(0, activated);
            } finally {
                array.recycle();
            }
        }
        return Color.argb(DEFAULT_HIGHLIGHT_ALPHA, Color.red(activated), Color.green(activated),
                Color.blue(activated));
    }

    /** Copies, and selects everything, from the platform's toolbar. */
    private class SelectionCallback implements ActionMode.Callback {
        @Override
        public boolean onCreateActionMode(@NonNull ActionMode mode, @NonNull Menu menu) {
            // The platform's own items, labelled and drawn by the platform, as a text view's are.
            menu.add(Menu.NONE, android.R.id.copy, 0, android.R.string.copy)
                    .setAlphabeticShortcut('c')
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
            menu.add(Menu.NONE, android.R.id.selectAll, 1, android.R.string.selectAll)
                    .setAlphabeticShortcut('a')
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
            return true;
        }

        @Override
        public boolean onPrepareActionMode(@NonNull ActionMode mode, @NonNull Menu menu) {
            return false;
        }

        @Override
        public boolean onActionItemClicked(@NonNull ActionMode mode, @NonNull MenuItem item) {
            int id = item.getItemId();
            if (id == android.R.id.copy) {
                copySelection();
                clearSelection();
                return true;
            }
            if (id == android.R.id.selectAll) {
                selectAll();
                return true;
            }
            return false;
        }

        @Override
        public void onDestroyActionMode(@NonNull ActionMode mode) {
            if (mActionMode == mode) {
                mActionMode = null;
            }
        }
    }

    /** The toolbar floating over the selection, as it does over a text view's. */
    @RequiresApi(23)
    private final class FloatingCallback extends ActionMode.Callback2 {
        /** The same items as the toolbar has below API 23. */
        private final SelectionCallback mItems = new SelectionCallback();

        @Override
        public boolean onCreateActionMode(@NonNull ActionMode mode, @NonNull Menu menu) {
            return mItems.onCreateActionMode(mode, menu);
        }

        @Override
        public boolean onPrepareActionMode(@NonNull ActionMode mode, @NonNull Menu menu) {
            return mItems.onPrepareActionMode(mode, menu);
        }

        @Override
        public boolean onActionItemClicked(@NonNull ActionMode mode, @NonNull MenuItem item) {
            return mItems.onActionItemClicked(mode, item);
        }

        @Override
        public void onDestroyActionMode(@NonNull ActionMode mode) {
            mItems.onDestroyActionMode(mode);
        }

        @Override
        public void onGetContentRect(@NonNull ActionMode mode, @NonNull View view,
                @NonNull Rect outRect) {
            RectF bounds = mSelection == null ? null : mSelection.getSelectionBounds();
            if (bounds == null) {
                super.onGetContentRect(mode, view, outRect);
                return;
            }
            bounds.roundOut(outRect);
        }
    }

    /**
     * Each block as a node of its own, holding its text and where it is, so a screen reader
     * reads the recognised text and lets the user move through it.
     */
    private final class TextAccessibility extends ExploreByTouchHelper {
        TextAccessibility() {
            super(TextSelectionView.this);
        }

        @Override
        protected int getVirtualViewAt(float x, float y) {
            List<RecognizedText.Block> blocks = blocks();
            for (int i = 0; i < blocks.size(); i++) {
                if (TextSelection.contains(blocks.get(i).corners(), x, y)) {
                    return i;
                }
            }
            return INVALID_ID;
        }

        @Override
        protected void getVisibleVirtualViews(@NonNull List<Integer> virtualViewIds) {
            for (int i = 0; i < blocks().size(); i++) {
                virtualViewIds.add(i);
            }
        }

        @Override
        protected void onPopulateNodeForVirtualView(int virtualViewId,
                @NonNull AccessibilityNodeInfoCompat node) {
            List<RecognizedText.Block> blocks = blocks();
            if (virtualViewId < 0 || virtualViewId >= blocks.size()) {
                // Asked about a block that a new text has since replaced.
                node.setText("");
                node.setBoundsInParent(new Rect());
                return;
            }
            RecognizedText.Block block = blocks.get(virtualViewId);
            node.setText(block.getText());
            Rect bounds = new Rect();
            block.getBoundingBox().roundOut(bounds);
            node.setBoundsInParent(bounds);
            node.addAction(AccessibilityNodeInfoCompat.ACTION_COPY);
        }

        @Override
        protected boolean onPerformActionForVirtualView(int virtualViewId, int action,
                @Nullable Bundle arguments) {
            List<RecognizedText.Block> blocks = blocks();
            if (action != AccessibilityNodeInfoCompat.ACTION_COPY || virtualViewId < 0
                    || virtualViewId >= blocks.size()) {
                return false;
            }
            ClipboardManager clipboard = (ClipboardManager)
                    getContext().getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard == null) {
                return false;
            }
            clipboard.setPrimaryClip(
                    ClipData.newPlainText(null, blocks.get(virtualViewId).getText()));
            return true;
        }

        @NonNull
        private List<RecognizedText.Block> blocks() {
            TextSelection selection = mSelection;
            return selection == null ? java.util.Collections.<RecognizedText.Block>emptyList()
                    : selection.getText().getBlocks();
        }
    }
}
