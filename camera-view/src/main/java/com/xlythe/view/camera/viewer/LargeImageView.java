package com.xlythe.view.camera.viewer;

import static com.xlythe.view.camera.ICameraModule.TAG;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.util.Log;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewParent;
import android.widget.ImageView;
import android.widget.OverScroller;

import androidx.annotation.AnyThread;
import androidx.annotation.GuardedBy;
import androidx.annotation.IntDef;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.core.view.ViewCompat;

import com.xlythe.view.camera.TransformMath;

import java.io.File;
import java.io.IOException;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shows a picture of any size, and lets it be zoomed in on until its own pixels show: pinch or
 * double-tap to zoom, drag or fling to pan.
 *
 * <p>The picture is never decoded whole. A low-resolution copy no larger than the view shows at
 * once, and as the picture is zoomed, tiles of the part on screen are decoded at the detail the
 * screen can show and drawn over it. It is turned the way its Exif orientation says.</p>
 *
 * <p>Tiles just off screen are decoded too, within the same memory, and more of them the way a
 * drag or fling is heading, so panning shows detail that has already landed. While a zoom moves,
 * the next coarser level stays under the screen, and a double tap's zoom fetches the level it
 * lands on first. See {@link TilePlan}.</p>
 *
 * <h2>Memory</h2>
 * <p>The view holds at most five times its own pixel count in decoded pixels, at four bytes
 * each: the low-resolution copy, no larger than the view, and tiles for what is on screen, no
 * more than four times the view (and never less than 1 MP, for a small view). A 1080 x 2400 view
 * holds at most 13 MP, 52 MB, whether the picture is 12 MP or 200 MP. When the tiles for the
 * sharpest detail would not fit, which can happen just before the next level of detail is
 * reached, the tiles one level coarser are drawn instead.</p>
 *
 * <h2>RAW</h2>
 * <p>A DNG cannot be decoded a piece at a time. The first time one is shown it is decoded whole,
 * once, at full size up to 50 MP (a larger one at a half or a quarter), and written to the app's
 * cache as a JPEG that can be. That decode briefly holds up to 200 MB on top of the decoder's
 * own; afterwards the DNG is viewed like any other picture, and showing it again reuses the
 * copy. The four most recent copies are kept. The same is done for any other format that cannot
 * be decoded in pieces.</p>
 *
 * <p>A DNG whose raw is tiled JPEG XL, where the app includes the JPEG XL add-on, is the
 * exception: its raw develops a tile at a time as it is panned and zoomed, and only an overview of
 * at most 8 MP is decoded whole and cached.</p>
 *
 * <p>Devices before Android 7.0 cannot decode DNG at all, and call
 * {@link ImageLoadListener#onImageFailed()} for one.</p>
 */
public class LargeImageView extends View {
    /** How many times the view's own pixel count the tiles may take. */
    @VisibleForTesting
    static final int TILE_BUDGET_VIEWS = 4;

    /** The least the tiles may take, so a small view can still show a corner in detail. */
    @VisibleForTesting
    static final long MIN_TILE_BUDGET_PIXELS = 4L * Tiles.TILE_SIZE * Tiles.TILE_SIZE;

    /** How much closer a double tap zooms in, from all the way out. */
    private static final float DOUBLE_TAP_ZOOM = 3f;

    /** How long a double tap's zoom takes. */
    private static final long DOUBLE_TAP_MILLIS = 250;

    /**
     * How many threads decode tiles from Android 7.0, each with a region decoder of its own.
     * Before it, one.
     */
    @VisibleForTesting
    static final int WORKERS = 2;

    /** How long after a drag's last move the picture still counts as moving. */
    private static final long DRAG_STILL_MILLIS = 100;

    /** Orders tiles coarsest first. */
    private static final Comparator<Tile> COARSEST_FIRST = new Comparator<Tile>() {
        @Override
        public int compare(Tile a, Tile b) {
            return b.sampleSize - a.sampleSize;
        }
    };

    /** Not started on a worker yet; can still be called off. */
    private static final int REQUEST_PENDING = 0;

    /** Being decoded on a worker. */
    private static final int REQUEST_RUNNING = 1;

    /** Called off before a worker reached it. */
    private static final int REQUEST_CANCELLED = 2;

    /** Where a tile on its way is. */
    @IntDef({REQUEST_PENDING, REQUEST_RUNNING, REQUEST_CANCELLED})
    @Retention(RetentionPolicy.SOURCE)
    private @interface RequestState {}

    /** Posts a worker's results back to the main thread. */
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    /** Where the picture is placed in the view. */
    final Viewport mViewport = new Viewport();

    /** Tiles that have been decoded, least recently drawn first. */
    private final LinkedHashMap<Long, Tile> mTiles = new LinkedHashMap<>(16, 0.75f, true);

    /** Tiles asked for and not landed yet, whether waiting for a worker or being decoded. */
    private final Map<Long, Request> mRequests = new HashMap<>();

    /** Tiles waiting for a worker, most urgent first; each worker takes the first. */
    @GuardedBy("mQueue")
    private final List<Request> mQueue = new ArrayList<>();

    /** The tiles the current view wants, most urgent first, or null before any are worked out. */
    @Nullable
    private TilePlan mPlan;

    /** Draws the picture from its stored pixels into the view. */
    private final Matrix mDrawMatrix = new Matrix();

    /** Turns stored pixels upright, for the current picture. */
    private final Matrix mOrientationMatrix = new Matrix();

    /** Where a bitmap is drawn, in stored pixels. */
    private final RectF mDestination = new RectF();

    /** Smooths a bitmap drawn at a scale. */
    private final Paint mPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

    /** The tiles in the order they are drawn, reused from one frame to the next. */
    private final List<Tile> mDrawOrder = new ArrayList<>();

    /** Drags, flings and double taps. */
    private final GestureDetector mGestures;

    /** Pinches. */
    private final ScaleGestureDetector mPinch;

    /** Carries a fling on after the finger lifts. */
    private final OverScroller mScroller;

    /** Decodes off the main thread, on threads that go away when there is nothing to do. */
    private Executor mExecutor = newExecutor(Build.VERSION.SDK_INT >= 24 ? WORKERS : 1);

    /** Opens pictures. */
    @NonNull
    private ImageSources.Opener mOpener = ImageSources::open;

    /** Hears whether the picture showed. */
    @Nullable
    private ImageLoadListener mListener;

    /** Told each time the picture is drawn somewhere new, or null. */
    @Nullable
    private Runnable mOnPictureMoved;

    /** Where the upright picture was last drawn: its pixels to this view's. */
    private final Matrix mShownMatrix = new Matrix();

    /** Whether the picture has been drawn since it opened, so the matrix above means something. */
    private boolean mShown;

    /** The shown matrix's values, read on each draw without allocating. */
    private final float[] mShownValues = new float[9];

    /** The picture asked for, kept while detached so it can be shown again on return. */
    @Nullable
    private ImageLocation mLocation;

    /** Counts the pictures asked for, so a late answer about an earlier one is ignored. */
    private int mGeneration;

    /** Whether the current picture is being opened. */
    private boolean mOpening;

    /** The picture, once open. */
    @Nullable
    private ImageSources.Opened mOpened;

    /** How the picture's stored pixels turn upright, once open. */
    @Nullable
    private Orientation mOrientation;

    /** The low-resolution copy, once decoded. */
    @Nullable
    private Bitmap mBase;

    /** The sample size the copy was decoded at, or 0 before it is asked for. */
    private int mBaseSampleSize;

    /** The picture's stored width, once open, kept with the copy while the view is detached. */
    private int mStoredWidth;

    /** And height. */
    private int mStoredHeight;

    /** Whether the current picture has been reported, one way or the other. */
    private boolean mReported;

    /** Decoded pixels held in tiles. */
    private long mTilePixels;

    /** Decoded pixels set aside for tiles being decoded, at the size they are expected to be. */
    private long mReservedPixels;

    /** The most decoded pixels held at once, for tests of the budget. */
    private long mPeakPixels;

    /** Where the last pinch event was centred across, so moving the fingers together pans. */
    private float mLastFocusX;

    /** And down. */
    private float mLastFocusY;

    /** A double tap's zoom, while it runs. */
    @Nullable
    private ValueAnimator mZoomAnimator;

    /** Where the picture opens: where ImageView places a picture for the same scale type. */
    @NonNull
    private ImageView.ScaleType mScaleType = ImageView.ScaleType.FIT_CENTER;

    /** Where a double tap's zoom will leave the picture, while it runs. */
    @Nullable
    private Viewport mZoomTarget;

    /** How fast the last drag moved the view across the picture, in view pixels per ms. */
    private float mDragVelocityX;

    /** And down. */
    private float mDragVelocityY;

    /** When the last drag move came, in uptime ms, or 0 before any. */
    private long mLastDragTime;

    public LargeImageView(@NonNull Context context) {
        this(context, null);
    }

    public LargeImageView(@NonNull Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public LargeImageView(@NonNull Context context, @Nullable AttributeSet attrs,
            int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        mScroller = new OverScroller(context);
        mGestures = new GestureDetector(context, new GestureListener());
        mPinch = new ScaleGestureDetector(context, new PinchListener());
    }

    /** Shows a picture from a file, or nothing for null. */
    @MainThread
    public void setFile(@Nullable File file) {
        load(file == null ? null : ImageLocation.of(file));
    }

    /** Shows a picture from a Uri, such as one the camera filed in the gallery. */
    @MainThread
    public void setUri(@Nullable Uri uri) {
        load(uri == null ? null : ImageLocation.of(uri));
    }

    /** Hears whether each picture could be shown. */
    @MainThread
    public void setImageLoadListener(@Nullable ImageLoadListener listener) {
        mListener = listener;
    }

    /** Told whenever the picture is drawn somewhere new: zoomed, panned or first shown. */
    @MainThread
    void setOnPictureMovedListener(@Nullable Runnable listener) {
        mOnPictureMoved = listener;
    }

    /**
     * Where the upright picture is drawn, from its pixels to this view's, into a matrix.
     *
     * @return false, leaving the matrix alone, before the picture has been drawn
     */
    @MainThread
    boolean getPictureToView(@NonNull Matrix out) {
        if (!mShown) {
            return false;
        }
        out.set(mShownMatrix);
        return true;
    }

    @MainThread
    private void load(@Nullable ImageLocation location) {
        if (location == null ? mLocation == null : location.equals(mLocation)) {
            return;
        }
        release();
        mLocation = location;
        mReported = false;
        if (ViewCompat.isAttachedToWindow(this)) {
            open();
        }
        invalidate();
    }

    /**
     * Opens each picture where {@link ImageView} places one for a scale type, FIT_CENTER until
     * told otherwise. A picture already showing is placed again. See {@link #place}.
     */
    @MainThread
    void setScaleType(@NonNull ImageView.ScaleType scaleType) {
        if (mScaleType == scaleType) {
            return;
        }
        mScaleType = scaleType;
        place();
    }

    @MainThread
    @NonNull
    ImageView.ScaleType getScaleType() {
        return mScaleType;
    }

    /** The upright picture's width and height, or null before it opens. */
    @MainThread
    @Nullable
    int[] getUprightSize() {
        Orientation orientation = mOrientation;
        if (orientation == null) {
            return null;
        }
        return new int[] {orientation.getWidth(), orientation.getHeight()};
    }

    /**
     * Where the upright picture is in the view, as placed and zoomed, or null before it opens or
     * the view has a size.
     */
    @MainThread
    @Nullable
    RectF getShownBounds() {
        Orientation orientation = mOrientation;
        if (orientation == null || !mViewport.isReady()) {
            return null;
        }
        return new RectF(mViewport.getX(), mViewport.getY(),
                mViewport.getX() + mViewport.scaledWidth(),
                mViewport.getY() + mViewport.scaledHeight());
    }

    @VisibleForTesting
    void setExecutor(@NonNull Executor executor) {
        mExecutor = executor;
    }

    /** Decodes on a number of threads, for device tests that measure whether more help. */
    @VisibleForTesting
    void setWorkerCount(int count) {
        mExecutor = newExecutor(count);
    }

    /** Threads that decode, as many as asked for, each going away when it has nothing to do. */
    @NonNull
    private static Executor newExecutor(int threads) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(threads, threads, 1,
                TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    /**
     * How many tiles on screen, at the detail the view is zoomed to, are not decoded yet, so
     * that part shows soft: for device tests that time how long a newly shown area stays so.
     */
    @VisibleForTesting
    int getMissingTileCount() {
        TilePlan plan = mPlan;
        if (plan == null) {
            return 0;
        }
        int missing = 0;
        for (Long key : plan.keys) {
            if (plan.isOnScreen(key) && Tiles.sampleSizeOf(key) == plan.sampleSize
                    && !mTiles.containsKey(key)) {
                missing++;
            }
        }
        return missing;
    }

    /** The tiles the view wants now, most urgent first, for tests. */
    @VisibleForTesting
    @Nullable
    TilePlan getPlan() {
        return mPlan;
    }

    /** Whether a tile has been decoded and is held, for tests. */
    @VisibleForTesting
    boolean hasTile(long key) {
        return mTiles.containsKey(key);
    }

    /** Whether a tile has been asked for and has not landed, for tests. */
    @VisibleForTesting
    boolean isRequested(long key) {
        return mRequests.containsKey(key);
    }

    @VisibleForTesting
    void setOpener(@NonNull ImageSources.Opener opener) {
        mOpener = opener;
    }

    /** The decoded pixels held right now: the low-resolution copy, tiles and tiles on the way. */
    @VisibleForTesting
    long getHeldPixels() {
        return (mBase == null ? 0 : (long) mBase.getWidth() * mBase.getHeight())
                + mTilePixels + mReservedPixels;
    }

    /** The most decoded pixels held at once since the view was made. */
    @VisibleForTesting
    long getPeakPixels() {
        return mPeakPixels;
    }

    /** The most decoded pixels this view may hold, at its current size. */
    @VisibleForTesting
    long getBudgetPixels() {
        return (long) getWidth() * getHeight() + tileBudget();
    }

    /** How many tiles are decoded, for tests. */
    @VisibleForTesting
    int getTileCount() {
        return mTiles.size();
    }

    /** Whether the low-resolution copy carries a gain map, for tests. */
    @VisibleForTesting
    @RequiresApi(34)
    boolean baseHasGainmap() {
        return mBase != null && mBase.hasGainmap();
    }

    /** The low-resolution copy, for tests that check what it was decoded into. */
    @VisibleForTesting
    @Nullable
    Bitmap getBase() {
        return mBase;
    }

    /** A decoded tile, or null while there is none, for tests that check what it was decoded into. */
    @VisibleForTesting
    @Nullable
    Bitmap getAnyTile() {
        for (Tile tile : mTiles.values()) {
            return tile.bitmap;
        }
        return null;
    }

    /** Every decoded tile, for tests that check what each was decoded into. */
    @VisibleForTesting
    @NonNull
    List<Bitmap> getTileBitmaps() {
        List<Bitmap> bitmaps = new ArrayList<>(mTiles.size());
        for (Tile tile : mTiles.values()) {
            bitmaps.add(tile.bitmap);
        }
        return bitmaps;
    }

    /** How many decoded tiles carry a gain map, for tests. */
    @VisibleForTesting
    @RequiresApi(34)
    int getGainmapTileCount() {
        int count = 0;
        for (Tile tile : mTiles.values()) {
            if (tile.bitmap.hasGainmap()) {
                count++;
            }
        }
        return count;
    }

    /** How many tiles are decoded at a sample size, for tests. */
    @VisibleForTesting
    int getTileCount(int sampleSize) {
        int count = 0;
        for (Tile tile : mTiles.values()) {
            if (tile.sampleSize == sampleSize) {
                count++;
            }
        }
        return count;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (mLocation != null && mOpened == null && !mOpening) {
            open();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        // A list detaches a view that scrolls away and attaches it again when it scrolls back,
        // so the low-resolution copy stays to be drawn on the first frame back. The file and the
        // tiles go; the picture is opened again for tiles on return.
        if (mBase == null) {
            release();
        } else {
            releaseFileAndTiles();
        }
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        mViewport.setViewSize(width, height);
        place();
        requestBase();
    }

    /** Opens the picture on a worker. */
    @MainThread
    private void open() {
        final ImageLocation location = mLocation;
        if (location == null) {
            return;
        }
        final int generation = mGeneration;
        final Context context = getContext().getApplicationContext();
        final ImageSources.Opener opener = mOpener;
        mOpening = true;
        mExecutor.execute(new Runnable() {
            @WorkerThread
            @Override
            public void run() {
                ImageSources.Opened opened = null;
                try {
                    opened = opener.open(context, location);
                } catch (IOException | RuntimeException | OutOfMemoryError e) {
                    Log.w(TAG, "Unable to open " + location, e);
                }
                final ImageSources.Opened result = opened;
                mHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        onOpened(generation, result);
                    }
                });
            }
        });
    }

    @MainThread
    private void onOpened(int generation, @Nullable ImageSources.Opened opened) {
        if (generation != mGeneration) {
            if (opened != null) {
                opened.source.close();
            }
            return;
        }
        mOpening = false;
        if (opened == null) {
            reportFailed();
            return;
        }
        mOpened = opened;
        RegionSource source = opened.source;
        Orientation orientation =
                Orientation.of(opened.orientation, source.getWidth(), source.getHeight());
        if (mBase != null) {
            if (source.getWidth() == mStoredWidth && source.getHeight() == mStoredHeight
                    && Arrays.equals(orientation.toMatrixValues(), mOrientation.toMatrixValues())) {
                // Opened again on return to the window. The copy kept meanwhile still shows it,
                // where it was; the next frame asks for its tiles.
                invalidate();
                return;
            }
            // The file changed while the view was away, so it starts again from the new one.
            recycleBase();
        }
        mStoredWidth = source.getWidth();
        mStoredHeight = source.getHeight();
        mOrientation = orientation;
        mOrientationMatrix.setValues(mOrientation.toMatrixValues());
        onImageOpened(opened.gpano);
        mViewport.setImage(mOrientation.getWidth(), mOrientation.getHeight(), wraps());
        place();
        requestBase();
    }

    /** Called when a picture opens, before it is placed, with its sphere metadata if any. */
    @MainThread
    void onImageOpened(@Nullable GPano gpano) {}

    /** Whether the picture repeats across, its right edge meeting its left. */
    @MainThread
    boolean wraps() {
        return false;
    }

    /** Opens the picture where it starts, once both the view and the picture have a size. */
    @MainThread
    private void place() {
        Orientation orientation = mOrientation;
        if (orientation == null || !mViewport.isReady()) {
            return;
        }
        place(mViewport, orientation.getWidth(), orientation.getHeight());
        invalidate();
    }

    /**
     * Opens the upright picture exactly where {@link ImageView} places a picture of its size for
     * the scale type. It zooms out from there until all of it shows, or not at all if it opened
     * smaller than that, as CENTER_INSIDE opens a small picture; and in as far as
     * {@link Viewport} allows. Zoomed out smaller than the view, it rests where the scale type
     * aligns it: in the top left corner for MATRIX and FIT_START, the bottom right for FIT_END,
     * and the middle for the rest.
     */
    @MainThread
    void place(@NonNull Viewport viewport, int imageWidth, int imageHeight) {
        float[] values = new float[9];
        TransformMath.scaleType(mScaleType, imageWidth, imageHeight, getWidth(), getHeight())
                .getValues(values);
        float scaleX = values[Matrix.MSCALE_X];
        float scaleY = values[Matrix.MSCALE_Y];
        float scale = Math.max(scaleX, scaleY);
        float align;
        switch (mScaleType) {
            case MATRIX:
            case FIT_START:
                align = 0f;
                break;
            case FIT_END:
                align = 1f;
                break;
            default:
                align = 0.5f;
                break;
        }
        boolean wholePixels = mScaleType == ImageView.ScaleType.CENTER
                || mScaleType == ImageView.ScaleType.CENTER_CROP
                || mScaleType == ImageView.ScaleType.CENTER_INSIDE;
        // Only FIT_XY scales the axes apart, and then the picture fits the view exactly.
        viewport.setPlacement(scaleX / scale, scaleY / scale, align, align, wholePixels);
        viewport.place(Math.min(viewport.fitScale(), scale), scale, values[Matrix.MTRANS_X],
                values[Matrix.MTRANS_Y]);
    }

    /** Decodes the low-resolution copy, once the view's size says how small it can be. */
    @MainThread
    private void requestBase() {
        final ImageSources.Opened opened = mOpened;
        if (opened == null || mBaseSampleSize != 0 || getWidth() == 0 || getHeight() == 0) {
            return;
        }
        final RegionSource source = opened.source;
        final int sampleSize = Tiles.sampleSizeWithin(source.getWidth(), source.getHeight(),
                (long) getWidth() * getHeight());
        mBaseSampleSize = sampleSize;
        final int generation = mGeneration;
        mExecutor.execute(new Runnable() {
            @WorkerThread
            @Override
            public void run() {
                final Bitmap base = source.decode(
                        new Rect(0, 0, source.getWidth(), source.getHeight()), sampleSize);
                mHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        onBase(generation, base);
                    }
                });
            }
        });
    }

    @MainThread
    private void onBase(int generation, @Nullable Bitmap base) {
        if (generation != mGeneration) {
            if (base != null) {
                base.recycle();
            }
            return;
        }
        if (base == null) {
            reportFailed();
            return;
        }
        mBase = base;
        notePeak();
        invalidate();
        if (!mReported) {
            mReported = true;
            if (mListener != null) {
                mListener.onImageLoaded();
            }
        }
    }

    @MainThread
    private void reportFailed() {
        if (!mReported) {
            mReported = true;
            if (mListener != null) {
                mListener.onImageFailed();
            }
        }
    }

    /** Lets go of the picture's file and every pixel decoded from it. */
    @MainThread
    private void release() {
        releaseFileAndTiles();
        recycleBase();
        mOrientation = null;
        mStoredWidth = 0;
        mStoredHeight = 0;
        mShown = false;
    }

    /** Lets go of the low-resolution copy. */
    @MainThread
    private void recycleBase() {
        if (mBase != null) {
            mBase.recycle();
            mBase = null;
        }
        mBaseSampleSize = 0;
    }

    /**
     * Lets go of the picture's file and its tiles, and drops whatever is on its way, keeping the
     * low-resolution copy and where it is placed.
     */
    @MainThread
    private void releaseFileAndTiles() {
        mGeneration++;
        mOpening = false;
        for (Request request : mRequests.values()) {
            if (request.state.compareAndSet(REQUEST_PENDING, REQUEST_CANCELLED)) {
                mReservedPixels -= request.expectedPixels;
            }
            // A running decode keeps its reservation until it lands, and is then thrown away.
        }
        mRequests.clear();
        synchronized (mQueue) {
            mQueue.clear();
        }
        mPlan = null;
        for (Tile tile : mTiles.values()) {
            tile.bitmap.recycle();
        }
        mTiles.clear();
        mTilePixels = 0;
        if (mOpened != null) {
            mOpened.source.close();
            mOpened = null;
        }
        mScroller.forceFinished(true);
        if (mZoomAnimator != null) {
            mZoomAnimator.cancel();
        }
    }

    /** How many decoded pixels the tiles may take. */
    private long tileBudget() {
        return Math.max(TILE_BUDGET_VIEWS * (long) getWidth() * getHeight(),
                MIN_TILE_BUDGET_PIXELS);
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        Bitmap base = mBase;
        Orientation orientation = mOrientation;
        if (base == null || orientation == null || !mViewport.isReady()) {
            return;
        }
        notifyIfMoved();
        mDrawOrder.clear();
        mDrawOrder.addAll(mTiles.values());
        // Coarser tiles first, so finer ones land on top of them.
        Collections.sort(mDrawOrder, COARSEST_FIRST);
        for (int copy = 0; copy <= mViewport.lastCopy(); copy++) {
            mDrawMatrix.set(mOrientationMatrix);
            mDrawMatrix.postScale(mViewport.getScaleX(), mViewport.getScaleY());
            mDrawMatrix.postTranslate(mViewport.getX() + copy * mViewport.scaledWidth(),
                    mViewport.getY());
            int saved = canvas.save();
            canvas.concat(mDrawMatrix);
            mDestination.set(0, 0, mStoredWidth, mStoredHeight);
            canvas.drawBitmap(base, null, mDestination, mPaint);
            // Tiles fetched ahead of the screen are held but not drawn.
            double[] upright = mViewport.visible(copy);
            double[] shown = orientation.toStored(upright[0], upright[1], upright[2],
                    upright[3]);
            for (Tile tile : mDrawOrder) {
                Rect region = tile.region;
                if (region.right < shown[0] || region.left > shown[2]
                        || region.bottom < shown[1] || region.top > shown[3]) {
                    continue;
                }
                mDestination.set(region);
                canvas.drawBitmap(tile.bitmap, null, mDestination, mPaint);
            }
            canvas.restoreToCount(saved);
        }
        mDrawOrder.clear();
        updateTiles();
    }

    /** Tells the listener where the upright picture is drawn, if that changed. */
    private void notifyIfMoved() {
        float scale = mViewport.getScale();
        float x = mViewport.getX();
        float y = mViewport.getY();
        mShownMatrix.getValues(mShownValues);
        if (mShown && mShownValues[Matrix.MSCALE_X] == scale
                && mShownValues[Matrix.MTRANS_X] == x && mShownValues[Matrix.MTRANS_Y] == y) {
            return;
        }
        mShownMatrix.setScale(scale, scale);
        mShownMatrix.postTranslate(x, y);
        mShown = true;
        if (mOnPictureMoved != null) {
            mOnPictureMoved.run();
        }
    }

    /**
     * Works out which tiles the view wants, calls off those it no longer does, and asks for
     * those it does not have, most urgent first, within the budget. See {@link TilePlan}.
     */
    @MainThread
    private void updateTiles() {
        ImageSources.Opened opened = mOpened;
        Orientation orientation = mOrientation;
        if (opened == null || orientation == null || mBase == null) {
            return;
        }
        RegionSource source = opened.source;
        int width = source.getWidth();
        int height = source.getHeight();
        long budget = tileBudget();
        double[] ahead = lookAhead();
        TilePlan plan = TilePlan.plan(mViewport, orientation, width, height, mBaseSampleSize,
                budget, ahead[0], ahead[1], mZoomTarget,
                mZoomTarget != null || mPinch.isInProgress());
        mPlan = plan;

        // Called off: what was asked for and is no longer wanted, such as what a pan or a fling
        // has left behind.
        Iterator<Map.Entry<Long, Request>> requests = mRequests.entrySet().iterator();
        while (requests.hasNext()) {
            Request request = requests.next().getValue();
            if (!plan.wants(request.key)
                    && request.state.compareAndSet(REQUEST_PENDING, REQUEST_CANCELLED)) {
                mReservedPixels -= request.expectedPixels;
                requests.remove();
            }
        }
        // What still waits is taken in the order the view wants it now.
        synchronized (mQueue) {
            Iterator<Request> waiting = mQueue.iterator();
            while (waiting.hasNext()) {
                Request request = waiting.next();
                if (request.state.get() != REQUEST_PENDING) {
                    waiting.remove();
                } else {
                    request.order = plan.orderOf(request.key);
                }
            }
            Collections.sort(mQueue, BY_ORDER);
        }

        for (Long key : plan.keys) {
            // Looked up rather than checked, which marks a wanted tile as recently used.
            if (mTiles.get(key) != null || mRequests.containsKey(key)) {
                continue;
            }
            long expected = Tiles.decodedPixels(key, width, height);
            if (!makeRoom(expected, budget)) {
                // The rest wait for tiles on their way to land.
                break;
            }
            request(key, source, expected, plan.orderOf(key));
        }
    }

    /**
     * How far the view's window on the picture will have moved in
     * {@link TilePlan#LOOK_AHEAD_MILLIS}: along a fling, towards where it will stop, or along a
     * drag at the speed it last moved. In upright picture pixels; nothing while it is still.
     */
    @MainThread
    @NonNull
    private double[] lookAhead() {
        double scaleX = mViewport.getScaleX();
        double scaleY = mViewport.getScaleY();
        if (!mScroller.isFinished()) {
            // The scroller runs on the picture's offset in the view, which moves opposite to the
            // window on the picture.
            double dx = mScroller.getFinalX() - mScroller.getCurrX();
            double dy = mScroller.getFinalY() - mScroller.getCurrY();
            double remaining = Math.hypot(dx, dy);
            double reach = mScroller.getCurrVelocity() * TilePlan.LOOK_AHEAD_MILLIS / 1000.0;
            if (remaining > reach && remaining > 0) {
                dx *= reach / remaining;
                dy *= reach / remaining;
            }
            return new double[] {dx / scaleX, dy / scaleY};
        }
        if (mLastDragTime != 0
                && SystemClock.uptimeMillis() - mLastDragTime < DRAG_STILL_MILLIS) {
            return new double[] {mDragVelocityX * TilePlan.LOOK_AHEAD_MILLIS / scaleX,
                    mDragVelocityY * TilePlan.LOOK_AHEAD_MILLIS / scaleY};
        }
        return new double[] {0, 0};
    }

    /** Notes how fast a drag moves the view across the picture, from one move to the next. */
    @MainThread
    private void noteDrag(@NonNull MotionEvent event, float distanceX, float distanceY) {
        long time = event.getEventTime();
        long elapsed = time - mLastDragTime;
        if (mLastDragTime != 0 && elapsed > 0 && elapsed < DRAG_STILL_MILLIS) {
            // Smoothed over the last few moves, which a touchscreen reports unevenly.
            mDragVelocityX = (mDragVelocityX + distanceX / elapsed) / 2;
            mDragVelocityY = (mDragVelocityY + distanceY / elapsed) / 2;
        } else {
            mDragVelocityX = 0;
            mDragVelocityY = 0;
        }
        mLastDragTime = time;
    }

    /**
     * Throws out tiles the view does not want, least recently drawn first, until a new one fits.
     * A wanted tile is never thrown out, so nothing fetched ahead takes the place of anything on
     * screen.
     *
     * @return whether it fits
     */
    @MainThread
    private boolean makeRoom(long pixels, long budget) {
        TilePlan plan = mPlan;
        Iterator<Map.Entry<Long, Tile>> tiles = mTiles.entrySet().iterator();
        while (mTilePixels + mReservedPixels + pixels > budget && tiles.hasNext()) {
            Map.Entry<Long, Tile> entry = tiles.next();
            if (plan != null && plan.wants(entry.getKey())) {
                continue;
            }
            Tile tile = entry.getValue();
            mTilePixels -= tile.pixels();
            tile.bitmap.recycle();
            tiles.remove();
        }
        return mTilePixels + mReservedPixels + pixels <= budget;
    }

    /** Asks for a tile, for whichever worker comes free first to take in its turn. */
    @MainThread
    private void request(long key, @NonNull RegionSource source, long expected, int order) {
        Request request = new Request(key, mGeneration, expected, source,
                Tiles.region(key, source.getWidth(), source.getHeight()));
        request.order = order;
        mRequests.put(key, request);
        mReservedPixels += expected;
        notePeak();
        synchronized (mQueue) {
            int at = Collections.binarySearch(mQueue, request, BY_ORDER);
            mQueue.add(at < 0 ? -at - 1 : at, request);
        }
        mExecutor.execute(new Runnable() {
            @WorkerThread
            @Override
            public void run() {
                decodeNext();
            }
        });
    }

    /**
     * Decodes the most urgent tile still waiting, if any. Each request queues one of these, so
     * there is always a worker for each tile, and whichever runs takes whatever is most urgent
     * by then.
     */
    @WorkerThread
    private void decodeNext() {
        Request request = null;
        synchronized (mQueue) {
            while (request == null && !mQueue.isEmpty()) {
                Request next = mQueue.remove(0);
                if (next.state.compareAndSet(REQUEST_PENDING, REQUEST_RUNNING)) {
                    request = next;
                }
            }
        }
        if (request == null) {
            return;
        }
        final Request decoding = request;
        final Bitmap bitmap = decoding.source.decode(decoding.region,
                Tiles.sampleSizeOf(decoding.key));
        if (bitmap != null && Build.VERSION.SDK_INT >= 24) {
            // Uploaded to the GPU on the render thread now, rather than in the first frame
            // that draws it.
            bitmap.prepareToDraw();
        }
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                onTile(decoding, decoding.region, bitmap);
            }
        });
    }

    @MainThread
    private void onTile(@NonNull Request request, @NonNull Rect region, @Nullable Bitmap bitmap) {
        mReservedPixels -= request.expectedPixels;
        if (mRequests.get(request.key) == request) {
            mRequests.remove(request.key);
        }
        if (bitmap == null) {
            return;
        }
        TilePlan plan = mPlan;
        if (request.generation != mGeneration || plan == null || !plan.wants(request.key)) {
            bitmap.recycle();
            return;
        }
        Tile tile = new Tile(region, Tiles.sampleSizeOf(request.key), bitmap);
        mTiles.put(request.key, tile);
        mTilePixels += tile.pixels();
        notePeak();
        invalidate();
    }

    private void notePeak() {
        mPeakPixels = Math.max(mPeakPixels, getHeldPixels());
    }

    @Override
    public void computeScroll() {
        super.computeScroll();
        if (mScroller.computeScrollOffset()) {
            mViewport.moveTo(-mScroller.getCurrX(), -mScroller.getCurrY());
            ViewCompat.postInvalidateOnAnimation(this);
        }
    }

    /** A single tap, which also reaches accessibility services as a click. */
    @Override
    public boolean performClick() {
        return super.performClick();
    }

    @Override
    public boolean onTouchEvent(@NonNull MotionEvent event) {
        if (mOpened == null || !mViewport.isReady()) {
            return super.onTouchEvent(event);
        }
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            mScroller.forceFinished(true);
            if (mZoomAnimator != null) {
                mZoomAnimator.cancel();
            }
            mLastDragTime = 0;
            // A picture that can be panned keeps the drag from a scrolling parent.
            ViewParent parent = getParent();
            if (parent != null && mViewport.canPan()) {
                parent.requestDisallowInterceptTouchEvent(true);
            }
        }
        boolean handled = mPinch.onTouchEvent(event);
        handled |= mGestures.onTouchEvent(event);
        return handled || super.onTouchEvent(event);
    }

    /** Zooms smoothly to a scale, keeping the pixel under a point where it is. */
    @MainThread
    private void animateZoom(float target, final float focusX, final float focusY) {
        if (mZoomAnimator != null) {
            mZoomAnimator.cancel();
        }
        final ValueAnimator animator = ValueAnimator.ofFloat(mViewport.getScale(), target);
        animator.setDuration(DOUBLE_TAP_MILLIS);
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                mViewport.scaleTo((Float) animation.getAnimatedValue(), focusX, focusY);
                invalidate();
            }
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mZoomAnimator == animator) {
                    mZoomTarget = null;
                    invalidate();
                }
            }
        });
        // Where it lands, so that level's tiles are asked for before the ones it passes.
        Viewport landing = mViewport.copy();
        landing.scaleTo(target, focusX, focusY);
        mZoomTarget = landing;
        mZoomAnimator = animator;
        animator.start();
    }

    /** Drags, flings and double taps. */
    private final class GestureListener extends GestureDetector.SimpleOnGestureListener {
        @Override
        public boolean onDown(@NonNull MotionEvent event) {
            return true;
        }

        @Override
        public boolean onScroll(@Nullable MotionEvent down, @NonNull MotionEvent event,
                float distanceX, float distanceY) {
            if (mPinch.isInProgress()) {
                return false;
            }
            mViewport.panBy(-distanceX, -distanceY);
            noteDrag(event, distanceX, distanceY);
            invalidate();
            return true;
        }

        @Override
        public boolean onFling(@Nullable MotionEvent down, @NonNull MotionEvent event,
                float velocityX, float velocityY) {
            boolean wraps = mViewport.wraps();
            mScroller.fling(Math.round(-mViewport.getX()), Math.round(-mViewport.getY()),
                    Math.round(-velocityX), Math.round(-velocityY),
                    wraps ? Integer.MIN_VALUE / 2 : 0,
                    wraps ? Integer.MAX_VALUE / 2 : Math.round(mViewport.panRangeX()),
                    0, Math.round(mViewport.panRangeY()));
            ViewCompat.postInvalidateOnAnimation(LargeImageView.this);
            return true;
        }

        @Override
        public boolean onSingleTapConfirmed(@NonNull MotionEvent event) {
            // A tap is the view's click, for an app that shows and hides its own controls.
            return performClick();
        }

        @Override
        public boolean onDoubleTap(@NonNull MotionEvent event) {
            // In from where the picture opened, and back there from anywhere else, including
            // from further out.
            float start = mViewport.getStartScale();
            float target = Math.abs(mViewport.getScale() - start) < start * 0.05f
                    ? Math.min(mViewport.getMaxScale(), start * DOUBLE_TAP_ZOOM)
                    : start;
            animateZoom(target, event.getX(), event.getY());
            return true;
        }
    }

    /** Pinches, which zoom about the fingers and pan as the fingers move together. */
    private final class PinchListener extends ScaleGestureDetector.SimpleOnScaleGestureListener {
        @Override
        public boolean onScaleBegin(@NonNull ScaleGestureDetector detector) {
            mLastFocusX = detector.getFocusX();
            mLastFocusY = detector.getFocusY();
            return true;
        }

        @Override
        public void onScaleEnd(@NonNull ScaleGestureDetector detector) {
            // The coarser level kept under the screen while the fingers moved can go.
            invalidate();
        }

        @Override
        public boolean onScale(@NonNull ScaleGestureDetector detector) {
            mViewport.panBy(detector.getFocusX() - mLastFocusX,
                    detector.getFocusY() - mLastFocusY);
            mViewport.scaleBy(detector.getScaleFactor(), detector.getFocusX(),
                    detector.getFocusY());
            mLastFocusX = detector.getFocusX();
            mLastFocusY = detector.getFocusY();
            invalidate();
            return true;
        }
    }

    /** A decoded tile. */
    private static final class Tile {
        /** The stored pixels it covers. */
        final Rect region;

        /** How many stored pixels across each of its pixels stands for. */
        final int sampleSize;

        /** Its pixels. */
        final Bitmap bitmap;

        Tile(@NonNull Rect region, int sampleSize, @NonNull Bitmap bitmap) {
            this.region = region;
            this.sampleSize = sampleSize;
            this.bitmap = bitmap;
        }

        @AnyThread
        long pixels() {
            return (long) bitmap.getWidth() * bitmap.getHeight();
        }
    }

    /** Puts the most urgent request first. */
    private static final Comparator<Request> BY_ORDER = new Comparator<Request>() {
        @Override
        public int compare(Request a, Request b) {
            return Integer.compare(a.order, b.order);
        }
    };

    /** A tile on its way. */
    private static final class Request {
        /** Which tile. */
        final long key;

        /** Which picture it is for. */
        final int generation;

        /** The pixels set aside for it. */
        final long expectedPixels;

        /** What it is decoded from. */
        @NonNull
        final RegionSource source;

        /** The stored pixels it covers. */
        @NonNull
        final Rect region;

        /**
         * A {@link RequestState}: pending, running or called off. A worker and the main thread
         * race for it.
         */
        final AtomicInteger state = new AtomicInteger(REQUEST_PENDING);

        /** Where it comes in what the view wants, most urgent first; guarded by the queue. */
        int order;

        Request(long key, int generation, long expectedPixels, @NonNull RegionSource source,
                @NonNull Rect region) {
            this.key = key;
            this.generation = generation;
            this.expectedPixels = expectedPixels;
            this.source = source;
            this.region = region;
        }
    }
}
