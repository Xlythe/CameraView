package com.xlythe.view.camera.edit;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ContentResolver;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.util.Log;
import android.util.TypedValue;
import android.view.DragEvent;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.IntRange;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.core.view.ViewCompat;

import com.xlythe.view.camera.ui.Haptics;
import com.xlythe.view.camera.ui.LightLine;
import com.xlythe.view.camera.ui.Motion;
import com.xlythe.view.camera.ui.Palette;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Stickers and text over a picture: placed, moved, scaled, turned, flipped, reordered and
 * removed, by touch or by the app. Stickers can be animated GIF, WebP or PNG.
 *
 * <p>Items are kept in the units of the picture beneath, of a size the app sets with
 * {@link #setCanvasSize}, drawn to fit the view. A touch that lands on no item, or on a
 * transparent part of one, passes through to the views beneath, such as a
 * {@link DrawingView}.</p>
 *
 * <p>An animated PNG or GIF animates on every release. An animated WebP animates from
 * Android 9, through the platform's own decoder, and shows its first frame, still, before
 * that.</p>
 *
 * <h2>Gestures</h2>
 * <ul>
 *   <li>Drag an item to move it; pinch and twist with two fingers to scale and turn it.</li>
 *   <li>The chosen item shows handles at its corners: drag the one at the bottom right to scale
 *   and turn, tap the one at the top left to flip it, and the one at the top right to remove it.
 *   They stay at those corners whichever way the item is flipped.</li>
 *   <li>Drag an item onto the app's delete zone, set with {@link #setDeleteZone}, to remove it.
 *   </li>
 *   <li>Drop a picture from another app, or from the app's own sticker grid with
 *   {@link #startDrag}, to add it where it lands; see {@link #setDropTargetEnabled}.</li>
 * </ul>
 *
 * <h2>Over a video</h2>
 * <p>Given the moment its video is at, with {@link #setTime}, the view shows only the items shown
 * then, each where its {@link Keyframe}s put it, and the user sets keyframes:</p>
 * <ul>
 *   <li>The chosen item shows a fourth handle, a diamond at its bottom left: hollow, or filled
 *   on one of its keyframes. A tap sets a keyframe there, where the item stands, or takes away
 *   the one there.</li>
 *   <li>Once an item has keyframes, moving, scaling or turning it sets its keyframe at that
 *   moment, adding one or changing the one there; an item without any moves as a whole, so a
 *   sticker moved while a video plays is not set moving by accident.</li>
 *   <li>The chosen item's path through its keyframes is drawn as a line of light, with a spark
 *   at each keyframe.</li>
 * </ul>
 *
 * <p>The handles and outline are tinted with the theme's {@code colorControlActivated}, and the
 * path is light in the theme's colours; nothing here draws text. Setting a keyframe ticks once,
 * through the view's haptic feedback.</p>
 */
public class OverlayView extends View {
    /** The tag this logs under. */
    private static final String TAG = "OverlayView";

    /** The most items unless the app says otherwise. */
    @VisibleForTesting
    static final int DEFAULT_MAX_OVERLAYS = 24;

    /** The longest side a sticker is decoded at unless the app says otherwise. */
    @VisibleForTesting
    static final int DEFAULT_MAX_DIMENSION = 1024;

    /** The most pixels an animated sticker's frames may take together. */
    private static final long MAX_ANIMATION_PIXELS = 24_000_000L;

    /** The least alpha a sticker's pixel needs to be touched. */
    private static final int HIT_ALPHA = 16;

    /** How large a handle is drawn, and how far beyond it a touch still reaches it, in dp. */
    private static final float HANDLE_DP = 12f;
    private static final float HANDLE_REACH_DP = 24f;

    /** The share of the canvas's shorter side a new item takes. */
    private static final float NEW_ITEM_SHARE = 0.35f;

    /** The text size of a new text item, as a share of the canvas's shorter side. */
    private static final float TEXT_SHARE = 0.08f;

    /** The time {@link #mTimeUs} holds while no time is set, as over a still picture. */
    private static final long NO_TIME = -1;

    /** How keyframes the user sets ease in. */
    @VisibleForTesting
    @Keyframe.Easing
    static final int NEW_KEYFRAME_EASING = Keyframe.EASING_IN_OUT;

    /** How many points a motion path is drawn through. */
    private static final int PATH_POINTS = 96;

    /** How large the spark at a keyframe of a motion path is, and at the moment shown, in dp. */
    private static final float KEYFRAME_SPARK_DP = 6f;
    private static final float CURRENT_KEYFRAME_SPARK_DP = 9f;

    /** How opaque a motion path is: settled, beneath the item it belongs to. */
    private static final float PATH_ALPHA = 0.8f;

    /** How small the keyframe handle starts as it pops in, against its full size. */
    private static final float POP_FROM = 0.6f;

    /** What a touch is doing. */
    private static final int MODE_NONE = 0;
    private static final int MODE_MOVE = 1;
    private static final int MODE_HANDLE = 2;
    private static final int MODE_PINCH = 3;

    /** Undo and redo over the list of items. */
    private final History<List<Overlay>> mHistory =
            new History<>(Collections.<Overlay>emptyList(), History.DEFAULT_CAPACITY);
    /** What each item's picture decoded to, by item. */
    private final Map<String, OverlayContent> mContents = new HashMap<>();
    /** Decodes pictures off the main thread, one at a time, on a thread that ends when idle. */
    private final Executor mExecutor = new ThreadPoolExecutor(
            0, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>());
    /** Posts decoded pictures back. */
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    /** The canvas's size, in the picture's units, or 0 to use the view's pixels. */
    private float mCanvasWidth;
    private float mCanvasHeight;
    /** Maps the picture's units to the view and back. */
    private final Matrix mCanvasToView = new Matrix();
    private final Matrix mViewToCanvas = new Matrix();
    /** The chosen item, or null. */
    @Nullable private String mSelected;
    /** Told about changes. */
    @Nullable private OnOverlayChangedListener mListener;
    /** The app's delete zone, or null. */
    @Nullable private View mDeleteZone;
    /** The limits. */
    private int mMaxOverlays = DEFAULT_MAX_OVERLAYS;
    private int mMaxDimension = DEFAULT_MAX_DIMENSION;
    /** When the animation clock started, in uptime milliseconds. */
    private final long mClockStart = SystemClock.uptimeMillis();
    /** Whether the handles are drawn on the chosen item. */
    private boolean mHandlesShown = true;
    /**
     * The moment of the video the view shows, in microseconds from its start, or
     * {@link #NO_TIME} over a still picture.
     */
    private long mTimeUs = NO_TIME;
    /** The theme's colours, for the motion path. */
    private final Palette mPalette;
    /** Draws the chosen item's motion path. */
    private final LightLine mPathLine;
    /** The item whose motion path {@link #mPath} holds, or null. */
    @Nullable private Overlay mPathOf;
    /** The motion path's points, x then y, in the picture's units. */
    private final float[] mPath = new float[PATH_POINTS * 2];
    /** Where each keyframe of the motion path is, x then y, in the picture's units. */
    @NonNull private float[] mPathKeyframes = new float[0];
    /** When each keyframe of the motion path is, in milliseconds from its item's start. */
    @NonNull private long[] mPathKeyframeTimes = new long[0];
    /** How many keyframes {@link #mPathKeyframes} holds. */
    private int mPathKeyframeCount;
    /** A keyframe's place in the view's pixels, as it is drawn. */
    private final float[] mSpark = new float[2];
    /** When the keyframe handle began to pop in, in uptime milliseconds, or -1. */
    private long mPopStart = -1;
    /** The animator duration scale when the pop began, 0 when animations are off. */
    private float mPopScale = 1f;
    /** Whether the view is in a window, so the platform's animations play. */
    private boolean mAttached;
    /** Lets the platform's animations redraw this view and time their frames. */
    private final Drawable.Callback mDrawableCallback = new Drawable.Callback() {
        @Override
        public void invalidateDrawable(@NonNull Drawable who) {
            invalidate();
        }

        @Override
        public void scheduleDrawable(@NonNull Drawable who, @NonNull Runnable what, long when) {
            mHandler.postAtTime(what, who, when);
        }

        @Override
        public void unscheduleDrawable(@NonNull Drawable who, @NonNull Runnable what) {
            mHandler.removeCallbacks(what, who);
        }
    };

    /** The gesture in progress. */
    private int mMode = MODE_NONE;
    /** Which handle is being dragged. */
    private int mHandle = -1;
    /** The item as it was when the gesture began. */
    @Nullable private Overlay mGestureStart;
    /** Where the gesture began, in the picture's units. */
    private float mDownX;
    private float mDownY;
    /** The two-finger span and angle when the pinch began. */
    private float mPinchSpan;
    private float mPinchAngle;
    /** Whether this gesture has changed anything yet, so the first change commits. */
    private boolean mGestureCommitted;
    /**
     * The moment the gesture began at, in microseconds, or {@link #NO_TIME}: its keyframe is
     * set there however the video moves on meanwhile.
     */
    private long mGestureTimeUs = NO_TIME;
    /** Whether this gesture has added a keyframe, so it ticks once as it ends. */
    private boolean mGestureAddedKeyframe;
    /** Whether the dragged item is over the delete zone. */
    private boolean mOverDeleteZone;
    /**
     * The name of the item a long press is dragging out, or null. Dropped back on this view, it
     * moves rather than being added again.
     */
    @Nullable private String mDraggingOut;
    /** Spots taps and long presses. */
    private final GestureDetector mGestures;

    /** Draws. */
    private final Paint mBitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint mOutline = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mHandleFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlyph = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Fills the keyframe handle's diamond on a keyframe. */
    private final Paint mGlyphFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** A handle's icon, rebuilt for each. */
    private final Path mGlyphPath = new Path();

    public OverlayView(@NonNull Context context) {
        this(context, null);
    }

    public OverlayView(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        int accent = Build.VERSION.SDK_INT >= 21 ? DrawingView.themeColor(context,
                android.R.attr.colorControlActivated, 0xFF1E88E5) : 0xFF1E88E5;
        mOutline.setStyle(Paint.Style.STROKE);
        mOutline.setStrokeWidth(dp(1.5f));
        mOutline.setColor(accent);
        mHandleFill.setColor(accent);
        mGlyph.setColor(Color.WHITE);
        mGlyph.setStyle(Paint.Style.STROKE);
        mGlyph.setStrokeWidth(dp(1.75f));
        mGlyph.setStrokeCap(Paint.Cap.ROUND);
        mGlyph.setStrokeJoin(Paint.Join.ROUND);
        mGlyphFill.setColor(Color.WHITE);
        mPalette = new Palette(context);
        mPathLine = new LightLine(context, mPalette);
        mGestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public void onLongPress(@NonNull MotionEvent event) {
                onLongPressAt(event.getX(), event.getY());
            }
        });
    }

    // ---------- Items ----------

    /**
     * The size of the picture beneath, in units of the app's own, such as its pixels. Items are
     * kept in these units, drawn to fit the view. A size of 0 uses the view's own pixels.
     */
    @MainThread
    public void setCanvasSize(float width, float height) {
        mCanvasWidth = Math.max(0, width);
        mCanvasHeight = Math.max(0, height);
        layoutCanvas();
        invalidate();
    }

    /**
     * Adds a sticker, decoded off the main thread, to the top, and chooses it.
     *
     * @param mimeType the picture's MIME type, or null to tell it from its bytes
     * @param at where its middle goes, in the picture's units, or null for the middle
     * @return the item, as it is added; it takes its size once decoded
     */
    @MainThread
    @NonNull
    public Overlay addImage(@NonNull Uri uri, @Nullable String mimeType, @Nullable PointF at) {
        float side = Math.min(canvasWidth(), canvasHeight()) * NEW_ITEM_SHARE;
        Overlay overlay = Overlay.Builder.image(uri, mimeType)
                .setCenter(at == null ? canvasWidth() / 2f : at.x,
                        at == null ? canvasHeight() / 2f : at.y)
                .setSize(Math.max(1, side), Math.max(1, side))
                .build();
        add(overlay);
        load(overlay, true);
        return overlay;
    }

    /** Adds a line of text in a colour to the middle, on top, and chooses it. */
    @MainThread
    @NonNull
    public Overlay addText(@NonNull CharSequence text, int color) {
        float size = Math.min(canvasWidth(), canvasHeight()) * TEXT_SHARE;
        OverlayContent content = OverlayContent.text(text, color, size);
        Overlay overlay = Overlay.Builder.text(text)
                .setTextColor(color)
                .setCenter(canvasWidth() / 2f, canvasHeight() / 2f)
                .setSize(content.width(), content.height())
                .build();
        mContents.put(overlay.getId(), content);
        add(overlay);
        return overlay;
    }

    /** Puts an item in place of the one of the same name, such as with new text, as one step. */
    @MainThread
    public void updateOverlay(@NonNull Overlay overlay) {
        List<Overlay> items = new ArrayList<>(mHistory.current());
        int index = indexOf(items, overlay.getId());
        if (index < 0) {
            return;
        }
        Overlay old = items.get(index);
        if (overlay.getKind() == Overlay.KIND_TEXT && overlay.getText() != null) {
            float textSize = textSizeOf(old);
            OverlayContent content = OverlayContent.text(overlay.getText(),
                    overlay.getTextColor(), textSize);
            mContents.put(overlay.getId(), content);
            overlay = new Overlay.Builder(overlay).setSize(content.width(), content.height())
                    .build();
        }
        items.set(index, overlay);
        commit(items);
    }

    /** The items, bottom first, which cannot be changed. */
    @MainThread
    @NonNull
    public List<Overlay> getOverlays() {
        return mHistory.current();
    }

    /** Shows these items, bottom first, with nothing to undo, decoding their pictures. */
    @MainThread
    public void setOverlays(@NonNull List<Overlay> overlays) {
        mHistory.reset(Collections.unmodifiableList(new ArrayList<>(overlays)));
        for (Overlay overlay : overlays) {
            if (!mContents.containsKey(overlay.getId())) {
                if (overlay.getKind() == Overlay.KIND_IMAGE) {
                    load(overlay, false);
                } else if (overlay.getText() != null) {
                    mContents.put(overlay.getId(), OverlayContent.text(overlay));
                }
            }
        }
        select(null);
        changed();
    }

    /** Chooses an item, or none for null. */
    @MainThread
    public void select(@Nullable String id) {
        if (id != null && indexOf(mHistory.current(), id) < 0) {
            id = null;
        }
        if (id == null ? mSelected == null : id.equals(mSelected)) {
            return;
        }
        mSelected = id;
        if (mListener != null) {
            mListener.onSelectionChanged(id == null ? null : find(id));
        }
        invalidate();
    }

    /** The chosen item's name, or null. */
    @MainThread
    @Nullable
    public String getSelectedId() {
        return mSelected;
    }

    /** Removes an item, as a step that can be undone. */
    @MainThread
    public void remove(@NonNull String id) {
        List<Overlay> items = new ArrayList<>(mHistory.current());
        int index = indexOf(items, id);
        if (index < 0) {
            return;
        }
        items.remove(index);
        if (id.equals(mSelected)) {
            select(null);
        }
        commit(items);
    }

    /** Moves an item to a place in the order, 0 being the bottom. */
    @MainThread
    public void moveOverlay(@NonNull String id, @IntRange(from = 0) int toIndex) {
        List<Overlay> items = new ArrayList<>(mHistory.current());
        int index = indexOf(items, id);
        if (index < 0) {
            return;
        }
        int to = Math.max(0, Math.min(items.size() - 1, toIndex));
        if (to == index) {
            return;
        }
        items.add(to, items.remove(index));
        commit(items);
    }

    /** Moves an item to the top. */
    @MainThread
    public void bringToFront(@NonNull String id) {
        moveOverlay(id, mHistory.current().size() - 1);
    }

    /** Moves an item to the bottom. */
    @MainThread
    public void sendToBack(@NonNull String id) {
        moveOverlay(id, 0);
    }

    @MainThread
    public void undo() {
        if (mHistory.canUndo()) {
            mHistory.undo();
            changed();
        }
    }

    @MainThread
    public void redo() {
        if (mHistory.canRedo()) {
            mHistory.redo();
            changed();
        }
    }

    /** The steps, for an {@link EditHistory} to keep in order with other views' steps. */
    @MainThread
    @NonNull
    History<List<Overlay>> history() {
        return mHistory;
    }

    @MainThread
    public boolean canUndo() {
        return mHistory.canUndo();
    }

    @MainThread
    public boolean canRedo() {
        return mHistory.canRedo();
    }

    /** Hears items change and the choice change. */
    @MainThread
    public void setOnOverlayChangedListener(@Nullable OnOverlayChangedListener listener) {
        mListener = listener;
    }

    /**
     * The most items, how large a sticker's longest side is decoded, in pixels: 24 and 1024 by
     * default. Adding past the most is refused.
     */
    @MainThread
    public void setLimits(@IntRange(from = 1) int maxOverlays,
            @IntRange(from = 1) int maxDimension) {
        mMaxOverlays = Math.max(1, maxOverlays);
        mMaxDimension = Math.max(1, maxDimension);
    }

    /** Whether the chosen item shows its handles, as it does by default. */
    @MainThread
    public void setHandlesShown(boolean shown) {
        mHandlesShown = shown;
        invalidate();
    }

    // ---------- Time ----------

    /**
     * The moment of the video the items are over, as the app's player or timeline is at it, from
     * the video's start. The view then shows only the items shown at that moment, each where its
     * keyframes put it, and lets the user set keyframes; see the class description. A negative
     * time, such as {@link Overlay#UNSET_TIME}, goes back to a still picture, where every item
     * shows where it was placed, as it does until a time is set.
     *
     * <p>Pictures the library decodes itself, an animated PNG, or a GIF before Android 9, show
     * the frame of their animation at that moment, so a scrubbed video shows what its export
     * will. The platform's own animations play on.</p>
     */
    @MainThread
    public void setTime(long time, @NonNull TimeUnit unit) {
        long timeUs = time < 0 ? NO_TIME : unit.toMicros(time);
        if (timeUs == mTimeUs) {
            return;
        }
        mTimeUs = timeUs;
        invalidate();
    }

    /** Whether a time is set, so the view shows a moment of a video. */
    private boolean isTimed() {
        return mTimeUs != NO_TIME;
    }

    /** Whether an item shows at the moment the view shows. */
    private boolean isShownNow(@NonNull Overlay overlay) {
        return !isTimed() || overlay.isShownAtMicros(mTimeUs);
    }

    /** An item as it stands at a moment, in microseconds, or as placed with no time. */
    @NonNull
    private static Overlay poseAt(@NonNull Overlay overlay, long timeUs) {
        return timeUs == NO_TIME ? overlay : overlay.atMicros(timeUs);
    }

    /** Where an item's own animation is at the moment shown, from its start, in milliseconds. */
    private long clockOf(@NonNull Overlay overlay, long uptime) {
        return isTimed() ? (mTimeUs - overlay.getStartMillis() * 1000) / 1000 : uptime;
    }

    /**
     * The keyframe time a moment is for an item: in whole milliseconds from when it starts
     * showing, rounded to the nearest.
     */
    private static long keyframeTimeOf(@NonNull Overlay overlay, long timeUs) {
        long sinceStartUs = timeUs - overlay.getStartMillis() * 1000;
        return Math.max(0, (sinceStartUs + 500) / 1000);
    }

    /** Where in an item's keyframes one at a time is, or -1. */
    private static int indexOfKeyframe(@NonNull List<Keyframe> keyframes, long timeMillis) {
        for (int i = 0; i < keyframes.size(); i++) {
            if (keyframes.get(i).getTimeMillis() == timeMillis) {
                return i;
            }
        }
        return -1;
    }

    /** Whether one of an item's keyframes is at the moment shown. */
    @VisibleForTesting
    @MainThread
    boolean isOnKeyframe(@NonNull Overlay overlay) {
        return isTimed()
                && indexOfKeyframe(overlay.getKeyframes(), keyframeTimeOf(overlay, mTimeUs)) >= 0;
    }

    /**
     * An item standing as a pose shows it at a moment: its keyframe there set to the pose, added
     * if there is none, for an item with keyframes; or moved as a whole, for one without, or
     * with no time.
     */
    @NonNull
    private Overlay posed(@NonNull Overlay item, @NonNull Overlay pose, long timeUs) {
        if (timeUs == NO_TIME || item.getKeyframes().isEmpty()) {
            // The pose is the item itself, changed, keyframes and all.
            return pose;
        }
        long at = keyframeTimeOf(item, timeUs);
        List<Keyframe> keyframes = new ArrayList<>(item.getKeyframes());
        int index = indexOfKeyframe(keyframes, at);
        Keyframe keyframe = keyframeOf(index >= 0 ? new Keyframe.Builder(keyframes.get(index))
                : new Keyframe.Builder(at).setEasing(NEW_KEYFRAME_EASING), item, pose, timeUs);
        if (index >= 0) {
            keyframes.set(index, keyframe);
        } else {
            keyframes.add(keyframe);
            mGestureAddedKeyframe = true;
        }
        return new Overlay.Builder(item).setKeyframes(keyframes).build();
    }

    /**
     * A keyframe setting every value a pose has. Its turn is the pose's, unwrapped to be the
     * nearest to where the item is turned at that moment, so a small twist past upright stays
     * small rather than spinning the item round the other way.
     */
    @NonNull
    private static Keyframe keyframeOf(@NonNull Keyframe.Builder builder, @NonNull Overlay item,
            @NonNull Overlay pose, long timeUs) {
        float turned = Keyframe.valueAt(item.getKeyframes(), Keyframe.ROTATION,
                timeUs - item.getStartMillis() * 1000, item.getRotationDegrees());
        float difference = (pose.getRotationDegrees() - turned) % 360f;
        if (difference > 180f) {
            difference -= 360f;
        } else if (difference < -180f) {
            difference += 360f;
        }
        return builder.setCenter(pose.getCenterX(), pose.getCenterY())
                .setScale(pose.getScale())
                .setRotationDegrees(turned + difference)
                .setOpacity(pose.getOpacity())
                .build();
    }

    /**
     * Sets a keyframe on an item at the moment shown, where it stands, or takes away the one
     * there, as a step. Taking away its last leaves the item where it showed.
     */
    @VisibleForTesting
    @MainThread
    void toggleKeyframe(@NonNull String id) {
        Overlay item = find(id);
        if (item == null || !isTimed() || !item.isShownAtMicros(mTimeUs)) {
            return;
        }
        long at = keyframeTimeOf(item, mTimeUs);
        Overlay pose = item.atMicros(mTimeUs);
        List<Keyframe> keyframes = new ArrayList<>(item.getKeyframes());
        int index = indexOfKeyframe(keyframes, at);
        Overlay.Builder next = new Overlay.Builder(item);
        if (index >= 0) {
            keyframes.remove(index);
            if (keyframes.isEmpty()) {
                next.setCenter(pose.getCenterX(), pose.getCenterY())
                        .setScale(pose.getScale())
                        .setRotationDegrees(pose.getRotationDegrees())
                        .setOpacity(pose.getOpacity());
            }
        } else {
            keyframes.add(keyframeOf(new Keyframe.Builder(at).setEasing(NEW_KEYFRAME_EASING),
                    item, pose, mTimeUs));
        }
        List<Overlay> items = new ArrayList<>(mHistory.current());
        items.set(indexOf(items, id), next.setKeyframes(keyframes).build());
        commit(items);
        if (index < 0) {
            keyframeSet();
        }
    }

    /** Marks a keyframe newly set: the handle pops, and the view ticks once. */
    private void keyframeSet() {
        mPopStart = SystemClock.uptimeMillis();
        mPopScale = Motion.durationScale(getContext());
        Haptics.found(this);
        invalidate();
    }

    // ---------- Drag and drop ----------

    /**
     * An app view that removes an item dragged onto it. It is set activated while an item is
     * over it, so its own background can show that, and is drawn by the app, never here.
     */
    @MainThread
    public void setDeleteZone(@Nullable View zone) {
        mDeleteZone = zone;
    }

    /**
     * Whether a picture dropped on the view, from another app or from {@link #startDrag}, is
     * added where it lands. Off by default.
     */
    @MainThread
    public void setDropTargetEnabled(boolean enabled) {
        setOnDragListener(enabled ? new DropListener() : null);
    }

    /**
     * Starts dragging a picture from a view, such as a cell of a sticker grid, so it can be
     * dropped on an overlay view. A content URI can be dropped in another app too, which may
     * read it; any other, such as a file's, only within this app.
     *
     * @return whether the drag started
     */
    @MainThread
    @SuppressWarnings("deprecation")
    public static boolean startDrag(@NonNull View source, @NonNull Uri uri,
            @NonNull String mimeType) {
        ClipData clip = new ClipData(new ClipDescription("", new String[] {mimeType}),
                new ClipData.Item(uri));
        View.DragShadowBuilder shadow = new View.DragShadowBuilder(source);
        if (Build.VERSION.SDK_INT >= 24) {
            // Only a content URI can be granted to another app; the platform refuses to let a
            // file URI leave the app at all.
            int flags = ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())
                    ? View.DRAG_FLAG_GLOBAL | View.DRAG_FLAG_GLOBAL_URI_READ
                            | View.DRAG_FLAG_GLOBAL_PERSISTABLE_URI_PERMISSION
                    : 0;
            return source.startDragAndDrop(clip, shadow, uri, flags);
        }
        return source.startDrag(clip, shadow, uri, 0);
    }

    /** Takes a dropped picture. */
    private final class DropListener implements OnDragListener {
        @Override
        public boolean onDrag(@NonNull View view, @NonNull DragEvent event) {
            switch (event.getAction()) {
                case DragEvent.ACTION_DRAG_STARTED: {
                    ClipDescription description = event.getClipDescription();
                    return event.getLocalState() instanceof Uri || (description != null
                            && (description.hasMimeType("image/*")
                            || description.hasMimeType(ClipDescription.MIMETYPE_TEXT_URILIST)));
                }
                case DragEvent.ACTION_DROP:
                    return onDrop(event);
                case DragEvent.ACTION_DRAG_ENDED:
                    mDraggingOut = null;
                    return true;
                default:
                    return true;
            }
        }
    }

    private boolean onDrop(@NonNull DragEvent event) {
        String dragged = mDraggingOut;
        mDraggingOut = null;
        if (dragged != null && find(dragged) != null) {
            // An item dragged out by a long press and dropped back here moves, as one step.
            float[] point = {event.getX(), event.getY()};
            mViewToCanvas.mapPoints(point);
            List<Overlay> items = new ArrayList<>(mHistory.current());
            int index = indexOf(items, dragged);
            Overlay item = items.get(index);
            Overlay pose = poseAt(item, mTimeUs);
            items.set(index, posed(item, new Overlay.Builder(pose)
                    .setCenter(point[0], point[1]).build(), mTimeUs));
            commit(items);
            select(dragged);
            return true;
        }
        Uri uri = event.getLocalState() instanceof Uri ? (Uri) event.getLocalState() : null;
        String mime = null;
        ClipData clip = event.getClipData();
        if (uri == null && clip != null && clip.getItemCount() > 0) {
            uri = clip.getItemAt(0).getUri();
            ClipDescription description = clip.getDescription();
            mime = description != null && description.getMimeTypeCount() > 0
                    ? description.getMimeType(0) : null;
        }
        if (uri == null) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 24 && !(event.getLocalState() instanceof Uri)) {
            Activity activity = activityOf(getContext());
            if (activity != null) {
                // Held until the activity ends, which is as long as the item can need it.
                activity.requestDragAndDropPermissions(event);
            }
        }
        float[] point = {event.getX(), event.getY()};
        mViewToCanvas.mapPoints(point);
        addImage(uri, mime != null && mime.startsWith("image/") ? mime : null,
                new PointF(point[0], point[1]));
        return true;
    }

    @Nullable
    private static Activity activityOf(@NonNull Context context) {
        Context current = context;
        while (current instanceof ContextWrapper) {
            if (current instanceof Activity) {
                return (Activity) current;
            }
            current = ((ContextWrapper) current).getBaseContext();
        }
        return null;
    }

    // ---------- Export ----------

    /**
     * The items as a transparent picture of a size, stretched to fill it, at a moment: such as
     * the size of the picture they are over, to pass to {@link PictureEdits.Builder#setOverlay}.
     * Items not shown at that moment, by their start and end times, and items still decoding
     * are left out; each animation plays from when its item starts showing.
     */
    @MainThread
    @NonNull
    public Bitmap toBitmap(int width, int height, long timeMillis) {
        return toBitmap(width, height, timeMillis, null);
    }

    /**
     * The items over a drawing, as one transparent picture of a size, stretched to fill it, at a
     * moment: what goes over the picture beneath, to pass to
     * {@link PictureEdits.Builder#setOverlay}. The drawing, such as a {@link DrawingView}'s,
     * fills the picture whatever its own size; items are left out as {@link #toBitmap(int, int,
     * long)} says.
     */
    @MainThread
    @NonNull
    public Bitmap toBitmap(int width, int height, long timeMillis, @Nullable Drawing beneath) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        if (beneath != null && !beneath.isEmpty()) {
            int saved = canvas.save();
            if (beneath.getWidth() > 0 && beneath.getHeight() > 0) {
                canvas.scale(width / beneath.getWidth(), height / beneath.getHeight());
            }
            beneath.draw(canvas);
            canvas.restoreToCount(saved);
        }
        canvas.scale(width / canvasWidth(), height / canvasHeight());
        drawItems(canvas, timeMillis, false);
        return bitmap;
    }

    /** Whether every item's picture has been decoded. */
    @MainThread
    boolean isDecoded() {
        for (Overlay overlay : mHistory.current()) {
            if (!mContents.containsKey(overlay.getId())) {
                return false;
            }
        }
        return true;
    }

    /** Whether any item animates, such as to save the edit as an animation. */
    @MainThread
    public boolean isAnimated() {
        for (Overlay overlay : mHistory.current()) {
            OverlayContent content = mContents.get(overlay.getId());
            if (content != null && content.isAnimated()) {
                return true;
            }
        }
        return false;
    }

    // ---------- Drawing ----------

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mAttached = true;
        mPathLine.attach(this);
        for (OverlayContent content : mContents.values()) {
            content.setCallback(mDrawableCallback);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        mAttached = false;
        for (OverlayContent content : mContents.values()) {
            content.setCallback(null);
        }
        super.onDetachedFromWindow();
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        layoutCanvas();
    }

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
        mPathLine.beginFrame();
        long now = SystemClock.uptimeMillis() - mClockStart;
        int saved = canvas.save();
        canvas.concat(mCanvasToView);
        drawItems(canvas, now, true);
        canvas.restoreToCount(saved);
        Overlay selected = mSelected == null ? null : find(mSelected);
        if (selected != null && mHandlesShown && isShownNow(selected)) {
            if (isTimed()) {
                drawMotionPath(canvas, selected);
            }
            drawSelection(canvas, selected);
        }
        if (popping() && isShown()) {
            ViewCompat.postInvalidateOnAnimation(this);
        }
        // With a time set, the library's own animations follow it rather than the clock.
        long wait = isTimed() ? -1 : untilNextFrame(now);
        if (wait >= 0 && isShown()) {
            postInvalidateDelayed(wait);
        }
    }

    /** How long until any item's animation shows its next frame, or -1 if none will. */
    private long untilNextFrame(long timeMillis) {
        long soonest = -1;
        for (Overlay overlay : mHistory.current()) {
            OverlayContent content = mContents.get(overlay.getId());
            long wait = content == null ? -1 : content.untilNextFrame(timeMillis);
            if (wait >= 0 && (soonest < 0 || wait < soonest)) {
                soonest = wait;
            }
        }
        return soonest;
    }

    /**
     * Draws every item that has decoded, in order, at a moment. On screen every item shows on
     * one clock, where it was placed, or, with a time set, only the items shown at that moment,
     * each where its keyframes put it; in a picture of a moment of a video, only the items shown
     * then, each animated from when it starts showing and moved by its keyframes.
     */
    private void drawItems(@NonNull Canvas canvas, long timeMillis, boolean screen) {
        for (Overlay overlay : mHistory.current()) {
            OverlayContent content = mContents.get(overlay.getId());
            if (content == null || (screen ? !isShownNow(overlay)
                    : !overlay.isShownAt(timeMillis))) {
                continue;
            }
            Overlay pose = screen ? poseAt(overlay, mTimeUs) : overlay.at(timeMillis);
            int saved = canvas.save();
            canvas.concat(pose.matrix());
            float alpha = 255 * pose.getOpacity();
            if (screen && mOverDeleteZone && overlay.getId().equals(mSelected)) {
                alpha /= 2;
            }
            mBitmapPaint.setAlpha(Math.round(alpha));
            content.draw(canvas, pose, screen ? clockOf(overlay, timeMillis)
                    : timeMillis - overlay.getStartMillis(), mBitmapPaint);
            mBitmapPaint.setAlpha(255);
            canvas.restoreToCount(saved);
        }
    }

    /**
     * Draws the chosen item's path through its keyframes, in the view's pixels: a settled line
     * of light, with a spark at each keyframe, the brightest at the one at the moment shown.
     */
    private void drawMotionPath(@NonNull Canvas canvas, @NonNull Overlay overlay) {
        if (overlay != mPathOf) {
            tracePath(overlay);
        }
        if (mPathKeyframeCount < 2) {
            return;
        }
        float[] points = mPathLine.points();
        mCanvasToView.mapPoints(points, 0, mPath, 0, PATH_POINTS);
        float[] widths = mPathLine.widths();
        float[] alphas = mPathLine.alphas();
        float[] heats = mPathLine.heats();
        float[] phases = mPathLine.phases();
        float density = mPathLine.density();
        float along = 0;
        for (int i = 0; i < PATH_POINTS; i++) {
            if (i > 0) {
                along += (float) Math.hypot(points[i * 2] - points[i * 2 - 2],
                        points[i * 2 + 1] - points[i * 2 - 1]);
            }
            widths[i] = 1f;
            alphas[i] = PATH_ALPHA;
            heats[i] = 0f;
            // Settled, so its colours lie still along it, one cycle to the usual length.
            phases[i] = along / (LightLine.COLOR_CYCLE_DP * density);
        }
        mPathLine.draw(canvas, PATH_POINTS, false, 1f, LightLine.EDGE_DP * density,
                LightLine.EDGE_GLOW_DP * density, LightLine.EDGE_GLOW_ALPHA);
        long now = keyframeTimeOf(overlay, mTimeUs);
        for (int i = 0; i < mPathKeyframeCount; i++) {
            mCanvasToView.mapPoints(mSpark, 0, mPathKeyframes, i * 2, 1);
            boolean current = mPathKeyframeTimes[i] == now;
            mPathLine.drawSpark(canvas, mSpark[0], mSpark[1],
                    dp(current ? CURRENT_KEYFRAME_SPARK_DP : KEYFRAME_SPARK_DP), 1f);
        }
    }

    /**
     * Works out an item's motion path, from its first keyframe that places it to its last, in
     * the picture's units, once for each change of the item rather than every frame.
     */
    private void tracePath(@NonNull Overlay overlay) {
        mPathOf = overlay;
        mPathKeyframeCount = 0;
        List<Keyframe> keyframes = overlay.getKeyframes();
        if (mPathKeyframes.length < keyframes.size() * 2) {
            mPathKeyframes = new float[keyframes.size() * 2];
            mPathKeyframeTimes = new long[keyframes.size()];
        }
        long first = -1;
        long last = -1;
        long startUs = overlay.getStartMillis() * 1000;
        for (Keyframe keyframe : keyframes) {
            if (Float.isNaN(keyframe.getCenterX())) {
                continue;
            }
            if (first < 0) {
                first = keyframe.getTimeMillis();
            }
            last = keyframe.getTimeMillis();
            // Where the item is then, which a keyframe setting only its middle still says.
            Overlay pose = overlay.atMicros(startUs + keyframe.getTimeMillis() * 1000);
            mPathKeyframes[mPathKeyframeCount * 2] = pose.getCenterX();
            mPathKeyframes[mPathKeyframeCount * 2 + 1] = pose.getCenterY();
            mPathKeyframeTimes[mPathKeyframeCount] = keyframe.getTimeMillis();
            mPathKeyframeCount++;
        }
        if (mPathKeyframeCount < 2) {
            return;
        }
        for (int i = 0; i < PATH_POINTS; i++) {
            long timeUs = startUs + Math.round((first + (last - first) * i
                    / (double) (PATH_POINTS - 1)) * 1000);
            Overlay pose = overlay.atMicros(timeUs);
            mPath[i * 2] = pose.getCenterX();
            mPath[i * 2 + 1] = pose.getCenterY();
        }
    }

    /** Draws the chosen item's outline and handles, in the view's pixels, at the moment shown. */
    private void drawSelection(@NonNull Canvas canvas, @NonNull Overlay overlay) {
        float[] corners = corners(poseAt(overlay, mTimeUs));
        Path outline = mGlyphPath;
        outline.rewind();
        outline.moveTo(corners[0], corners[1]);
        for (int i = 2; i < 8; i += 2) {
            outline.lineTo(corners[i], corners[i + 1]);
        }
        outline.close();
        canvas.drawPath(outline, mOutline);
        float radius = dp(HANDLE_DP);
        for (int handle = 0; handle < handleCount(); handle++) {
            float x = corners[handleCorner(handle) * 2];
            float y = corners[handleCorner(handle) * 2 + 1];
            float size = handle == HANDLE_KEYFRAME ? radius * pop() : radius;
            canvas.drawCircle(x, y, size, mHandleFill);
            if (handle == HANDLE_KEYFRAME) {
                drawKeyframeGlyph(canvas, x, y, size * 0.55f, isOnKeyframe(overlay));
            } else {
                drawGlyph(canvas, handle, x, y, size * 0.55f);
            }
        }
    }

    /**
     * The handles: flip at the top left, remove at the top right, scale and turn at the bottom
     * right, and, with a time set, keyframe at the bottom left.
     */
    private static final int HANDLE_FLIP = 0;
    private static final int HANDLE_REMOVE = 1;
    private static final int HANDLE_TRANSFORM = 2;
    private static final int HANDLE_KEYFRAME = 3;

    /** How many handles the chosen item shows: the keyframe handle only with a time set. */
    private int handleCount() {
        return isTimed() ? 4 : 3;
    }

    /**
     * Which corner, as seen, a handle sits at: 0 top left, 1 top right, 2 bottom right, 3 bottom
     * left.
     */
    private static int handleCorner(int handle) {
        return handle == HANDLE_FLIP ? 0 : handle == HANDLE_REMOVE ? 1
                : handle == HANDLE_TRANSFORM ? 2 : 3;
    }

    /** How large the keyframe handle is as it pops in, against its full size. */
    private float pop() {
        if (mPopStart < 0) {
            return 1f;
        }
        float t = Motion.elapsed(SystemClock.uptimeMillis(), mPopStart, mPopScale)
                / Motion.CLOSE_MILLIS;
        if (t >= 1f) {
            mPopStart = -1;
            return 1f;
        }
        return Motion.lerp(POP_FROM, 1f, Motion.easeOutBack(t));
    }

    /** Whether the keyframe handle is still popping in. */
    private boolean popping() {
        return mPopStart >= 0;
    }

    /** Draws the keyframe handle's icon: a diamond, filled on a keyframe. */
    private void drawKeyframeGlyph(@NonNull Canvas canvas, float x, float y, float size,
            boolean filled) {
        Path path = mGlyphPath;
        path.rewind();
        path.moveTo(x, y - size);
        path.lineTo(x + size * 0.8f, y);
        path.lineTo(x, y + size);
        path.lineTo(x - size * 0.8f, y);
        path.close();
        if (filled) {
            canvas.drawPath(path, mGlyphFill);
        }
        canvas.drawPath(path, mGlyph);
    }

    /** Draws a handle's icon: two facing arrowheads, a cross, or a corner arrow. */
    private void drawGlyph(@NonNull Canvas canvas, int handle, float x, float y, float size) {
        Path path = mGlyphPath;
        path.rewind();
        if (handle == HANDLE_FLIP) {
            path.moveTo(x - size * 0.15f, y - size);
            path.lineTo(x - size, y);
            path.lineTo(x - size * 0.15f, y + size);
            path.close();
            path.moveTo(x + size * 0.15f, y - size);
            path.lineTo(x + size, y);
            path.lineTo(x + size * 0.15f, y + size);
            path.close();
        } else if (handle == HANDLE_REMOVE) {
            path.moveTo(x - size * 0.7f, y - size * 0.7f);
            path.lineTo(x + size * 0.7f, y + size * 0.7f);
            path.moveTo(x + size * 0.7f, y - size * 0.7f);
            path.lineTo(x - size * 0.7f, y + size * 0.7f);
        } else {
            path.moveTo(x - size * 0.7f, y - size * 0.7f);
            path.lineTo(x + size * 0.7f, y + size * 0.7f);
            path.moveTo(x + size * 0.7f, y);
            path.lineTo(x + size * 0.7f, y + size * 0.7f);
            path.lineTo(x, y + size * 0.7f);
        }
        canvas.drawPath(path, mGlyph);
    }

    /**
     * An item's corners in the view's pixels, as seen: top left, top right, bottom right,
     * bottom left, whichever way it is flipped, so the handles stay where a user expects them.
     */
    @NonNull
    private float[] corners(@NonNull Overlay overlay) {
        Overlay unflipped = new Overlay.Builder(overlay).setFlippedHorizontally(false)
                .setFlippedVertically(false).build();
        float[] corners = {0, 0, overlay.getWidth(), 0, overlay.getWidth(), overlay.getHeight(),
                0, overlay.getHeight()};
        Matrix matrix = unflipped.matrix();
        matrix.postConcat(mCanvasToView);
        matrix.mapPoints(corners);
        return corners;
    }

    // ---------- Touch ----------

    @Override
    public boolean onTouchEvent(@NonNull MotionEvent event) {
        if (!isEnabled()) {
            return false;
        }
        mGestures.onTouchEvent(event);
        float x = event.getX();
        float y = event.getY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                // A drag out that never reported its end is over by the next touch.
                mDraggingOut = null;
                // The gesture keeps to the moment it began at, however the video moves on.
                mGestureTimeUs = mTimeUs;
                mGestureAddedKeyframe = false;
                Overlay selected = mSelected == null ? null : find(mSelected);
                if (selected != null && !isShownNow(selected)) {
                    selected = null;
                }
                int handle = selected == null || !mHandlesShown ? -1 : handleAt(selected, x, y);
                if (handle >= 0) {
                    mMode = MODE_HANDLE;
                    mHandle = handle;
                    mGestureStart = poseAt(selected, mGestureTimeUs);
                } else {
                    Overlay hit = itemAt(x, y);
                    if (hit == null) {
                        select(null);
                        mMode = MODE_NONE;
                        return false;
                    }
                    select(hit.getId());
                    mMode = MODE_MOVE;
                    mGestureStart = poseAt(hit, mGestureTimeUs);
                }
                float[] point = toCanvas(x, y);
                mDownX = point[0];
                mDownY = point[1];
                mGestureCommitted = false;
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_DOWN: {
                Overlay selected = mSelected == null ? null : find(mSelected);
                if (selected != null && event.getPointerCount() == 2
                        && (mGestureTimeUs == NO_TIME
                                || selected.isShownAtMicros(mGestureTimeUs))) {
                    mMode = MODE_PINCH;
                    mGestureStart = poseAt(selected, mGestureTimeUs);
                    mPinchSpan = span(event);
                    mPinchAngle = angle(event);
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                Overlay start = mGestureStart;
                if (start == null) {
                    return mMode != MODE_NONE;
                }
                if (mMode == MODE_MOVE
                        || (mMode == MODE_HANDLE && mHandle == HANDLE_TRANSFORM)) {
                    dragTo(start, event);
                } else if (mMode == MODE_PINCH && event.getPointerCount() >= 2) {
                    float scale = mPinchSpan > 0 ? span(event) / mPinchSpan : 1f;
                    float turn = angle(event) - mPinchAngle;
                    applyPose(new Overlay.Builder(start)
                            .setScale(clampScale(start, start.getScale() * scale))
                            .setRotationDegrees(start.getRotationDegrees() + turn).build());
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP: {
                if (mMode == MODE_PINCH) {
                    // The finger left carries on moving the item from where it is now.
                    int remaining = event.getActionIndex() == 0 ? 1 : 0;
                    float[] point = toCanvas(event.getX(remaining), event.getY(remaining));
                    mDownX = point[0];
                    mDownY = point[1];
                    Overlay selected = mSelected == null ? null : find(mSelected);
                    mGestureStart = selected == null ? null : poseAt(selected, mGestureTimeUs);
                    mMode = MODE_MOVE;
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (event.getActionMasked() == MotionEvent.ACTION_UP && mGestureStart != null
                        && (mMode == MODE_MOVE
                                || (mMode == MODE_HANDLE && mHandle == HANDLE_TRANSFORM))) {
                    // A finger can lift somewhere its last move did not reach.
                    float[] point = toCanvas(x, y);
                    if (mGestureCommitted || point[0] != mDownX || point[1] != mDownY) {
                        dragTo(mGestureStart, event);
                    }
                }
                if (mMode == MODE_HANDLE && event.getActionMasked() == MotionEvent.ACTION_UP
                        && mGestureStart != null && !mGestureCommitted) {
                    Overlay item = find(mGestureStart.getId());
                    if (item == null) {
                        // Taken away meanwhile, such as by the app.
                        mHandle = -1;
                    } else if (mHandle == HANDLE_FLIP) {
                        // A flip is the whole item's, wherever it moves.
                        apply(new Overlay.Builder(item).setFlippedHorizontally(
                                !item.isFlippedHorizontally()).build());
                    } else if (mHandle == HANDLE_REMOVE) {
                        remove(item.getId());
                    } else if (mHandle == HANDLE_KEYFRAME) {
                        toggleKeyframe(item.getId());
                    }
                }
                if (mOverDeleteZone && mSelected != null
                        && event.getActionMasked() == MotionEvent.ACTION_UP) {
                    // Part of the drag's step, so one undo puts it back where it was.
                    List<Overlay> items = new ArrayList<>(mHistory.current());
                    int index = indexOf(items, mSelected);
                    select(null);
                    if (index >= 0) {
                        items.remove(index);
                        apply(Collections.unmodifiableList(items));
                    }
                }
                setDeleteZoneActive(false);
                if (mGestureCommitted && mListener != null) {
                    mListener.onOverlaysChanged(mHistory.current());
                }
                if (mGestureAddedKeyframe && mGestureCommitted
                        && event.getActionMasked() == MotionEvent.ACTION_UP) {
                    keyframeSet();
                }
                mMode = MODE_NONE;
                mGestureStart = null;
                mHandle = -1;
                mGestureAddedKeyframe = false;
                return true;
            }
            default:
                return mMode != MODE_NONE;
        }
    }

    /** Moves the item, or scales and turns it by its handle, to where a finger is now. */
    private void dragTo(@NonNull Overlay start, @NonNull MotionEvent event) {
        float[] point = toCanvas(event.getX(), event.getY());
        if (mMode == MODE_MOVE) {
            applyPose(new Overlay.Builder(start).setCenter(
                    start.getCenterX() + point[0] - mDownX,
                    start.getCenterY() + point[1] - mDownY).build());
            updateDeleteZone(event);
        } else {
            applyPose(transformedByHandle(start, point[0], point[1]));
        }
    }

    /**
     * Makes a gesture's change to where an item stands at the gesture's moment: its keyframe
     * there, for an item with keyframes over a video, or the whole item otherwise.
     */
    private void applyPose(@NonNull Overlay pose) {
        Overlay item = find(pose.getId());
        if (item != null) {
            apply(posed(item, pose, mGestureTimeUs));
        }
    }

    /** The item a scale-and-turn handle drag makes: scaled and turned about its middle. */
    @NonNull
    private Overlay transformedByHandle(@NonNull Overlay start, float x, float y) {
        float startDx = mDownX - start.getCenterX();
        float startDy = mDownY - start.getCenterY();
        float dx = x - start.getCenterX();
        float dy = y - start.getCenterY();
        float startLength = (float) Math.hypot(startDx, startDy);
        float length = (float) Math.hypot(dx, dy);
        float scale = startLength > 0 ? start.getScale() * length / startLength
                : start.getScale();
        float turn = (float) Math.toDegrees(Math.atan2(dy, dx) - Math.atan2(startDy, startDx));
        return new Overlay.Builder(start).setScale(clampScale(start, scale))
                .setRotationDegrees(start.getRotationDegrees() + turn).build();
    }

    /** Keeps an item from vanishing or swallowing the picture. */
    private float clampScale(@NonNull Overlay overlay, float scale) {
        float side = Math.max(overlay.getWidth(), overlay.getHeight());
        float smallest = dp(16) / Math.max(1e-3f, mCanvasToView.mapRadius(1f)) / side;
        float largest = 4f * Math.max(canvasWidth(), canvasHeight()) / side;
        return Math.max(smallest, Math.min(largest, scale));
    }

    /** Makes a gesture's change: the first commits, the rest amend, so the gesture is one step. */
    private void apply(@NonNull Overlay overlay) {
        List<Overlay> items = new ArrayList<>(mHistory.current());
        int index = indexOf(items, overlay.getId());
        if (index < 0) {
            return;
        }
        items.set(index, overlay);
        apply(Collections.unmodifiableList(items));
    }

    /** Makes a gesture's change to the items, as one step with the rest of the gesture. */
    private void apply(@NonNull List<Overlay> next) {
        if (mGestureCommitted) {
            mHistory.amend(next);
        } else {
            mHistory.commit(next);
            mGestureCommitted = true;
        }
        invalidate();
    }

    /** A long press on a sticker drags it out, to another app or another view. */
    private void onLongPressAt(float x, float y) {
        Overlay hit = itemAt(x, y);
        if (hit == null || hit.getUri() == null || mMode == MODE_PINCH || mGestureCommitted) {
            return;
        }
        String mime = hit.getMimeType() == null ? "image/*" : hit.getMimeType();
        if (startDrag(this, hit.getUri(), mime)) {
            mDraggingOut = hit.getId();
        }
    }

    /** Which handle of an item, where it stands at the moment shown, a touch reaches, or -1. */
    private int handleAt(@NonNull Overlay overlay, float x, float y) {
        float[] corners = corners(poseAt(overlay, mTimeUs));
        float reach = dp(HANDLE_REACH_DP);
        for (int handle = 0; handle < handleCount(); handle++) {
            float hx = corners[handleCorner(handle) * 2];
            float hy = corners[handleCorner(handle) * 2 + 1];
            if (Math.hypot(x - hx, y - hy) <= reach) {
                return handle;
            }
        }
        return -1;
    }

    /**
     * The topmost item a touch lands on, where its picture is not transparent, or null: with a
     * time set, of the items shown then, where they stand.
     */
    @VisibleForTesting
    @Nullable
    Overlay itemAt(float x, float y) {
        float[] point = toCanvas(x, y);
        List<Overlay> items = mHistory.current();
        for (int i = items.size() - 1; i >= 0; i--) {
            Overlay overlay = items.get(i);
            if (!isShownNow(overlay)) {
                continue;
            }
            Overlay pose = poseAt(overlay, mTimeUs);
            Matrix inverse = new Matrix();
            if (!pose.matrix().invert(inverse)) {
                continue;
            }
            float[] local = point.clone();
            inverse.mapPoints(local);
            if (local[0] < 0 || local[1] < 0 || local[0] >= overlay.getWidth()
                    || local[1] >= overlay.getHeight()) {
                continue;
            }
            OverlayContent content = mContents.get(overlay.getId());
            if (content == null || content.alphaAt(local[0] / overlay.getWidth(),
                    local[1] / overlay.getHeight(),
                    clockOf(overlay, SystemClock.uptimeMillis() - mClockStart)) >= HIT_ALPHA) {
                return overlay;
            }
        }
        return null;
    }

    private void updateDeleteZone(@NonNull MotionEvent event) {
        View zone = mDeleteZone;
        if (zone == null || !zone.isShown()) {
            return;
        }
        int[] location = new int[2];
        zone.getLocationOnScreen(location);
        Rect bounds = new Rect(location[0], location[1], location[0] + zone.getWidth(),
                location[1] + zone.getHeight());
        boolean over = bounds.contains((int) event.getRawX(), (int) event.getRawY());
        setDeleteZoneActive(over);
    }

    private void setDeleteZoneActive(boolean active) {
        if (mOverDeleteZone == active) {
            return;
        }
        mOverDeleteZone = active;
        if (mDeleteZone != null) {
            mDeleteZone.setActivated(active);
        }
        invalidate();
    }

    private static float span(@NonNull MotionEvent event) {
        return (float) Math.hypot(event.getX(1) - event.getX(0), event.getY(1) - event.getY(0));
    }

    private static float angle(@NonNull MotionEvent event) {
        return (float) Math.toDegrees(Math.atan2(event.getY(1) - event.getY(0),
                event.getX(1) - event.getX(0)));
    }

    // ---------- Loading ----------

    /** Decodes an item's picture off the main thread, sizing it to its picture if asked. */
    private void load(@NonNull Overlay overlay, boolean sizeToPicture) {
        Uri uri = overlay.getUri();
        if (uri == null) {
            return;
        }
        Context context = getContext().getApplicationContext();
        int maxDimension = mMaxDimension;
        mExecutor.execute(() -> {
            OverlayContent content = OverlayContent.decode(context, uri, overlay.getMimeType(),
                    maxDimension, MAX_ANIMATION_PIXELS);
            mHandler.post(() -> loaded(overlay.getId(), content, sizeToPicture));
        });
    }

    @MainThread
    private void loaded(@NonNull String id, @Nullable OverlayContent content,
            boolean sizeToPicture) {
        if (content != null) {
            // Kept even if the item was undone meanwhile, so a redo shows it.
            mContents.put(id, content);
            content.setCallback(mAttached ? mDrawableCallback : null);
        }
        Overlay overlay = find(id);
        if (overlay == null) {
            return;
        }
        if (content == null) {
            Log.w(TAG, "Unable to decode " + overlay.getUri() + "; the item is removed");
            List<Overlay> items = new ArrayList<>(mHistory.current());
            items.remove(indexOf(items, id));
            // Not a step: the item never showed.
            mHistory.amend(Collections.unmodifiableList(items));
            changed();
            return;
        }
        if (sizeToPicture) {
            float side = Math.max(overlay.getWidth(), overlay.getHeight());
            float aspect = content.width() / Math.max(1f, content.height());
            float width = aspect >= 1 ? side : side * aspect;
            float height = aspect >= 1 ? side / aspect : side;
            List<Overlay> items = new ArrayList<>(mHistory.current());
            items.set(indexOf(items, id), new Overlay.Builder(overlay).setSize(width, height)
                    .build());
            mHistory.amend(Collections.unmodifiableList(items));
        }
        changed();
    }

    // ---------- State ----------

    @Nullable
    @Override
    protected Parcelable onSaveInstanceState() {
        return new OverlayState(super.onSaveInstanceState(), mHistory.current(), mSelected);
    }

    @Override
    protected void onRestoreInstanceState(@Nullable Parcelable state) {
        if (!(state instanceof OverlayState)) {
            super.onRestoreInstanceState(state);
            return;
        }
        OverlayState saved = (OverlayState) state;
        super.onRestoreInstanceState(saved.getSuperState());
        setOverlays(saved.mOverlays);
        select(saved.mSelected);
    }

    /** The items and the choice, kept across a configuration change. */
    static final class OverlayState extends BaseSavedState {
        /** The items, bottom first. */
        @NonNull final List<Overlay> mOverlays;
        /** The chosen item's name, or null. */
        @Nullable final String mSelected;

        OverlayState(@Nullable Parcelable superState, @NonNull List<Overlay> overlays,
                @Nullable String selected) {
            super(superState);
            mOverlays = overlays;
            mSelected = selected;
        }

        OverlayState(@NonNull Parcel source) {
            super(source);
            List<Overlay> overlays = source.createTypedArrayList(Overlay.CREATOR);
            mOverlays = overlays == null ? Collections.<Overlay>emptyList() : overlays;
            mSelected = source.readString();
        }

        @Override
        public void writeToParcel(@NonNull Parcel out, int flags) {
            super.writeToParcel(out, flags);
            out.writeTypedList(mOverlays);
            out.writeString(mSelected);
        }

        public static final Creator<OverlayState> CREATOR = new Creator<OverlayState>() {
            @Override
            public OverlayState createFromParcel(Parcel source) {
                return new OverlayState(source);
            }

            @Override
            public OverlayState[] newArray(int size) {
                return new OverlayState[size];
            }
        };
    }

    // ---------- Helpers ----------

    private void add(@NonNull Overlay overlay) {
        List<Overlay> items = new ArrayList<>(mHistory.current());
        if (items.size() >= mMaxOverlays) {
            Log.w(TAG, "Refused an item past the most, " + mMaxOverlays);
            return;
        }
        items.add(overlay);
        commit(items);
        select(overlay.getId());
    }

    private void commit(@NonNull List<Overlay> items) {
        mHistory.commit(Collections.unmodifiableList(items));
        changed();
    }

    private void changed() {
        if (mSelected != null && find(mSelected) == null) {
            select(null);
        }
        invalidate();
        if (mListener != null) {
            mListener.onOverlaysChanged(mHistory.current());
        }
    }

    @Nullable
    private Overlay find(@NonNull String id) {
        for (Overlay overlay : mHistory.current()) {
            if (overlay.getId().equals(id)) {
                return overlay;
            }
        }
        return null;
    }

    private static int indexOf(@NonNull List<Overlay> items, @NonNull String id) {
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).getId().equals(id)) {
                return i;
            }
        }
        return -1;
    }

    private float textSizeOf(@NonNull Overlay overlay) {
        OverlayContent content = mContents.get(overlay.getId());
        return content == null ? overlay.getHeight() * 0.8f : content.textSize();
    }

    @NonNull
    private float[] toCanvas(float x, float y) {
        float[] point = {x, y};
        mViewToCanvas.mapPoints(point);
        return point;
    }

    private float canvasWidth() {
        return mCanvasWidth > 0 ? mCanvasWidth : Math.max(1, getWidth());
    }

    private float canvasHeight() {
        return mCanvasHeight > 0 ? mCanvasHeight : Math.max(1, getHeight());
    }

    private float dp(float value) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics());
    }

    /** Hears items change. */
    public interface OnOverlayChangedListener {
        /** Called on the main thread with the items, bottom first, after any change. */
        void onOverlaysChanged(@NonNull List<Overlay> overlays);

        /** Called on the main thread when an item is chosen, or none for null. */
        void onSelectionChanged(@Nullable Overlay overlay);
    }
}
