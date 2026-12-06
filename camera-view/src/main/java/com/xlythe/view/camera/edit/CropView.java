package com.xlythe.view.camera.edit;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.FloatRange;
import androidx.annotation.IntDef;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.core.view.ViewCompat;

import com.xlythe.view.camera.ui.Haptics;
import com.xlythe.view.camera.ui.Motion;
import com.xlythe.view.camera.ui.Scrim;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Crops, turns, flips, straightens and squares up a picture on screen, editing the geometry of a
 * {@link PictureEdits}: drag a corner or an edge of the frame, or the frame itself, and the
 * picture beneath shows what the edit keeps.
 *
 * <p>A corner dragged with a fixed proportion pivots on the opposite corner. Straightening
 * shrinks the frame as far as it must to stay inside the turned picture, so no empty corner is
 * ever kept.</p>
 *
 * <p>The frame snaps, with a tick of haptic feedback, to what the picture shows: the edges of
 * a page or card in it, the bars across a screenshot's top and bottom, and, dragged by a
 * corner, the proportions of a square, 4:3, 16:9, a page, a card or the picture itself.</p>
 *
 * <p>In perspective mode the view shows the whole picture with four corner handles instead, to
 * square up a page or card photographed at an angle; they pull onto the page if one is found,
 * and snap to its corners. {@link #fitDocument()} squares the page up in one step.</p>
 *
 * <p>The frame, its handles and the grid are drawn in the theme's
 * {@code colorControlActivated}; what lies outside the frame is dimmed by black at a share of
 * the theme's {@code android:backgroundDimAmount}. Nothing is written.</p>
 */
public class CropView extends View {
    /** When the grid of thirds is drawn. */
    @IntDef({GRID_NONE, GRID_WHILE_DRAGGING, GRID_ALWAYS})
    @Retention(RetentionPolicy.SOURCE)
    public @interface GridMode {}

    /** Never. */
    public static final int GRID_NONE = 0;
    /** Only while the frame is being dragged. The default. */
    public static final int GRID_WHILE_DRAGGING = 1;
    /** Always. */
    public static final int GRID_ALWAYS = 2;

    /** The space kept round the picture, in density-independent pixels. */
    private static final float PADDING_DP = 24f;
    /** How far a touch reaches a corner or edge, in dp. */
    private static final float REACH_DP = 24f;
    /** How close the frame comes to something before it snaps to it, in dp. */
    private static final float SNAP_DP = 10f;
    /** The smallest the frame becomes on screen, in dp. */
    private static final float MIN_FRAME_DP = 48f;

    /** How far from level, in degrees, a page's edge may lie and still be snapped to. */
    private static final double LEVEL_DEGREES = 3;

    /** Width over height of the proportions a frame dragged by a corner snaps to. */
    @VisibleForTesting
    static final float[] PROPORTIONS = {
        1f, 4f / 3f, 3f / 4f, 16f / 9f, 9f / 16f, 85.6f / 54f, 54f / 85.6f, 210f / 297f,
        297f / 210f, 8.5f / 11f, 11f / 8.5f,
    };

    /** What a touch is dragging. */
    private static final int DRAG_NONE = 0;
    private static final int DRAG_FRAME = 1;
    private static final int DRAG_LEFT = 2;
    private static final int DRAG_TOP = 4;
    private static final int DRAG_RIGHT = 8;
    private static final int DRAG_BOTTOM = 16;
    /** One of the four perspective corners: this plus its index. */
    private static final int DRAG_CORNER = 32;

    /** What the last step was, so a run of straightening is one step. */
    private static final int STEP_OTHER = 0;
    private static final int STEP_STRAIGHTEN = 1;

    /** The picture, upright, at about the screen's size, or null. */
    @Nullable private Bitmap mPicture;
    /** The edits, whose geometry this changes and whose filter and overlay it keeps. */
    @NonNull private PictureEdits mEdits = new PictureEdits.Builder().build();
    /** The edits as steps, for undo. */
    private final History<PictureEdits> mHistory = new History<>(mEdits,
            History.DEFAULT_CAPACITY);
    /** What the last step was. */
    private int mLastStep = STEP_OTHER;
    /** The crop, in the turned, flipped and straightened frame's units. */
    private final RectF mCrop = new RectF();
    /** The crop where the finger has dragged it, before snapping, during a drag. */
    private final RectF mRawCrop = new RectF();
    /** A fixed proportion, width over height, or 0 for any. */
    private float mAspect;
    /** When the grid is drawn. */
    @GridMode private int mGridMode = GRID_WHILE_DRAGGING;
    /** Told when the edits change. */
    @Nullable private OnEditsChangedListener mListener;
    /** Whether the frame snaps to what the picture shows. */
    private boolean mSnapping = true;
    /** Whether the four perspective corners show, instead of the frame. */
    private boolean mPerspectiveMode;
    /** The perspective corners being dragged, as fractions of the upright picture. */
    private final float[] mCorners = Perspective.WHOLE.clone();

    /** A page or card's corners, as fractions of the upright picture, or null if none. */
    @Nullable private float[] mDocument;
    /** Where a screenshot's bars end, as fractions of its height, or null if none. */
    @Nullable private float[] mBars;
    /** Lines the frame's left and right edges snap to, in the frame's units. */
    private final List<Float> mSnapX = new ArrayList<>();
    /** Lines the frame's top and bottom edges snap to, in the frame's units. */
    private final List<Float> mSnapY = new ArrayList<>();
    /** What the frame is snapped to now, so the tick comes once as it arrives. */
    @Nullable private Object mSnappedTo;

    /** Maps the frame to the view. */
    private final Matrix mFrameToView = new Matrix();
    /** Maps the whole upright picture to the view, in perspective mode. */
    private final Matrix mPictureToView = new Matrix();
    /** What is being dragged. */
    private int mDrag = DRAG_NONE;
    /** Where the drag was last, in the view. */
    private float mLastX;
    private float mLastY;
    /** How far a quarter turn has animated, -1 to 1, or 0. */
    private float mTurnProgress;
    /** The quarter turn's animation, or null. */
    @Nullable private ValueAnimator mTurnAnimator;
    /** A page being shown squared up by {@link #fitDocument()}, or null once it has settled. */
    @Nullable private DocumentFit mFit;
    /**
     * Where the perspective corners are pulling onto the page from, as fractions of the upright
     * picture, or null once they are where {@link #mCorners} says.
     */
    @Nullable private float[] mCornersFrom;
    /** When the fit or the corners' pull started, on the uptime clock. */
    private long mMotionStart;
    /** The system's animator duration scale as the fit or the pull started. */
    private float mMotionScale = 1f;
    /** Ticks once as the outline or the corners land on the page. */
    private final Runnable mLanded = () -> Haptics.found(this);
    /**
     * Times {@link #mLanded}. Not the view's own queue, which holds what's posted to it until
     * it's attached.
     */
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    /** The outline being drawn during a fit; reused. */
    private final float[] mOutline = new float[8];
    /** Takes the page onto the outline during a fit; reused. */
    private final Matrix mWarp = new Matrix();
    /** The outline as a path during a fit; reused. */
    private final Path mOutlinePath = new Path();
    /** The scrim round the outline during a fit; reused. */
    private final Path mOutlineScrim = new Path();

    /** Draws the picture, through the edits' filter. */
    private final Paint mPicturePaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    /** Draws the edits' overlay, through their filter if they say so. */
    private final Paint mOverlayPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    /** The colour matrix the picture is drawn through, kept to notice a new one. */
    @Nullable private float[] mShownColors;
    /** Maps the edits' overlay over the upright picture, and on to the view. */
    private final Matrix mOverlayToView = new Matrix();
    /** Dims what lies outside the frame. */
    private final Paint mScrim = new Paint();
    /** Draws the frame. */
    private final Paint mFrame = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Draws the grid. */
    private final Paint mGrid = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Draws the frame's corner handles. */
    private final Paint mHandles = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Fills the perspective corners' handles. */
    private final Paint mDots = new Paint(Paint.ANTI_ALIAS_FLAG);

    public CropView(@NonNull Context context) {
        this(context, null);
    }

    public CropView(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        int accent = Build.VERSION.SDK_INT >= 21 ? DrawingView.themeColor(context,
                android.R.attr.colorControlActivated, Color.WHITE) : Color.WHITE;
        mScrim.setColor(Color.BLACK);
        mScrim.setAlpha(Math.round(255 * new Scrim(context).dim()));
        mFrame.setStyle(Paint.Style.STROKE);
        mFrame.setStrokeWidth(dp(1.5f));
        mFrame.setColor(accent);
        mGrid.setStyle(Paint.Style.STROKE);
        mGrid.setStrokeWidth(dp(0.75f));
        mGrid.setColor((accent & 0x00FFFFFF) | 0x99000000);
        mHandles.setStyle(Paint.Style.STROKE);
        mHandles.setStrokeWidth(dp(4));
        mHandles.setStrokeCap(Paint.Cap.SQUARE);
        mHandles.setColor(accent);
        mDots.setColor(accent);
        setHapticFeedbackEnabled(true);
    }

    // ---------- What it edits ----------

    /**
     * The picture to crop, upright, at about the screen's size: such as one decoded small with
     * {@link PictureEditor} and no edits, or a thumbnail. Its proportions must be the picture's.
     * A page, card or screenshot bars in it are found now, to snap to, in this picture alone:
     * the edits' filter and overlay, drawn over it, are not searched.
     */
    @MainThread
    public void setPicture(@Nullable Bitmap picture) {
        settle();
        mPicture = picture;
        mDocument = picture == null ? null : DocumentDetector.findCorners(picture);
        mBars = picture == null ? null : DocumentDetector.findBars(picture);
        if (!mPerspectiveMode) {
            resetCorners();
        }
        refresh();
    }

    /**
     * Shows these edits: their geometry to change, and their filter and overlay drawn over the
     * picture, which this does not change.
     *
     * <p>Edits with the same geometry as the view's own, differing only in their filter,
     * overlay or page cleanup, keep the steps to undo, which go on taking back the geometry
     * alone. Edits with any other geometry start again, with nothing to undo.</p>
     */
    @MainThread
    public void setEdits(@NonNull PictureEdits edits) {
        if (sameGeometry(edits, mEdits)) {
            // Only what is drawn over the picture changed, so each step takes it on.
            mHistory.replaceAll(step -> withGeometryOf(edits, step));
            mEdits = withGeometryOf(edits, mEdits);
            showLooks();
            invalidate();
            return;
        }
        settle();
        mEdits = edits;
        mHistory.reset(edits);
        mLastStep = STEP_OTHER;
        showLooks();
        resetCorners();
        refresh();
    }

    /** The edits as they stand, with the geometry set here. */
    @MainThread
    @NonNull
    public PictureEdits getEdits() {
        return mEdits;
    }

    /** Hears the geometry change: as each drag ends, and after each turn, flip and undo. */
    @MainThread
    public void setOnEditsChangedListener(@Nullable OnEditsChangedListener listener) {
        mListener = listener;
    }

    /** Fixes the frame's proportions, such as 1, 1 for a square, fitting it inside the crop. */
    @MainThread
    public void setAspectRatio(int width, int height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("A proportion is positive: " + width + ":"
                    + height);
        }
        mAspect = width / (float) height;
        fitAspect();
        commitCrop();
    }

    /** Lets the frame take any proportions. */
    @MainThread
    public void setFreeAspectRatio() {
        mAspect = 0;
    }

    /** Fixes the frame to the turned picture's own proportions. */
    @MainThread
    public void setOriginalAspectRatio() {
        float[] frame = frameSize();
        if (frame[0] > 0 && frame[1] > 0) {
            mAspect = frame[0] / frame[1];
            fitAspect();
            commitCrop();
        }
    }

    /** Turns the picture as seen a quarter clockwise, or anticlockwise, with the frame. */
    @MainThread
    public void rotate90(boolean clockwise) {
        settle();
        RectF fraction = fractions(frameSize());
        RectF turned = clockwise
                ? new RectF(1 - fraction.bottom, fraction.left, 1 - fraction.top, fraction.right)
                : new RectF(fraction.top, 1 - fraction.right, fraction.bottom, 1 - fraction.left);
        int[] seen = PictureGeometry.turnSeen(mEdits.getRotationDegrees(),
                mEdits.isFlippedHorizontally(), mEdits.isFlippedVertically(),
                clockwise ? 90 : 270);
        if (mAspect > 0) {
            mAspect = 1 / mAspect;
        }
        step(new PictureEdits.Builder(mEdits)
                .setRotationDegrees(seen[0])
                .setFlippedHorizontally(seen[1] == 1)
                .setFlippedVertically(false)
                .setCrop(clampFraction(turned))
                .build());
        animateTurn(clockwise ? -1 : 1);
    }

    /** Mirrors the picture as seen left to right, with the frame. */
    @MainThread
    public void flipHorizontal() {
        settle();
        RectF fraction = fractions(frameSize());
        step(new PictureEdits.Builder(mEdits)
                .setFlippedHorizontally(!mEdits.isFlippedHorizontally())
                .setCrop(clampFraction(new RectF(1 - fraction.right, fraction.top,
                        1 - fraction.left, fraction.bottom)))
                .build());
    }

    /** Mirrors the picture as seen top to bottom, with the frame. */
    @MainThread
    public void flipVertical() {
        settle();
        RectF fraction = fractions(frameSize());
        step(new PictureEdits.Builder(mEdits)
                .setFlippedVertically(!mEdits.isFlippedVertically())
                .setCrop(clampFraction(new RectF(fraction.left, 1 - fraction.bottom,
                        fraction.right, 1 - fraction.top)))
                .build());
    }

    /**
     * Turns the picture beneath the frame by a small angle, clockwise, to level a horizon,
     * shrinking the frame as far as it must to stay inside the picture. A run of these, such as
     * from a slider, is one step to undo.
     */
    @MainThread
    public void setStraightenDegrees(@FloatRange(from = -45, to = 45) float degrees) {
        mEdits = new PictureEdits.Builder(mEdits).setStraightenDegrees(degrees).build();
        fitInside();
        mEdits = withCrop(mEdits);
        commit(STEP_STRAIGHTEN);
    }

    @MainThread
    public float getStraightenDegrees() {
        return mEdits.getStraightenDegrees();
    }

    /** When the grid of thirds is drawn: {@link #GRID_WHILE_DRAGGING} by default. */
    @MainThread
    public void setGridMode(@GridMode int mode) {
        mGridMode = mode;
        invalidate();
    }

    /**
     * Whether the frame snaps to the edges of a page or card, a screenshot's bars and common
     * proportions, as it does by default.
     */
    @MainThread
    public void setSnappingEnabled(boolean enabled) {
        mSnapping = enabled;
    }

    /**
     * Shows the whole picture with four corner handles, to square up a page or card photographed
     * at an angle; or, for false, the frame again, over the squared-up picture.
     */
    @MainThread
    public void setPerspectiveMode(boolean perspective) {
        if (mPerspectiveMode == perspective) {
            return;
        }
        settle();
        mPerspectiveMode = perspective;
        if (perspective) {
            float[] corners = mEdits.getPerspective();
            if (corners == null && mDocument != null) {
                // A page found and not yet squared up: the handles pull onto it from the
                // picture's corners, as a highlight pulls onto what it found.
                System.arraycopy(mDocument, 0, mCorners, 0, 8);
                pullCorners(Perspective.WHOLE);
            } else {
                System.arraycopy(corners != null ? corners : Perspective.WHOLE, 0, mCorners, 0,
                        8);
            }
        }
        refresh();
    }

    @MainThread
    public boolean isPerspectiveMode() {
        return mPerspectiveMode;
    }

    /**
     * Squares up the page or card found in the picture, as one step. The edits change at once;
     * on screen, an outline pulls onto the page, the phone ticks once if the user has touch
     * feedback on, and the page squares up into the frame. In perspective mode the corner
     * handles pull onto the page instead.
     *
     * @return whether there was one to square up
     */
    @MainThread
    public boolean fitDocument() {
        float[] document = mDocument;
        Bitmap picture = mPicture;
        if (document == null || picture == null) {
            return false;
        }
        float[] shownCorners = shownCorners();
        Matrix pictureToView = new Matrix();
        float[] frame = null;
        PictureGeometry before = geometry();
        if (!mPerspectiveMode && before != null) {
            pictureToView.set(before.uprightToOutput());
            pictureToView.postConcat(mFrameToView);
            frame = cropCornersInView();
        }
        settle();
        System.arraycopy(document, 0, mCorners, 0, 8);
        step(new PictureEdits.Builder(mEdits).setPerspective(document).setCrop(null).build());
        if (mPerspectiveMode) {
            pullCorners(shownCorners);
        } else if (frame != null) {
            PictureGeometry after = geometry();
            float[] page = Perspective.toPixels(document, picture.getWidth(),
                    picture.getHeight());
            float[] to = page.clone();
            if (after != null) {
                Matrix squared = after.uprightToOutput();
                squared.postConcat(mFrameToView);
                squared.mapPoints(to);
            }
            pictureToView.mapPoints(page);
            startMotion();
            if (mMotionScale > 0f) {
                mFit = new DocumentFit(pictureToView, frame, page, to);
                invalidate();
            }
        }
        return true;
    }

    /** Whether a page or card was found in the picture, for {@link #fitDocument()}. */
    @MainThread
    public boolean hasDocument() {
        return mDocument != null;
    }

    /** Takes the geometry back to the picture as it was: no crop, turn, flip or perspective. */
    @MainThread
    public void reset() {
        settle();
        mAspect = 0;
        System.arraycopy(Perspective.WHOLE, 0, mCorners, 0, 8);
        step(new PictureEdits.Builder(mEdits).setRotationDegrees(0)
                .setFlippedHorizontally(false).setFlippedVertically(false)
                .setStraightenDegrees(0).setPerspective(null).setCrop(null).build());
    }

    // ---------- Undo ----------

    /** Takes back the last change to the geometry. */
    @MainThread
    public void undo() {
        settle();
        if (mHistory.canUndo()) {
            mHistory.undo();
            restore();
        }
    }

    /** Puts back the last change taken back. */
    @MainThread
    public void redo() {
        settle();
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

    // ---------- Motion ----------

    /**
     * Starts the fit or the corners' pull: reads the animator duration scale, and ticks as it
     * lands on the page, or at once when nothing animates.
     */
    private void startMotion() {
        mHandler.removeCallbacks(mLanded);
        mMotionStart = SystemClock.uptimeMillis();
        // Before API 18 a hardware canvas can't clip to the outline the page squares up in.
        mMotionScale = Build.VERSION.SDK_INT >= 18 ? Motion.durationScale(getContext()) : 0f;
        if (mMotionScale <= 0f) {
            mLanded.run();
        } else {
            mHandler.postDelayed(mLanded,
                    Math.round(DocumentFit.SQUARE_START_MILLIS * mMotionScale));
        }
    }

    /** Pulls the perspective corners onto where {@link #mCorners} says, from these fractions. */
    private void pullCorners(@NonNull float[] from) {
        if (Arrays.equals(from, mCorners)) {
            return;
        }
        startMotion();
        if (mMotionScale > 0f) {
            mCornersFrom = from.clone();
            invalidate();
        }
    }

    /** Ends the fit or the corners' pull where it was heading, with no tick if it hadn't landed. */
    private void settle() {
        mHandler.removeCallbacks(mLanded);
        if (mFit != null || mCornersFrom != null) {
            mFit = null;
            mCornersFrom = null;
            invalidate();
        }
    }

    /** How far into the fit or the pull it is, in unscaled milliseconds. */
    private float motionTime() {
        return Motion.elapsed(SystemClock.uptimeMillis(), mMotionStart, mMotionScale);
    }

    /** The perspective corners as they are drawn now, as fractions of the upright picture. */
    @NonNull
    private float[] shownCorners() {
        float[] from = mCornersFrom;
        if (from == null) {
            return mCorners.clone();
        }
        float pull = DocumentFit.pull(motionTime());
        float[] shown = new float[8];
        for (int i = 0; i < 8; i++) {
            shown[i] = Motion.lerp(from[i], mCorners[i], pull);
        }
        return shown;
    }

    /** Whether a fit or a pull is still being drawn, for tests. */
    @VisibleForTesting
    boolean isSettling() {
        float t = motionTime();
        return (mFit != null && t < DocumentFit.END_MILLIS)
                || (mCornersFrom != null && t < Motion.MORPH_MILLIS);
    }

    /** The outline a fit draws now, in the view's pixels, or null with no fit; for tests. */
    @VisibleForTesting
    @Nullable
    float[] shownOutline() {
        DocumentFit fit = mFit;
        if (fit == null) {
            return null;
        }
        float[] outline = new float[8];
        fit.outline(motionTime(), outline);
        return outline;
    }

    /** The perspective handles as drawn now, in the view's pixels; for tests. */
    @VisibleForTesting
    @NonNull
    float[] shownHandles() {
        return cornersInView();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        settle();
    }

    /** The steps, for an {@link EditHistory} to keep in order with other views' steps. */
    @MainThread
    @NonNull
    History<PictureEdits> history() {
        return mHistory;
    }

    private void restore() {
        mEdits = mHistory.current();
        mLastStep = STEP_OTHER;
        showLooks();
        resetCorners();
        refresh();
        tell();
    }

    /** Whether two edits turn, flip, straighten, square up and crop the picture alike. */
    private static boolean sameGeometry(@NonNull PictureEdits a, @NonNull PictureEdits b) {
        RectF crop = a.getCrop();
        return a.getRotationDegrees() == b.getRotationDegrees()
                && a.isFlippedHorizontally() == b.isFlippedHorizontally()
                && a.isFlippedVertically() == b.isFlippedVertically()
                && Float.compare(a.getStraightenDegrees(), b.getStraightenDegrees()) == 0
                && (crop == null ? b.getCrop() == null : crop.equals(b.getCrop()))
                && Arrays.equals(a.getPerspective(), b.getPerspective());
    }

    /** One edits' filter, overlay and cleanup, with another's geometry. */
    @NonNull
    private static PictureEdits withGeometryOf(@NonNull PictureEdits looks,
            @NonNull PictureEdits geometry) {
        return new PictureEdits.Builder(looks)
                .setRotationDegrees(geometry.getRotationDegrees())
                .setFlippedHorizontally(geometry.isFlippedHorizontally())
                .setFlippedVertically(geometry.isFlippedVertically())
                .setStraightenDegrees(geometry.getStraightenDegrees())
                .setPerspective(geometry.getPerspective())
                .setCrop(geometry.getCrop())
                .build();
    }

    /** Draws the picture through the edits' filter, and their overlay through it if they say. */
    private void showLooks() {
        float[] colors = mEdits.getColorMatrix();
        if (!Arrays.equals(colors, mShownColors)) {
            mShownColors = colors == null ? null : colors.clone();
            mPicturePaint.setColorFilter(colors == null ? null
                    : new ColorMatrixColorFilter(Filters.toAndroid(colors)));
        }
        mOverlayPaint.setColorFilter(mEdits.isOverlayFiltered()
                ? mPicturePaint.getColorFilter() : null);
    }

    /** Draws the picture, and the edits' overlay over it, mapped from the upright picture. */
    private void drawPicture(@NonNull Canvas canvas, @NonNull Bitmap picture,
            @NonNull Matrix pictureToView) {
        canvas.drawBitmap(picture, pictureToView, mPicturePaint);
        Bitmap overlay = mEdits.getOverlay();
        if (overlay != null) {
            mOverlayToView.setScale(picture.getWidth() / (float) overlay.getWidth(),
                    picture.getHeight() / (float) overlay.getHeight());
            mOverlayToView.postConcat(pictureToView);
            canvas.drawBitmap(overlay, mOverlayToView, mOverlayPaint);
        }
    }

    // ---------- Geometry ----------

    /** The picture's geometry with these edits but no crop, or null with no picture. */
    @Nullable
    private PictureGeometry geometry() {
        Bitmap picture = mPicture;
        if (picture == null) {
            return null;
        }
        return new PictureGeometry(picture.getWidth(), picture.getHeight(), 0, false,
                new PictureEdits.Builder(mEdits).setCrop(null).build());
    }

    /** The turned, squared-up picture's frame size, in the picture's units, or zeros. */
    @NonNull
    private float[] frameSize() {
        PictureGeometry geometry = geometry();
        return geometry == null ? new float[] {0, 0}
                : new float[] {geometry.getFrameWidth(), geometry.getFrameHeight()};
    }

    /** Reads the crop from the edits, works out what to snap to, and lays it all out. */
    private void refresh() {
        syncCrop();
        layoutFrame();
        findSnapLines();
        invalidate();
    }

    /** Reads the crop from the edits into the frame's units. */
    private void syncCrop() {
        float[] frame = frameSize();
        RectF crop = mEdits.getCrop();
        if (crop == null) {
            mCrop.set(0, 0, frame[0], frame[1]);
        } else {
            mCrop.set(crop.left * frame[0], crop.top * frame[1], crop.right * frame[0],
                    crop.bottom * frame[1]);
        }
    }

    private void resetCorners() {
        float[] corners = mEdits.getPerspective();
        System.arraycopy(corners == null ? Perspective.WHOLE : corners, 0, mCorners, 0, 8);
    }

    @NonNull
    private RectF fractions(@NonNull float[] frame) {
        if (frame[0] <= 0 || frame[1] <= 0) {
            return new RectF(0, 0, 1, 1);
        }
        return new RectF(mCrop.left / frame[0], mCrop.top / frame[1], mCrop.right / frame[0],
                mCrop.bottom / frame[1]);
    }

    @NonNull
    private static RectF clampFraction(@NonNull RectF fraction) {
        RectF clamped = new RectF(Math.max(0, fraction.left), Math.max(0, fraction.top),
                Math.min(1, fraction.right), Math.min(1, fraction.bottom));
        if (clamped.width() <= 0 || clamped.height() <= 0) {
            return new RectF(0, 0, 1, 1);
        }
        return clamped;
    }

    /** The edits with the crop as it stands here. */
    @NonNull
    private PictureEdits withCrop(@NonNull PictureEdits edits) {
        float[] frame = frameSize();
        if (frame[0] <= 0 || frame[1] <= 0) {
            return edits;
        }
        return new PictureEdits.Builder(edits).setCrop(clampFraction(fractions(frame))).build();
    }

    /** Writes the crop into the edits as a step. */
    private void commitCrop() {
        mEdits = withCrop(mEdits);
        commit(STEP_OTHER);
    }

    /** Takes whole new edits as a step, fitting the frame inside them. */
    private void step(@NonNull PictureEdits edits) {
        mEdits = edits;
        syncCrop();
        fitInside();
        layoutFrame();
        findSnapLines();
        mEdits = withCrop(mEdits);
        commit(STEP_OTHER);
    }

    /** Makes the edits as they stand a step, amending a run of straightening, and tells. */
    private void commit(int kind) {
        if (!mEdits.equals(mHistory.current())) {
            if (kind == STEP_STRAIGHTEN && mLastStep == STEP_STRAIGHTEN) {
                mHistory.amend(mEdits);
            } else {
                mHistory.commit(mEdits);
            }
            mLastStep = kind;
        }
        invalidate();
        tell();
    }

    private void tell() {
        if (mListener != null) {
            mListener.onEditsChanged(mEdits);
        }
    }

    /** Fits the frame to the fixed proportion, about its middle, inside where it was. */
    private void fitAspect() {
        if (mAspect <= 0 || mCrop.isEmpty()) {
            return;
        }
        float width = mCrop.width();
        float height = mCrop.height();
        if (width / height > mAspect) {
            width = height * mAspect;
        } else {
            height = width / mAspect;
        }
        float cx = mCrop.centerX();
        float cy = mCrop.centerY();
        mCrop.set(cx - width / 2, cy - height / 2, cx + width / 2, cy + height / 2);
        fitInside();
    }

    /** Shrinks the frame about its middle until all of it lies inside the straightened picture. */
    private void fitInside() {
        float[] frame = frameSize();
        if (frame[0] <= 0 || frame[1] <= 0) {
            return;
        }
        float scale = PictureGeometry.insideScale(frame[0], frame[1],
                mEdits.getStraightenDegrees(), mCrop);
        if (scale < 1f) {
            float cx = mCrop.centerX();
            float cy = mCrop.centerY();
            float halfWidth = mCrop.width() / 2 * scale;
            float halfHeight = mCrop.height() / 2 * scale;
            mCrop.set(cx - halfWidth, cy - halfHeight, cx + halfWidth, cy + halfHeight);
        }
    }

    private void layoutFrame() {
        mFrameToView.reset();
        mPictureToView.reset();
        float padding = dp(PADDING_DP);
        float width = getWidth() - 2 * padding;
        float height = getHeight() - 2 * padding;
        float[] frame = frameSize();
        if (frame[0] <= 0 || frame[1] <= 0 || width <= 0 || height <= 0) {
            return;
        }
        fit(mFrameToView, frame[0], frame[1], padding, width, height);
        Bitmap picture = mPicture;
        if (picture != null) {
            fit(mPictureToView, picture.getWidth(), picture.getHeight(), padding, width, height);
        }
    }

    private static void fit(@NonNull Matrix matrix, float contentWidth, float contentHeight,
            float padding, float width, float height) {
        float scale = Math.min(width / contentWidth, height / contentHeight);
        matrix.setScale(scale, scale);
        matrix.postTranslate(padding + (width - contentWidth * scale) / 2,
                padding + (height - contentHeight * scale) / 2);
    }

    // ---------- Snapping ----------

    /**
     * Works out the lines the frame's edges snap to: a screenshot's bars and a page's level
     * edges, as the turned and squared-up picture shows them.
     */
    private void findSnapLines() {
        mSnapX.clear();
        mSnapY.clear();
        PictureGeometry geometry = geometry();
        Bitmap picture = mPicture;
        if (geometry == null || picture == null) {
            return;
        }
        Matrix toFrame = geometry.uprightToOutput();
        float width = picture.getWidth();
        float height = picture.getHeight();
        float[] bars = mBars;
        if (bars != null) {
            for (float y : bars) {
                if (y > 0f && y < 1f) {
                    addSnapLine(toFrame, 0, y * height, width, y * height);
                }
            }
        }
        float[] document = mDocument;
        if (document != null && mEdits.getPerspective() == null) {
            for (int i = 0; i < 4; i++) {
                int j = (i + 1) % 4;
                addSnapLine(toFrame, document[i * 2] * width, document[i * 2 + 1] * height,
                        document[j * 2] * width, document[j * 2 + 1] * height);
            }
        }
    }

    /** Adds a line of the upright picture to snap to, if the frame shows it level or plumb. */
    private void addSnapLine(@NonNull Matrix toFrame, float x0, float y0, float x1, float y1) {
        float[] points = {x0, y0, x1, y1};
        toFrame.mapPoints(points);
        double angle = Math.toDegrees(Math.atan2(points[3] - points[1], points[2] - points[0]));
        angle = ((angle % 180) + 180) % 180;
        if (angle < LEVEL_DEGREES || angle > 180 - LEVEL_DEGREES) {
            mSnapY.add((points[1] + points[3]) / 2);
        } else if (Math.abs(angle - 90) < LEVEL_DEGREES) {
            mSnapX.add((points[0] + points[2]) / 2);
        }
    }

    /** The line within snapping reach of a value, in the frame's units, or the value itself. */
    private float snapToLine(float value, @NonNull List<Float> lines, @NonNull Object[] snapped) {
        float reach = dp(SNAP_DP) / Math.max(1e-3f, mFrameToView.mapRadius(1f));
        float best = value;
        float bestDistance = reach;
        for (float line : lines) {
            float distance = Math.abs(line - value);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = line;
                snapped[0] = line;
            }
        }
        return best;
    }

    /** Ticks once as the frame arrives at something new to snap to. */
    private void snapped(@Nullable Object target) {
        if (target != null && !target.equals(mSnappedTo)) {
            Haptics.detent(this);
        }
        mSnappedTo = target;
    }

    /**
     * Pulls a frame dragged by a corner to the nearest common proportion within reach, moving
     * whichever dragged edge pulls least.
     *
     * @return the proportion snapped to, or null
     */
    @Nullable
    private Float snapProportion(@NonNull float[] frame) {
        boolean horizontal = (mDrag & (DRAG_LEFT | DRAG_RIGHT)) != 0;
        boolean vertical = (mDrag & (DRAG_TOP | DRAG_BOTTOM)) != 0;
        if (!horizontal || !vertical || mCrop.isEmpty()) {
            return null;
        }
        List<Float> proportions = new ArrayList<>();
        for (float p : PROPORTIONS) {
            proportions.add(p);
        }
        if (frame[0] > 0 && frame[1] > 0) {
            proportions.add(frame[0] / frame[1]);
        }
        float reach = dp(SNAP_DP) / Math.max(1e-3f, mFrameToView.mapRadius(1f));
        float bestDistance = reach;
        RectF best = null;
        Float bestProportion = null;
        for (float p : proportions) {
            RectF taller = new RectF(mCrop);
            float height = mCrop.width() / p;
            if ((mDrag & DRAG_TOP) != 0) {
                taller.top = taller.bottom - height;
            } else {
                taller.bottom = taller.top + height;
            }
            RectF wider = new RectF(mCrop);
            float width = mCrop.height() * p;
            if ((mDrag & DRAG_LEFT) != 0) {
                wider.left = wider.right - width;
            } else {
                wider.right = wider.left + width;
            }
            for (RectF candidate : new RectF[] {taller, wider}) {
                float distance = Math.abs(candidate.width() - mCrop.width())
                        + Math.abs(candidate.height() - mCrop.height());
                if (distance < bestDistance && candidate.left >= 0 && candidate.top >= 0
                        && candidate.right <= frame[0] && candidate.bottom <= frame[1]) {
                    bestDistance = distance;
                    best = candidate;
                    bestProportion = p;
                }
            }
        }
        if (best != null) {
            mCrop.set(best);
        }
        return bestProportion;
    }

    // ---------- Drawing ----------

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        layoutFrame();
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        Bitmap picture = mPicture;
        if (picture == null) {
            return;
        }
        if (mPerspectiveMode) {
            drawPerspective(canvas, picture);
            return;
        }
        DocumentFit fit = mFit;
        if (fit != null) {
            float t = motionTime();
            if (t < DocumentFit.END_MILLIS) {
                drawFit(canvas, picture, fit, t);
                ViewCompat.postInvalidateOnAnimation(this);
                return;
            }
            mFit = null;
        }
        PictureGeometry geometry = geometry();
        if (geometry == null) {
            return;
        }
        int saved = canvas.save();
        if (mTurnProgress != 0) {
            canvas.rotate(mTurnProgress * 90, getWidth() / 2f, getHeight() / 2f);
        }
        Matrix pictureToView = geometry.uprightToOutput();
        pictureToView.postConcat(mFrameToView);
        drawPicture(canvas, picture, pictureToView);
        RectF crop = new RectF(mCrop);
        mFrameToView.mapRect(crop);
        Path scrim = new Path();
        scrim.setFillType(Path.FillType.EVEN_ODD);
        scrim.addRect(-getWidth(), -getHeight(), getWidth() * 2, getHeight() * 2,
                Path.Direction.CW);
        scrim.addRect(crop, Path.Direction.CW);
        canvas.drawPath(scrim, mScrim);
        canvas.drawRect(crop, mFrame);
        if (mGridMode == GRID_ALWAYS || (mGridMode == GRID_WHILE_DRAGGING && mDrag != DRAG_NONE)) {
            for (int i = 1; i < 3; i++) {
                float x = crop.left + crop.width() * i / 3;
                float y = crop.top + crop.height() * i / 3;
                canvas.drawLine(x, crop.top, x, crop.bottom, mGrid);
                canvas.drawLine(crop.left, y, crop.right, y, mGrid);
            }
        }
        float arm = dp(16);
        drawCorner(canvas, crop.left, crop.top, arm, arm);
        drawCorner(canvas, crop.right, crop.top, -arm, arm);
        drawCorner(canvas, crop.left, crop.bottom, arm, -arm);
        drawCorner(canvas, crop.right, crop.bottom, -arm, -arm);
        canvas.restoreToCount(saved);
    }

    /**
     * Draws a page being squared up: the picture as it was, the outline pulling onto the page
     * and then into the frame, the page squared up inside it, and the rest fading under the
     * scrim.
     */
    private void drawFit(@NonNull Canvas canvas, @NonNull Bitmap picture,
            @NonNull DocumentFit fit, float t) {
        fit.outline(t, mOutline);
        float squared = DocumentFit.squared(t);
        int alpha = Math.round(255 * (1f - squared));
        if (alpha > 0) {
            mPicturePaint.setAlpha(alpha);
            mOverlayPaint.setAlpha(alpha);
            drawPicture(canvas, picture, fit.mPictureToView);
            mPicturePaint.setAlpha(255);
            mOverlayPaint.setAlpha(255);
        }
        mOutlinePath.rewind();
        mOutlinePath.moveTo(mOutline[0], mOutline[1]);
        for (int i = 2; i < 8; i += 2) {
            mOutlinePath.lineTo(mOutline[i], mOutline[i + 1]);
        }
        mOutlinePath.close();
        if (squared > 0f && fit.warp(mOutline, mWarp)) {
            int saved = canvas.save();
            canvas.clipPath(mOutlinePath);
            canvas.concat(mWarp);
            drawPicture(canvas, picture, fit.mPictureToView);
            canvas.restoreToCount(saved);
        }
        mOutlineScrim.set(mOutlinePath);
        mOutlineScrim.setFillType(Path.FillType.INVERSE_EVEN_ODD);
        canvas.drawPath(mOutlineScrim, mScrim);
        canvas.drawPath(mOutlinePath, mFrame);
    }

    /** The frame's four corners in the view's pixels, clockwise from its top left. */
    @NonNull
    private float[] cropCornersInView() {
        float[] corners = {mCrop.left, mCrop.top, mCrop.right, mCrop.top, mCrop.right,
                mCrop.bottom, mCrop.left, mCrop.bottom};
        mFrameToView.mapPoints(corners);
        return corners;
    }

    /** Draws the whole picture, the shape its four corners make, and their handles. */
    private void drawPerspective(@NonNull Canvas canvas, @NonNull Bitmap picture) {
        if (mCornersFrom != null) {
            if (motionTime() < Motion.MORPH_MILLIS) {
                ViewCompat.postInvalidateOnAnimation(this);
            } else {
                mCornersFrom = null;
            }
        }
        drawPicture(canvas, picture, mPictureToView);
        float[] corners = cornersInView();
        Path shape = new Path();
        shape.moveTo(corners[0], corners[1]);
        for (int i = 2; i < 8; i += 2) {
            shape.lineTo(corners[i], corners[i + 1]);
        }
        shape.close();
        Path scrim = new Path(shape);
        scrim.setFillType(Path.FillType.INVERSE_EVEN_ODD);
        canvas.drawPath(scrim, mScrim);
        canvas.drawPath(shape, mFrame);
        if (mGridMode != GRID_NONE) {
            drawPerspectiveGrid(canvas, corners);
        }
        for (int i = 0; i < 8; i += 2) {
            canvas.drawCircle(corners[i], corners[i + 1], dp(8), mDots);
        }
    }

    /** The lines of thirds across the shape, as they would lie on the page. */
    private void drawPerspectiveGrid(@NonNull Canvas canvas, @NonNull float[] corners) {
        for (int i = 1; i < 3; i++) {
            float t = i / 3f;
            canvas.drawLine(lerp(corners[0], corners[2], t), lerp(corners[1], corners[3], t),
                    lerp(corners[6], corners[4], t), lerp(corners[7], corners[5], t), mGrid);
            canvas.drawLine(lerp(corners[0], corners[6], t), lerp(corners[1], corners[7], t),
                    lerp(corners[2], corners[4], t), lerp(corners[3], corners[5], t), mGrid);
        }
    }

    /** The perspective corners in the view's pixels. */
    @NonNull
    private float[] cornersInView() {
        Bitmap picture = mPicture;
        float[] corners = Perspective.toPixels(shownCorners(),
                picture == null ? 0 : picture.getWidth(), picture == null ? 0 : picture.getHeight());
        mPictureToView.mapPoints(corners);
        return corners;
    }

    private void drawCorner(@NonNull Canvas canvas, float x, float y, float dx, float dy) {
        canvas.drawLine(x, y, x + dx, y, mHandles);
        canvas.drawLine(x, y, x, y + dy, mHandles);
    }

    private void animateTurn(int from) {
        if (mTurnAnimator != null) {
            mTurnAnimator.cancel();
        }
        ValueAnimator animator = ValueAnimator.ofFloat(from, 0);
        animator.setDuration(Motion.CLOSE_MILLIS);
        animator.setInterpolator(Motion::easeOut);
        animator.addUpdateListener(animation -> {
            mTurnProgress = (float) animation.getAnimatedValue();
            invalidate();
        });
        mTurnAnimator = animator;
        animator.start();
    }

    // ---------- Touch ----------

    @Override
    public boolean onTouchEvent(@NonNull MotionEvent event) {
        if (!isEnabled() || mPicture == null) {
            return false;
        }
        float x = event.getX();
        float y = event.getY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                // A new touch puts the motion away, as it does any highlight.
                settle();
                mDrag = mPerspectiveMode ? cornerAt(x, y) : dragAt(x, y);
                mLastX = x;
                mLastY = y;
                mSnappedTo = null;
                mRawCrop.set(mCrop);
                if (mDrag != DRAG_NONE) {
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    invalidate();
                }
                return mDrag != DRAG_NONE;
            case MotionEvent.ACTION_MOVE:
            case MotionEvent.ACTION_UP: {
                if (mDrag == DRAG_NONE) {
                    return true;
                }
                if (mDrag >= DRAG_CORNER) {
                    dragCorner(mDrag - DRAG_CORNER, x, y);
                } else {
                    Matrix viewToFrame = new Matrix();
                    mFrameToView.invert(viewToFrame);
                    float[] delta = {x - mLastX, y - mLastY};
                    viewToFrame.mapVectors(delta);
                    drag(delta[0], delta[1]);
                }
                mLastX = x;
                mLastY = y;
                invalidate();
                if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                    endDrag();
                }
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                endDrag();
                return true;
            default:
                return true;
        }
    }

    private void endDrag() {
        int drag = mDrag;
        mDrag = DRAG_NONE;
        mSnappedTo = null;
        if (drag >= DRAG_CORNER) {
            mEdits = new PictureEdits.Builder(mEdits).setPerspective(mCorners).setCrop(null)
                    .build();
            syncCrop();
            fitInside();
            mEdits = withCrop(mEdits);
            commit(STEP_OTHER);
        } else if (drag != DRAG_NONE) {
            commitCrop();
        }
    }

    /** What a touch at a point in the view would drag. */
    @VisibleForTesting
    int dragAt(float x, float y) {
        RectF crop = new RectF(mCrop);
        mFrameToView.mapRect(crop);
        float reach = dp(REACH_DP);
        int drag = DRAG_NONE;
        boolean withinX = x > crop.left - reach && x < crop.right + reach;
        boolean withinY = y > crop.top - reach && y < crop.bottom + reach;
        if (withinY && Math.abs(x - crop.left) < reach) {
            drag |= DRAG_LEFT;
        } else if (withinY && Math.abs(x - crop.right) < reach) {
            drag |= DRAG_RIGHT;
        }
        if (withinX && Math.abs(y - crop.top) < reach) {
            drag |= DRAG_TOP;
        } else if (withinX && Math.abs(y - crop.bottom) < reach) {
            drag |= DRAG_BOTTOM;
        }
        if (drag == DRAG_NONE && crop.contains(x, y)) {
            drag = DRAG_FRAME;
        }
        return drag;
    }

    /** Which perspective corner a touch reaches, as a drag, or none. */
    private int cornerAt(float x, float y) {
        float[] corners = cornersInView();
        float reach = dp(REACH_DP);
        int best = DRAG_NONE;
        double bestDistance = reach;
        for (int i = 0; i < 4; i++) {
            double distance = Math.hypot(x - corners[i * 2], y - corners[i * 2 + 1]);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = DRAG_CORNER + i;
            }
        }
        return best;
    }

    /** Moves a perspective corner to a point in the view, snapping to the page's corner. */
    private void dragCorner(int corner, float x, float y) {
        Bitmap picture = mPicture;
        if (picture == null) {
            return;
        }
        Matrix viewToPicture = new Matrix();
        mPictureToView.invert(viewToPicture);
        float[] point = {x, y};
        viewToPicture.mapPoints(point);
        float fx = Math.max(0, Math.min(1, point[0] / picture.getWidth()));
        float fy = Math.max(0, Math.min(1, point[1] / picture.getHeight()));
        Object target = null;
        float[] document = mDocument;
        if (mSnapping && document != null) {
            float[] documentInView = Perspective.toPixels(document, picture.getWidth(),
                    picture.getHeight());
            mPictureToView.mapPoints(documentInView);
            for (int i = 0; i < 4; i++) {
                if (Math.hypot(x - documentInView[i * 2], y - documentInView[i * 2 + 1])
                        < dp(SNAP_DP) * 2) {
                    fx = document[i * 2];
                    fy = document[i * 2 + 1];
                    target = "corner" + i;
                }
            }
        }
        float[] moved = mCorners.clone();
        moved[corner * 2] = fx;
        moved[corner * 2 + 1] = fy;
        if (Perspective.isValid(moved)) {
            System.arraycopy(moved, 0, mCorners, 0, 8);
            snapped(target);
        }
    }

    /**
     * Moves the frame, or the edges being dragged, by a distance in the frame's units. The
     * finger's own frame moves freely; the frame shown is that, snapped, so a drag can always
     * pull past something it snapped to.
     */
    @VisibleForTesting
    void drag(float dx, float dy) {
        float[] frame = frameSize();
        float smallest = dp(MIN_FRAME_DP) / Math.max(1e-3f, mFrameToView.mapRadius(1f));
        RectF before = new RectF(mCrop);
        RectF rawBefore = new RectF(mRawCrop);
        RectF raw = mRawCrop;
        if (mDrag == DRAG_FRAME) {
            raw.offset(Math.max(-raw.left, Math.min(frame[0] - raw.right, dx)),
                    Math.max(-raw.top, Math.min(frame[1] - raw.bottom, dy)));
        } else {
            if ((mDrag & DRAG_LEFT) != 0) {
                raw.left = Math.max(0, Math.min(raw.right - smallest, raw.left + dx));
            }
            if ((mDrag & DRAG_RIGHT) != 0) {
                raw.right = Math.min(frame[0], Math.max(raw.left + smallest, raw.right + dx));
            }
            if ((mDrag & DRAG_TOP) != 0) {
                raw.top = Math.max(0, Math.min(raw.bottom - smallest, raw.top + dy));
            }
            if ((mDrag & DRAG_BOTTOM) != 0) {
                raw.bottom = Math.min(frame[1], Math.max(raw.top + smallest, raw.bottom + dy));
            }
            if (mAspect > 0 && !keepAspect(raw, rawBefore, frame)) {
                raw.set(rawBefore);
            }
        }
        mCrop.set(raw);
        Object[] target = {null};
        if (mSnapping && mDrag != DRAG_FRAME && mAspect <= 0) {
            snapEdges(target, smallest, frame);
            if (target[0] == null) {
                target[0] = snapProportion(frame);
            }
        }
        if (PictureGeometry.insideScale(frame[0], frame[1], mEdits.getStraightenDegrees(),
                mCrop) < 1f) {
            // A drag never takes the frame past the straightened picture.
            mCrop.set(before);
            raw.set(rawBefore);
            return;
        }
        snapped(target[0]);
    }

    /** Pulls the dragged edges of the frame shown to lines within reach. */
    private void snapEdges(@NonNull Object[] target, float smallest, @NonNull float[] frame) {
        if ((mDrag & DRAG_LEFT) != 0) {
            mCrop.left = Math.max(0, Math.min(mCrop.right - smallest,
                    snapToLine(mCrop.left, mSnapX, target)));
        }
        if ((mDrag & DRAG_RIGHT) != 0) {
            mCrop.right = Math.min(frame[0], Math.max(mCrop.left + smallest,
                    snapToLine(mCrop.right, mSnapX, target)));
        }
        if ((mDrag & DRAG_TOP) != 0) {
            mCrop.top = Math.max(0, Math.min(mCrop.bottom - smallest,
                    snapToLine(mCrop.top, mSnapY, target)));
        }
        if ((mDrag & DRAG_BOTTOM) != 0) {
            mCrop.bottom = Math.min(frame[1], Math.max(mCrop.top + smallest,
                    snapToLine(mCrop.bottom, mSnapY, target)));
        }
    }

    /**
     * Keeps the fixed proportion while edges move, pivoting on the corner opposite.
     *
     * @return whether the frame still fits the picture
     */
    private boolean keepAspect(@NonNull RectF crop, @NonNull RectF before,
            @NonNull float[] frame) {
        float width = crop.width();
        float height = crop.height();
        boolean horizontal = (mDrag & (DRAG_LEFT | DRAG_RIGHT)) != 0;
        boolean vertical = (mDrag & (DRAG_TOP | DRAG_BOTTOM)) != 0;
        if (horizontal && (!vertical || width / height > mAspect)) {
            height = width / mAspect;
        } else {
            width = height * mAspect;
        }
        float anchorX = (mDrag & DRAG_LEFT) != 0 ? before.right
                : (mDrag & DRAG_RIGHT) != 0 ? before.left : before.centerX();
        float anchorY = (mDrag & DRAG_TOP) != 0 ? before.bottom
                : (mDrag & DRAG_BOTTOM) != 0 ? before.top : before.centerY();
        float left = (mDrag & DRAG_LEFT) != 0 ? anchorX - width
                : (mDrag & DRAG_RIGHT) != 0 ? anchorX : anchorX - width / 2;
        float top = (mDrag & DRAG_TOP) != 0 ? anchorY - height
                : (mDrag & DRAG_BOTTOM) != 0 ? anchorY : anchorY - height / 2;
        if (left < 0 || top < 0 || left + width > frame[0] || top + height > frame[1]) {
            return false;
        }
        crop.set(left, top, left + width, top + height);
        return true;
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private float dp(float value) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics());
    }

    /** Hears the geometry change. */
    public interface OnEditsChangedListener {
        /** Called on the main thread with the edits as they now stand. */
        void onEditsChanged(@NonNull PictureEdits edits);
    }
}
