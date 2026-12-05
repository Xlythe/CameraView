package com.xlythe.view.camera.text;

import android.app.PendingIntent;
import android.app.RemoteAction;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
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
import android.util.Log;
import android.view.ActionMode;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import android.view.animation.AnimationUtils;

import androidx.annotation.ColorInt;
import androidx.annotation.IntDef;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.customview.widget.ExploreByTouchHelper;

import com.xlythe.view.camera.ui.ActionButtons;
import com.xlythe.view.camera.ui.LightLine;
import com.xlythe.view.camera.ui.LightWash;
import com.xlythe.view.camera.ui.Motion;
import com.xlythe.view.camera.ui.Palette;
import com.xlythe.view.camera.ui.Scrim;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Lets the user select and copy recognised text, laid over whatever it was read from: the camera
 * preview, held on a frame, or a picture.
 *
 * <p>Long-press a word to select it, drag the handles to take in more, and copy it from the
 * platform's own text-selection toolbar, the one a text view shows. Only the selection is drawn:
 * highlighted in the theme's {@code android:textColorHighlight}, with the theme's
 * {@code android:textSelectHandleLeft} and {@code android:textSelectHandleRight}, while the rest
 * of the picture dims. The highlight grows out from the finger onto each selected line, with
 * light spreading through it, follows the handles as they move, and lets go when the selection
 * is cleared; with the system's animations off, it just appears and goes. Every recognised block
 * is read out by accessibility services.</p>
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
 *
 * <p>The phone numbers, addresses, email addresses, links and dates in the text, as the system's
 * text classifier finds them from API 28, can be acted on. Tap one, or select all of it, and it is
 * selected whole, with the system's actions on it, such as calling a number or mapping an
 * address, drawn beside it as round buttons with the system's icons, in the barcode highlight's
 * style; their titles are read out by accessibility services. An
 * {@link EntityActionCallback} adds its own, or takes any away.</p>
 */
public class TextSelectionView extends View {
    /** Told what the user has selected. */
    public interface OnSelectionChangedListener {
        /** The selected text, as it reads, or empty once nothing is selected. */
        @MainThread
        void onSelectionChanged(@NonNull String selectedText);
    }

    /**
     * Offers actions on an entity in the text, as a text selection's toolbar offers actions on
     * what's selected.
     *
     * @see #setEntityActionCallback
     */
    public interface EntityActionCallback {
        /**
         * Called on the main thread as an entity is selected, for the actions to offer on it.
         * {@code menu} holds the system's own actions, if it has any, as items with the id
         * {@link android.R.id#textAssist}, each with the system's title and icon, in
         * {@link Menu#CATEGORY_SECONDARY}; remove any, or add your own, such as one with
         * {@link TextIntents#forEntity}'s intent where the system has none, which come before the
         * system's unless ordered after them. Each item, in order, is drawn beside the entity as
         * a round button with its icon. Nothing is drawn as text: the item's content
         * description, or else its title, is what accessibility services read out. Items with no
         * icon, hidden items, and any that don't fit in a row across the view are left out;
         * disabled ones show dimmed.
         */
        @MainThread
        void onCreateEntityActions(@NonNull TextEntity entity, @NonNull Menu menu);

        /**
         * Called on the main thread when one of the actions beside an entity is pressed.
         *
         * @return whether the press was handled. If not, a system action does what the system
         *     says, and any other item's intent, if it has one, is started.
         */
        @MainThread
        default boolean onEntityActionClicked(@NonNull TextEntity entity,
                @NonNull MenuItem item) {
            return false;
        }
    }

    /** One of the entities the system found in the text, and the words it spans. */
    private static final class Entity {
        /** What it is, and where in the text. */
        final TextEntity entity;
        /** Its first word's index, in reading order. */
        final int first;
        /** Its last word's index. */
        final int last;
        /** The system's actions on it, the likeliest first. */
        final List<RemoteAction> actions;
        /** Each action's icon, in the same order. */
        final List<Drawable> icons;

        Entity(@NonNull TextEntity entity, int first, int last,
                @NonNull List<RemoteAction> actions, @NonNull List<Drawable> icons) {
            this.entity = entity;
            this.first = first;
            this.last = last;
            this.actions = actions;
            this.icons = icons;
        }
    }

    /** The tag this logs under. */
    private static final String TAG = "TextSelectionView";

    /** The first accessibility id of an action's button; the blocks' ids come before it. */
    private static final int ACTION_ID_BASE = 1 << 16;

    /** How far, in density-independent pixels, a finger may land off a word and still take it. */
    private static final float TOUCH_SLOP_DP = 12f;

    /** The highlight's alpha when the theme gives a colour with none, out of 255. */
    private static final int DEFAULT_HIGHLIGHT_ALPHA = 0x66;

    /** How round a line's highlight is at its corners, in density-independent pixels. */
    private static final float RUN_RADIUS_DP = 3f;
    /** How wide the seed a highlight grows out of is, in density-independent pixels. */
    private static final float SEED_DP = 10f;
    /** How quickly a line's highlight follows a handle: its easing's time constant, in ms. */
    private static final float FOLLOW_MILLIS = 60f;
    /** The narrowest the light sweeping a selection is, in density-independent pixels. */
    private static final float SWEEP_BAND_DP = 24f;

    /** One selected line's highlight, as drawn: it eases after the selection. */
    private static final class Run {
        /** The line's block. */
        final int block;
        /** The line, in its block. */
        final int line;
        /** Where the line's selected words reach, corner by corner, x then y. */
        final float[] target = new float[8];
        /** Where its highlight is drawn, easing after {@link #target}. */
        final float[] shown = new float[8];
        /** Whether the line has left the selection, and its highlight is closing up. */
        boolean leaving;

        Run(int block, int line) {
            this.block = block;
            this.line = line;
        }
    }

    /** Dims the picture round the selection. */
    private final Scrim mScrim;
    /** Light passing through the selection as it appears. */
    private final LightWash mWash;
    /** Pixels per density-independent pixel. */
    private final float mDensity;
    /** The selected lines' highlights, in reading order. */
    private final List<Run> mRuns = new ArrayList<>();
    /** Every line's highlight, as one shape; reused. */
    private final Path mRunsPath = new Path();
    /** A line's highlight as drawn this frame; reused. */
    private final float[] mCorners = new float[8];
    /** The view's bounds; reused. */
    private final RectF mBounds = new RectF();
    /** The highlights' bounds; reused. */
    private final RectF mRunsBounds = new RectF();
    /** The highlight's own alpha, out of 255, before it fades. */
    private final int mHighlightAlpha;
    /** When the selection appeared, or -1 while it shows without having grown. */
    private long mRevealAt = -1;
    /** Whether a finger made the selection, so the highlight grows out of it. */
    private boolean mRevealFromTouch;
    /** Where the highlight grows out of, across. */
    private float mSeedX;
    /** Where the highlight grows out of, down. */
    private float mSeedY;
    /** When the selection was cleared, while the highlight lets go; -1 otherwise. */
    private long mClearAt = -1;
    /** The system's animator duration scale, as of the last change. */
    private float mScale = 1f;
    /** When the last frame was drawn, for easing the highlight after a handle. */
    private long mLastDrawAt;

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
    @Drag private int mDragging = DRAG_NONE;
    /** The toolbar offering to copy, while it is showing. */
    @Nullable private ActionMode mActionMode;
    /** Told what is selected, or null. */
    @Nullable private OnSelectionChangedListener mListener;
    /** Offers actions on the entities, beside the system's, or null for the system's alone. */
    @Nullable private EntityActionCallback mEntityCallback;
    /** The entities the system found in the text, in reading order; none until it has. */
    private final List<Entity> mEntities = new ArrayList<>();
    /** Counts the texts given, so that what the system finds in an older one is dropped. */
    private int mTextGeneration;
    /** Draws the actions' rings of light. */
    private final LightLine mLine;
    /** The actions beside the selected entity. */
    private final ActionButtons mButtons;
    /** The entity whose actions are out, or null. */
    @Nullable private Entity mActionsFor;
    /** When its actions came out. */
    private long mActionsAt;
    /** When its actions started going back into it, or -1 while they stay. */
    private long mActionsClearAt = -1;
    /** The system's pending intent for each of its items among the actions. */
    private final Map<MenuItem, PendingIntent> mSystemIntents = new HashMap<>();
    /** The action a finger went down on, or -1. */
    private int mPressing = -1;
    /** The actions' bounds, for the toolbar to float clear of; reused. */
    private final RectF mActionsBounds = new RectF();

    /** No handle is being dragged. */
    private static final int DRAG_NONE = 0;
    /** The start handle is being dragged. */
    private static final int DRAG_START = 1;
    /** The end handle is being dragged. */
    private static final int DRAG_END = 2;

    /** Which handle, if either, a finger holds. */
    @IntDef({DRAG_NONE, DRAG_START, DRAG_END})
    @Retention(RetentionPolicy.SOURCE)
    private @interface Drag {}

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
        mHighlightAlpha = mHighlightPaint.getAlpha();
        mDensity = context.getResources().getDisplayMetrics().density;
        mScrim = new Scrim(context);
        Palette palette = new Palette(context);
        mWash = new LightWash(palette);
        mLine = new LightLine(context, palette);
        mButtons = new ActionButtons(this);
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
                if (!selectEntityAt(event.getX(), event.getY())) {
                    performClick();
                }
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
        // New text puts the old highlight away at once: it would be over other words now.
        mRuns.clear();
        mClearAt = -1;
        finishActionMode();
        putActionsAway();
        mEntities.clear();
        int generation = ++mTextGeneration;
        if (text != null && Build.VERSION.SDK_INT >= 28) {
            String full = text.getText();
            SystemTextActions.findAsync(getContext(), full, true /* withActions */,
                    links -> onEntitiesRead(generation, full, links));
        }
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
        // The highlight moves with the picture at once, rather than easing after it; one
        // letting go is left to finish where it was.
        if (mClearAt < 0) {
            syncRuns();
            for (Run run : mRuns) {
                System.arraycopy(run.target, 0, run.shown, 0, 8);
            }
        }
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
        boolean appearing = !mSelection.hasSelection();
        mSelection.selectAll();
        if (appearing) {
            reveal(false, 0f, 0f);
        }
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
        mScale = Motion.durationScale(getContext());
        mClearAt = now();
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

    /**
     * Offers actions of the app's own on the entities in the text, beside or in place of the
     * system's, or null for the system's alone, as by default.
     */
    @MainThread
    public void setEntityActionCallback(@Nullable EntityActionCallback callback) {
        if (callback == mEntityCallback) {
            return;
        }
        mEntityCallback = callback;
        // Asked afresh for the entity selected now, if one is.
        putActionsAway();
        updateActions();
    }

    @Override
    public boolean onTouchEvent(@NonNull MotionEvent event) {
        TextSelection selection = mSelection;
        if (selection == null || !isEnabled()) {
            return false;
        }
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            mPressing = actionAt(event.getX(), event.getY());
        }
        if (mPressing >= 0) {
            // A press on an action is the action's, as a button's is.
            if (action == MotionEvent.ACTION_UP
                    && actionAt(event.getX(), event.getY()) == mPressing) {
                press(mPressing, event.getX(), event.getY());
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                mPressing = -1;
            }
            return true;
        }
        if (action == MotionEvent.ACTION_DOWN) {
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
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mLine.attach(this);
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        mButtons.updateSafeArea();
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        long now = now();
        float sinceLast = mLastDrawAt == 0 ? Motion.ENDED
                : Motion.elapsed(now, mLastDrawAt, mScale);
        mLastDrawAt = now;
        if (mRuns.isEmpty()) {
            return;
        }
        boolean clearing = mClearAt >= 0;
        float letGo = clearing
                ? Math.min(1f, Motion.elapsed(now, mClearAt, mScale) / Motion.CLEAR_MILLIS) : 0f;
        if (letGo >= 1f) {
            mRuns.clear();
            mClearAt = -1;
            putActionsAway();
            return;
        }
        float t = mRevealAt < 0 ? Motion.ENDED : Motion.elapsed(now, mRevealAt, mScale);
        boolean animating = clearing || t < Math.max(Motion.MORPH_MILLIS, Motion.REVEAL_MILLIS);
        if (!clearing) {
            animating |= follow(sinceLast >= Motion.ENDED ? 1f
                    : 1f - (float) Math.exp(-sinceLast / FOLLOW_MILLIS));
        }
        float pull = Motion.pull(t, letGo);
        float opacity = 1f - letGo * letGo * letGo;

        // Every line's highlight, grown out of the seed as far as the pull has come.
        mRunsPath.rewind();
        Path holes = mScrim.holes();
        float radius = RUN_RADIUS_DP * mDensity;
        for (Run run : mRuns) {
            seedOf(run.shown);
            float size = Math.max(1f, Math.max(span(run.shown, 0, 2), span(run.shown, 0, 6)));
            float scale = Motion.lerp(Math.min(1f, SEED_DP * mDensity / size), 1f, pull);
            for (int i = 0; i < 4; i++) {
                mCorners[i * 2] = mSeedX + (run.shown[i * 2] - mSeedX) * scale;
                mCorners[i * 2 + 1] = mSeedY + (run.shown[i * 2 + 1] - mSeedY) * scale;
            }
            addRounded(mRunsPath, mCorners, radius);
            addRounded(holes, mCorners, radius);
        }

        // The rest of the picture dims behind it.
        float scrim = Motion.easeOut(t / Motion.SCRIM_MILLIS) * opacity;
        if (scrim > 0.004f) {
            mBounds.set(0, 0, getWidth(), getHeight());
            mScrim.drawAroundHoles(canvas, mBounds, scrim);
        }
        mHighlightPaint.setAlpha(Math.round(mHighlightAlpha * opacity));
        canvas.drawPath(mRunsPath, mHighlightPaint);
        mHighlightPaint.setAlpha(mHighlightAlpha);

        // Light through it as it appears: from the finger, or across it once.
        if (!clearing) {
            mRunsPath.computeBounds(mRunsBounds, false);
            if (mRevealFromTouch && t < Motion.RIPPLE_MILLIS) {
                float u = t / Motion.RIPPLE_MILLIS;
                float reach = (float) Math.hypot(mRunsBounds.width(), mRunsBounds.height());
                mWash.drawRing(canvas, mRunsPath, mSeedX, mSeedY, Motion.easeOut(u) * reach,
                        1f - u);
            } else if (!mRevealFromTouch && mRevealAt >= 0) {
                mWash.drawSweep(canvas, mRunsPath, mRunsBounds,
                        (t - Motion.SWEEP_DELAY_MILLIS) / Motion.SWEEP_MILLIS,
                        SWEEP_BAND_DP * mDensity, 1f);
            }
        }

        TextSelection selection = mSelection;
        if (!clearing && selection != null && selection.hasSelection()) {
            int alpha = Math.round(255 * Motion.easeOut(t / Motion.SCRIM_MILLIS));
            drawHandle(canvas, mStartHandle, startHandlePoint(selection), true, alpha);
            drawHandle(canvas, mEndHandle, endHandlePoint(selection), false, alpha);
        }
        animating |= drawActions(canvas, now, letGo);
        if (animating) {
            ViewCompat.postInvalidateOnAnimation(this);
        }
    }

    /** Starts the highlight growing, out of a finger or out of the selection's middle. */
    private void reveal(boolean fromTouch, float x, float y) {
        mScale = Motion.durationScale(getContext());
        mRevealAt = now();
        mRevealFromTouch = fromTouch;
        mSeedX = x;
        mSeedY = y;
        mClearAt = -1;
        mRuns.clear();
    }

    /**
     * Where a growing or letting-go highlight is pulled from: the finger, or, for a selection
     * made without one, the middle of what's selected. A finished highlight lets go towards
     * its own middle.
     */
    private void seedOf(@NonNull float[] corners) {
        if (mRevealFromTouch && mRevealAt >= 0) {
            return;
        }
        if (mRevealAt >= 0 && !mRuns.isEmpty()) {
            // The selection's middle, from its first line's start to its last line's end.
            float[] first = mRuns.get(0).shown;
            float[] last = mRuns.get(mRuns.size() - 1).shown;
            mSeedX = (first[0] + last[4]) / 2f;
            mSeedY = (first[1] + last[5]) / 2f;
            return;
        }
        mSeedX = (corners[0] + corners[2] + corners[4] + corners[6]) / 4f;
        mSeedY = (corners[1] + corners[3] + corners[5] + corners[7]) / 4f;
    }

    /**
     * Matches the highlights to the selection's lines: a line still selected eases to its new
     * reach, a newly selected one opens from the side the selection grew on, and one no longer
     * selected closes up towards the selection.
     */
    private void syncRuns() {
        TextSelection selection = mSelection;
        List<Run> next = new ArrayList<>();
        if (selection != null && selection.hasSelection()) {
            // One run per line, from its first selected word's left edge to its last's right
            // edge, so the spaces between words are highlighted too, as a text view does.
            int index = selection.getStart();
            while (index <= selection.getEnd()) {
                TextSelection.Slot first = selection.slot(index);
                int last = index;
                while (last + 1 <= selection.getEnd()
                        && selection.slot(last + 1).block == first.block
                        && selection.slot(last + 1).line == first.line) {
                    last++;
                }
                float[] from = first.piece.corners();
                float[] to = selection.slot(last).piece.corners();
                Run run = find(first.block, first.line);
                boolean opening = run == null;
                if (opening) {
                    run = new Run(first.block, first.line);
                }
                run.leaving = false;
                run.target[0] = from[0];
                run.target[1] = from[1];
                run.target[2] = to[2];
                run.target[3] = to[3];
                run.target[4] = to[4];
                run.target[5] = to[5];
                run.target[6] = from[6];
                run.target[7] = from[7];
                if (opening) {
                    // Growing at the end, it opens from its start; at the start, from its end.
                    boolean atEnd = mRuns.isEmpty() || !next.isEmpty();
                    collapse(run.target, atEnd, run.shown);
                    if (mRuns.isEmpty()) {
                        System.arraycopy(run.target, 0, run.shown, 0, 8);
                    }
                }
                next.add(run);
                index = last + 1;
            }
        }
        for (Run run : mRuns) {
            if (!next.contains(run)) {
                // Closes towards the selection: an earlier line to its end, a later one to its
                // start.
                boolean before = !next.isEmpty() && compare(run, next.get(0)) < 0;
                run.leaving = true;
                collapse(run.shown.clone(), !before, run.target);
                next.add(before ? 0 : next.size(), run);
            }
        }
        mRuns.clear();
        mRuns.addAll(next);
    }

    /**
     * Eases every highlight towards its line's reach, and drops those that have closed up.
     *
     * @return whether any still moves
     */
    private boolean follow(float amount) {
        boolean moving = false;
        for (int r = mRuns.size() - 1; r >= 0; r--) {
            Run run = mRuns.get(r);
            float gap = 0f;
            for (int i = 0; i < 8; i++) {
                float d = run.target[i] - run.shown[i];
                gap = Math.max(gap, Math.abs(d));
                run.shown[i] += d * amount;
            }
            if (gap > 0.5f) {
                moving = true;
            } else if (run.leaving) {
                mRuns.remove(r);
            }
        }
        return moving;
    }

    /** The highlight of a line, if it has one. */
    @Nullable
    private Run find(int block, int line) {
        for (Run run : mRuns) {
            if (run.block == block && run.line == line) {
                return run;
            }
        }
        return null;
    }

    /** Which of two lines reads first. */
    private static int compare(@NonNull Run a, @NonNull Run b) {
        return a.block != b.block ? Integer.compare(a.block, b.block)
                : Integer.compare(a.line, b.line);
    }

    /** A line's reach closed up to nothing at its start or its end. */
    private static void collapse(@NonNull float[] corners, boolean toStart,
            @NonNull float[] out) {
        float[] copy = corners.clone();
        for (int i = 0; i < 2; i++) {
            float startTop = copy[i];
            float endTop = copy[2 + i];
            float endBottom = copy[4 + i];
            float startBottom = copy[6 + i];
            float top = toStart ? startTop : endTop;
            float bottom = toStart ? startBottom : endBottom;
            out[i] = top;
            out[2 + i] = top;
            out[4 + i] = bottom;
            out[6 + i] = bottom;
        }
    }

    /** How far apart two corners are. */
    private static float span(@NonNull float[] corners, int a, int b) {
        return (float) Math.hypot(corners[b] - corners[a], corners[b + 1] - corners[a + 1]);
    }

    /** Adds a line's highlight, its corners rounded, to a path. */
    private static void addRounded(@NonNull Path path, @NonNull float[] corners, float radius) {
        for (int corner = 0; corner < 4; corner++) {
            int before = (corner + 3) % 4;
            int after = (corner + 1) % 4;
            float px = corners[corner * 2];
            float py = corners[corner * 2 + 1];
            float backLength = span(corners, corner * 2, before * 2);
            float onLength = span(corners, corner * 2, after * 2);
            float bend = Math.min(radius, Math.min(backLength, onLength) * 0.45f);
            float startX = backLength > 0f
                    ? px + (corners[before * 2] - px) / backLength * bend : px;
            float startY = backLength > 0f
                    ? py + (corners[before * 2 + 1] - py) / backLength * bend : py;
            float endX = onLength > 0f ? px + (corners[after * 2] - px) / onLength * bend : px;
            float endY = onLength > 0f
                    ? py + (corners[after * 2 + 1] - py) / onLength * bend : py;
            if (corner == 0) {
                path.moveTo(startX, startY);
            } else {
                path.lineTo(startX, startY);
            }
            path.quadTo(px, py, endX, endY);
        }
        path.close();
    }

    private static long now() {
        return AnimationUtils.currentAnimationTimeMillis();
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
        boolean appearing = !selection.hasSelection();
        Entity entity = entityOf(word);
        // A word of an entity selects all of it, as a text view's smart selection does.
        selection.select(entity != null ? entity.first : word, entity != null ? entity.last : word);
        if (appearing) {
            reveal(true, x, y);
        }
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        onSelectionChanged();
    }

    /**
     * Selects the entity under a point, as a tap does, and offers its actions.
     *
     * @return whether there was one there
     */
    @VisibleForTesting
    boolean selectEntityAt(float x, float y) {
        TextSelection selection = mSelection;
        if (selection == null) {
            return false;
        }
        int word = selection.wordAt(x, y, mTouchSlop);
        Entity entity = word < 0 ? null : entityOf(word);
        if (entity == null) {
            return false;
        }
        boolean appearing = !selection.hasSelection();
        selection.select(entity.first, entity.last);
        if (appearing) {
            reveal(true, x, y);
        }
        onSelectionChanged();
        return true;
    }

    /** The entities the system found, as entities of the text. */
    @VisibleForTesting
    @NonNull
    List<TextEntity> getEntities() {
        List<TextEntity> entities = new ArrayList<>(mEntities.size());
        for (Entity entity : mEntities) {
            entities.add(entity.entity);
        }
        return entities;
    }

    /** The actions out beside the selected entity, in order. */
    @VisibleForTesting
    @NonNull
    List<ActionButtons.Action> getActions() {
        return mActionsClearAt >= 0 ? Collections.<ActionButtons.Action>emptyList()
                : mButtons.getActions();
    }

    /**
     * Lays the actions out for now, and says where each is, x then y, and how far each has grown
     * out of the entity.
     */
    @VisibleForTesting
    void actionsAt(long now, @NonNull float[] centres, @NonNull float[] growth) {
        layoutActions(now, 0f);
        mButtons.getLayout(centres, growth);
    }

    /**
     * Takes the entities the system found for this view's text, as its classifier would, in
     * place of whatever the classifier answers for it.
     */
    @VisibleForTesting
    @RequiresApi(28)
    void onEntitiesFound(@NonNull List<SystemTextActions.Link> links) {
        RecognizedText text = mText;
        if (text != null) {
            onEntitiesRead(++mTextGeneration, text.getText(), links);
        }
    }

    /** Takes what the system found in a text, unless newer text has taken its place. */
    @RequiresApi(28)
    private void onEntitiesRead(int generation, @NonNull String full,
            @NonNull List<SystemTextActions.Link> links) {
        TextSelection selection = mSelection;
        if (generation != mTextGeneration || selection == null) {
            return;
        }
        mEntities.clear();
        mEntities.addAll(entitiesOf(selection, full, links));
        // What's selected may be one of them, now that they're known, and its toolbar floats
        // clear of their actions. With nothing selected there is no toolbar to bring out.
        updateActions();
        if (selection.hasSelection()) {
            startActionModeIfNeeded();
        }
    }

    /** Whether the platform's toolbar is out. */
    @VisibleForTesting
    boolean isToolbarShowing() {
        return mActionMode != null;
    }

    /**
     * The words each entity spans: those whose letters overlap it, each word found in the text
     * after the last.
     */
    @RequiresApi(28)
    @NonNull
    private static List<Entity> entitiesOf(@NonNull TextSelection selection,
            @NonNull String full, @NonNull List<SystemTextActions.Link> links) {
        int count = selection.size();
        int[] starts = new int[count];
        int[] ends = new int[count];
        int cursor = 0;
        for (int i = 0; i < count; i++) {
            String word = selection.slot(i).piece.getText();
            int at = word.isEmpty() ? -1 : full.indexOf(word, cursor);
            starts[i] = at;
            ends[i] = at < 0 ? -1 : at + word.length();
            if (at >= 0) {
                cursor = ends[i];
            }
        }
        List<Entity> entities = new ArrayList<>();
        for (SystemTextActions.Link link : links) {
            int first = -1;
            int last = -1;
            for (int i = 0; i < count; i++) {
                if (starts[i] >= 0 && starts[i] < link.end && ends[i] > link.start) {
                    if (first < 0) {
                        first = i;
                    }
                    last = i;
                }
            }
            if (first >= 0) {
                entities.add(new Entity(link.toEntity(full), first, last, link.actions,
                        link.icons));
            }
        }
        return entities;
    }

    /** The entity a word is part of, if any. */
    @Nullable
    private Entity entityOf(int word) {
        for (Entity entity : mEntities) {
            if (word >= entity.first && word <= entity.last) {
                return entity;
            }
        }
        return null;
    }

    /**
     * Brings out the actions of the entity selected now, if what's selected is exactly one, and
     * puts away those of one no longer selected.
     */
    private void updateActions() {
        TextSelection selection = mSelection;
        Entity selected = null;
        if (selection != null && selection.hasSelection()) {
            for (Entity entity : mEntities) {
                if (entity.first == selection.getStart() && entity.last == selection.getEnd()) {
                    selected = entity;
                    break;
                }
            }
        }
        if (selected == mActionsFor && (selected == null || mActionsClearAt < 0)) {
            return;
        }
        if (selected == null) {
            // They go back into the entity, as the selection would.
            mActionsClearAt = now();
            mAccessibility.invalidateRoot();
            invalidate();
            return;
        }
        mActionsFor = selected;
        mActionsClearAt = -1;
        mSystemIntents.clear();
        Menu menu = mButtons.newMenu();
        if (Build.VERSION.SDK_INT >= 28) {
            for (int i = 0; i < selected.actions.size(); i++) {
                SystemTextActions.add(menu, selected.actions.get(i), selected.icons.get(i),
                        mSystemIntents);
            }
        }
        if (mEntityCallback != null) {
            mEntityCallback.onCreateEntityActions(selected.entity, menu);
        }
        mButtons.set(menu);
        mScale = Motion.durationScale(getContext());
        mActionsAt = now();
        mAccessibility.invalidateRoot();
        invalidate();
    }

    /** Puts the actions away at once, as when the text changes. */
    private void putActionsAway() {
        mActionsFor = null;
        mActionsClearAt = -1;
        mPressing = -1;
        mSystemIntents.clear();
        if (!mButtons.isEmpty()) {
            mButtons.clear();
            mAccessibility.invalidateRoot();
        }
    }

    /**
     * Lays the actions out for now beside the selected entity: they grow out of it once its
     * highlight lands, and go back into it with the selection, or on their own when another
     * selection leaves the entity.
     *
     * @param selectionLetGo how far the selection has cleared
     * @return how far the actions have gone back, from 0 to 1
     */
    private float layoutActions(long now, float selectionLetGo) {
        Entity entity = mActionsFor;
        TextSelection selection = mSelection;
        if (entity == null || selection == null || mButtons.isEmpty()) {
            return 1f;
        }
        RectF bounds = selection.slot(entity.first).piece.getBoundingBox();
        for (int i = entity.first + 1; i <= entity.last; i++) {
            bounds.union(selection.slot(i).piece.getBoundingBox());
        }
        float letGo = mActionsClearAt < 0 ? selectionLetGo
                : Math.max(selectionLetGo, Math.min(1f,
                        Motion.elapsed(now, mActionsClearAt, mScale) / Motion.CLEAR_MILLIS));
        float since = Motion.elapsed(now, mActionsAt, mScale)
                - Motion.ARRIVAL * Motion.MORPH_MILLIS;
        mButtons.layout(bounds, since, letGo);
        return letGo;
    }

    /**
     * Draws the actions beside the selected entity.
     *
     * @return whether they are still moving
     */
    private boolean drawActions(@NonNull Canvas canvas, long now, float selectionLetGo) {
        if (mActionsFor == null || mButtons.isEmpty()) {
            return false;
        }
        float letGo = layoutActions(now, selectionLetGo);
        if (letGo >= 1f) {
            putActionsAway();
            return false;
        }
        float t = Motion.elapsed(now, mActionsAt, mScale);
        float live = Motion.ARRIVAL * Motion.MORPH_MILLIS;
        float flow = mScale <= 0f ? 0f : t <= live ? Motion.FLOW_PER_SECOND * t / 1000f
                : Motion.settlingFlow(Motion.FLOW_PER_SECOND * live / 1000f, t - live);
        mLine.beginFrame();
        boolean moving = mButtons.draw(canvas, mLine, mWash, mScrim.dim(), now, mScale, flow,
                1f);
        return moving || letGo > 0f || t < live + Motion.MORPH_MILLIS
                + ActionButtons.MAX_ACTIONS * ActionButtons.STAGGER_MILLIS
                || (mScale > 0f && t < live + 5 * Motion.SETTLE_MILLIS);
    }

    /** The action whose button a point lands on, if it is out far enough to take it; else -1. */
    private int actionAt(float x, float y) {
        if (mActionsFor == null || mActionsClearAt >= 0 || mButtons.isEmpty()) {
            return -1;
        }
        layoutActions(now(), 0f);
        return mButtons.actionAt(x, y);
    }

    /**
     * Presses an action: light spreads through it from the finger, and the app hears of it; one
     * it leaves does what the system says, or starts the item's intent.
     */
    private void press(int index, float x, float y) {
        Entity entity = mActionsFor;
        if (entity == null || index >= mButtons.size()
                || !mButtons.getActions().get(index).item.isEnabled()) {
            return;
        }
        MenuItem item = mButtons.press(index, x, y, now());
        mAccessibility.sendEventForVirtualView(ACTION_ID_BASE + index,
                AccessibilityEvent.TYPE_VIEW_CLICKED);
        if (mEntityCallback != null && mEntityCallback.onEntityActionClicked(entity.entity, item)) {
            return;
        }
        PendingIntent system = mSystemIntents.get(item);
        if (system != null && Build.VERSION.SDK_INT >= 28) {
            SystemTextActions.send(getContext(), system);
            return;
        }
        Intent intent = item.getIntent();
        if (intent != null) {
            try {
                getContext().startActivity(intent);
            } catch (ActivityNotFoundException | SecurityException e) {
                Log.w(TAG, "Nothing could open the action " + item.getTitle(), e);
            }
        }
    }

    /** The bounds of the actions once out, where the toolbar should not cover them. */
    @Nullable
    private RectF actionsBounds() {
        if (mActionsFor == null || mActionsClearAt >= 0 || mButtons.isEmpty()) {
            return null;
        }
        layoutActions(now(), 0f);
        float radius = ActionButtons.SIZE_DP / 2f * getResources().getDisplayMetrics().density;
        mActionsBounds.setEmpty();
        for (int i = 0; i < mButtons.size(); i++) {
            float x = mButtons.targetX(i);
            float y = mButtons.targetY(i);
            mActionsBounds.union(x - radius, y - radius, x + radius, y + radius);
        }
        return mActionsBounds;
    }

    /** Draws the new selection, says what it is, and shows the toolbar. */
    private void onSelectionChanged() {
        syncRuns();
        notifySelectionChanged();
        updateActions();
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
    @Drag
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
                syncRuns();
                notifySelectionChanged();
                updateActions();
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
            @NonNull float[] point, boolean start, int alpha) {
        RectF bounds = handleBounds(handle, point, start);
        if (handle != null) {
            handle.setBounds(Math.round(bounds.left), Math.round(bounds.top),
                    Math.round(bounds.right), Math.round(bounds.bottom));
            handle.setAlpha(alpha);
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
            // The toolbar floats clear of the entity's actions too, rather than over them.
            RectF actions = actionsBounds();
            if (actions != null) {
                bounds.union(actions);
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
            int action = actionAt(x, y);
            if (action >= 0) {
                return ACTION_ID_BASE + action;
            }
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
            if (mActionsFor != null && mActionsClearAt < 0) {
                for (int i = 0; i < mButtons.size(); i++) {
                    virtualViewIds.add(ACTION_ID_BASE + i);
                }
            }
        }

        @Override
        protected void onPopulateNodeForVirtualView(int virtualViewId,
                @NonNull AccessibilityNodeInfoCompat node) {
            if (virtualViewId >= ACTION_ID_BASE) {
                // Where it is once out, which is where a screen reader's user will find it.
                layoutActions(now(), 0f);
                mButtons.populateNode(virtualViewId - ACTION_ID_BASE, node);
                return;
            }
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
            if (virtualViewId >= ACTION_ID_BASE) {
                int index = virtualViewId - ACTION_ID_BASE;
                if (action != AccessibilityNodeInfoCompat.ACTION_CLICK || mActionsFor == null
                        || mActionsClearAt >= 0 || index >= mButtons.size()) {
                    return false;
                }
                layoutActions(now(), 0f);
                press(index, mButtons.targetX(index), mButtons.targetY(index));
                return true;
            }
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
            return selection == null ? Collections.<RecognizedText.Block>emptyList()
                    : selection.getText().getBlocks();
        }
    }
}
