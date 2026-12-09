package com.xlythe.view.camera.viewer;

import static com.xlythe.view.camera.ImageViewPlacement.assertPlaced;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.RectF;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.widget.FrameLayout;
import android.widget.ImageView;

import androidx.exifinterface.media.ExifInterface;

import com.xlythe.view.camera.ImageViewPlacement;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Executor;

/**
 * The large-image viewer, over pictures that decode into solid tiles: placing, zooming, panning
 * and, above all, the memory it holds while doing so.
 */
@RunWith(RobolectricTestRunner.class)
public class LargeImageViewTest {
    /** A phone screen. */
    private static final int VIEW_WIDTH = 1080;
    private static final int VIEW_HEIGHT = 2400;

    /** What the tiles may take on a phone's screen: four times its pixels. */
    private static final long TILE_BUDGET_PIXELS = 4L * VIEW_WIDTH * VIEW_HEIGHT;

    /** A full tile's pixels. */
    private static final long TILE_PIXELS = (long) Tiles.TILE_SIZE * Tiles.TILE_SIZE;

    /** A 200 MP picture: 16384 x 12288. */
    private static final int HUGE_WIDTH = 16384;
    private static final int HUGE_HEIGHT = 12288;

    private Activity mActivity;
    private FrameLayout mParent;
    private Canvas mCanvas;
    private int mLoaded;
    private int mFailed;

    @Before
    public void setUp() {
        mActivity = Robolectric.buildActivity(Activity.class).setup().get();
        mParent = new FrameLayout(mActivity);
        mActivity.setContentView(mParent);
        mCanvas = new Canvas(Bitmap.createBitmap(VIEW_WIDTH, VIEW_HEIGHT, Bitmap.Config.ARGB_8888));
        mLoaded = 0;
        mFailed = 0;
    }

    /**
     * A 200 MP picture, zoomed from all the way out to all the way in and panned all over,
     * never has more than the stated budget decoded at once: five times the view's pixels.
     */
    @Test
    public void a200MegapixelPictureStaysWithinTheBudget() {
        FakeRegionSource source = new FakeRegionSource(HUGE_WIDTH, HUGE_HEIGHT, Color.RED);
        LargeImageView view = show(new LargeImageView(mActivity), source,
                ExifInterface.ORIENTATION_NORMAL, null);
        long budget = 5L * VIEW_WIDTH * VIEW_HEIGHT;
        assertEquals(budget, view.getBudgetPixels());
        assertEquals(1, mLoaded);

        // The low-resolution copy is no larger than the view.
        FakeRegionSource.Decode base = source.decodes().get(0);
        assertEquals(16, base.sampleSize);
        assertEquals(HUGE_WIDTH, base.region.width());

        Viewport viewport = view.mViewport;
        Random random = new Random(1);
        float scale = viewport.getMinScale();
        while (scale <= viewport.getMaxScale()) {
            viewport.scaleTo(scale, VIEW_WIDTH / 2f, VIEW_HEIGHT / 2f);
            for (int i = 0; i < 4; i++) {
                viewport.moveTo(-random.nextFloat() * viewport.panRangeX(),
                        -random.nextFloat() * viewport.panRangeY());
                settle(view, source);
                assertTrue("Holding " + source.livePixels() + " at scale " + scale,
                        source.livePixels() <= budget);
                // Tiles at the detail the scale needs, or one level coarser when that will not
                // fit, are what was asked for last.
                if (Tiles.sampleSize(scale) < 16) {
                    int asked = source.decodes().get(source.decodeCount() - 1).sampleSize;
                    assertTrue("Asked for 1/" + asked + " at scale " + scale,
                            asked == Tiles.sampleSize(scale)
                                    || asked == 2 * Tiles.sampleSize(scale));
                    assertTrue(view.getTileCount() > 0);
                }
            }
            scale *= 1.37f;
        }
        assertTrue(source.peakLivePixels() <= budget);
        assertTrue(view.getPeakPixels() <= budget);
        // It did hold tiles, rather than staying within the budget by showing nothing.
        assertTrue(source.peakLivePixels() > budget / 4);
        // Every tile it let go of, called off, fetched ahead or thrown out, it recycled: what it
        // holds is all that is live.
        assertEquals(view.getHeldPixels(), source.livePixels());
    }

    /**
     * At its sharpest the view decodes what is on screen at full detail, and as much of the ring
     * around it as the budget leaves room for.
     */
    @Test
    public void zoomedAllTheWayInTheScreenAndTheRingAroundItAreDecoded() {
        FakeRegionSource source = new FakeRegionSource(HUGE_WIDTH, HUGE_HEIGHT, Color.RED);
        LargeImageView view = show(new LargeImageView(mActivity), source,
                ExifInterface.ORIENTATION_NORMAL, null);
        view.mViewport.scaleTo(1f, VIEW_WIDTH / 2f, VIEW_HEIGHT / 2f);
        settle(view, source);

        List<FakeRegionSource.Decode> decodes = source.decodes();
        FakeRegionSource.Decode last = decodes.get(decodes.size() - 1);
        assertEquals(1, last.sampleSize);
        // The screen at 1:1 is 1080 x 2400, which takes 3 x 5 tiles, or 4 x 6 off the grid; the
        // tiles may take four times the screen, about 39 tiles, the rest of them the ring.
        assertEquals(0, view.getMissingTileCount());
        long budget = TILE_BUDGET_PIXELS;
        assertTrue(view.getTileCount(1) > 24);
        assertTrue(view.getTileCount(1) <= budget / TILE_PIXELS);
        assertTrue(source.peakLivePixels() <= 5L * VIEW_WIDTH * VIEW_HEIGHT);
        // Some of what it holds is off screen, fetched ahead.
        int ahead = 0;
        for (long key : view.getPlan().keys) {
            if (view.getPlan().priorityOf(key) == TilePlan.AHEAD && view.hasTile(key)) {
                ahead++;
            }
        }
        assertTrue(ahead > 0);
    }

    /**
     * Panned by a tile, the column that comes on screen was fetched ahead, so it shows sharp in
     * the first frame, before anything new has been decoded.
     */
    @Test
    public void aPanShowsTilesThatLandedAhead() {
        FakeRegionSource source = new FakeRegionSource(HUGE_WIDTH, HUGE_HEIGHT, Color.RED);
        LargeImageView view = show(new LargeImageView(mActivity), source,
                ExifInterface.ORIENTATION_NORMAL, null);
        view.mViewport.scaleTo(1f, VIEW_WIDTH / 2f, VIEW_HEIGHT / 2f);
        settle(view, source);
        assertEquals(0, view.getMissingTileCount());

        int decodes = source.decodeCount();
        view.mViewport.panBy(-Tiles.TILE_SIZE, 0);
        view.draw(mCanvas);
        assertEquals(0, view.getMissingTileCount());
        // What it decodes next is at full detail: the ring the pan has moved on to.
        idle();
        for (FakeRegionSource.Decode decode : source.decodes().subList(decodes,
                source.decodeCount())) {
            assertEquals(1, decode.sampleSize);
        }
        settle(view, source);
        // And back the other way, onto the ring that has landed behind it.
        view.mViewport.panBy(Tiles.TILE_SIZE, 0);
        view.draw(mCanvas);
        assertEquals(0, view.getMissingTileCount());
        settle(view, source);
        assertTrue(source.peakLivePixels() <= 5L * VIEW_WIDTH * VIEW_HEIGHT);
    }

    /**
     * Dragged quickly, the tiles fetched first lie the way the drag goes; what was asked for and
     * is left behind is called off, and its memory given back.
     */
    @Test
    public void prefetchesThatFallBehindAreCalledOff() {
        FakeRegionSource source = new FakeRegionSource(HUGE_WIDTH, HUGE_HEIGHT, Color.RED);
        LargeImageView view = show(new LargeImageView(mActivity), source,
                ExifInterface.ORIENTATION_NORMAL, null);
        Viewport viewport = view.mViewport;
        viewport.scaleTo(1f, VIEW_WIDTH / 2f, VIEW_HEIGHT / 2f);
        settle(view, source);
        Deferred deferred = new Deferred();
        view.setExecutor(deferred);

        // A finger moving left at a screen a second: the window moves right over the picture.
        long now = SystemClock.uptimeMillis();
        view.onTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 900, 1200, 0));
        for (int step = 1; step <= 5; step++) {
            view.onTouchEvent(MotionEvent.obtain(now, now + step * 16L,
                    MotionEvent.ACTION_MOVE, 900 - step * 30, 1200, 0));
        }
        view.draw(mCanvas);
        TilePlan plan = view.getPlan();
        long firstAhead = -1;
        for (long key : plan.keys) {
            if (plan.priorityOf(key) == TilePlan.AHEAD) {
                firstAhead = key;
                break;
            }
        }
        // Right of the screen's middle column.
        double[] window = viewport.window();
        double middle = (window[0] + window[2]) / 2;
        assertTrue(Tiles.region(firstAhead, HUGE_WIDTH, HUGE_HEIGHT).left > middle);
        List<Long> asked = new ArrayList<>();
        for (long key : plan.keys) {
            if (view.isRequested(key)) {
                asked.add(key);
            }
        }
        assertTrue(asked.size() > 0);

        // Far off to the other side, everything asked for is behind, and called off.
        viewport.moveTo(0, 0);
        view.draw(mCanvas);
        for (long key : asked) {
            if (!view.getPlan().wants(key)) {
                assertFalse(view.isRequested(key));
            }
        }
        assertTrue(view.getHeldPixels() <= view.getBudgetPixels());
        deferred.runAll();
        idle();
        view.setExecutor(Runnable::run);
        settle(view, source);
        assertEquals(0, view.getMissingTileCount());
        assertTrue(source.peakLivePixels() <= 5L * VIEW_WIDTH * VIEW_HEIGHT);
    }

    /** A double tap's zoom asks for the level it lands on before anything else. */
    @Test
    public void aDoubleTapFetchesWhereItLandsFirst() {
        FakeRegionSource source = new FakeRegionSource(8000, 6000, Color.RED);
        LargeImageView view = show(new LargeImageView(mActivity), source,
                ExifInterface.ORIENTATION_NORMAL, null);
        view.setExecutor(new Deferred());
        float min = view.mViewport.getMinScale();
        doubleTap(view, 540, 1200);
        view.draw(mCanvas);

        TilePlan plan = view.getPlan();
        int landing = Tiles.sampleSize(min * 3);
        assertTrue(landing < plan.sampleSize);
        assertEquals(landing, Tiles.sampleSizeOf(plan.keys.get(0)));
        assertTrue(plan.isOnScreen(plan.keys.get(0)));
    }

    /**
     * Leaving the window lets go of the file and the tiles but keeps the low-resolution copy, so
     * a view a list scrolls back into sight draws its picture on its first frame, before the file
     * has opened again.
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void detachingKeepsOnlyTheLowResolutionCopy() {
        FakeRegionSource source = new FakeRegionSource(HUGE_WIDTH, HUGE_HEIGHT, Color.RED);
        LargeImageView view = show(new LargeImageView(mActivity), source,
                ExifInterface.ORIENTATION_NORMAL, null);
        view.mViewport.scaleTo(0.5f, 0, 0);
        settle(view, source);
        assertTrue(view.getTileCount() > 0);
        Bitmap base = view.getBase();
        long basePixels = (long) base.getWidth() * base.getHeight();
        float scale = view.mViewport.getScale();

        mParent.removeView(view);
        idle();
        assertTrue(source.isClosed());
        assertEquals(0, view.getTileCount());
        assertEquals(basePixels, view.getHeldPixels());
        assertEquals(basePixels, source.livePixels());

        // Back in the window, its first frame draws the copy, before the file opens again.
        FakeRegionSource reopened = new FakeRegionSource(HUGE_WIDTH, HUGE_HEIGHT, Color.RED);
        view.setOpener((context, location) ->
                new ImageSources.Opened(reopened, ExifInterface.ORIENTATION_NORMAL, null));
        mParent.addView(view, new FrameLayout.LayoutParams(VIEW_WIDTH, VIEW_HEIGHT));
        assertEquals(Color.RED, drawnColor(view));
        assertEquals(0, reopened.decodeCount());

        // Opened again, it asks only for tiles, where the picture was left.
        idle();
        settle(view, reopened);
        assertSame(base, view.getBase());
        assertEquals(scale, view.mViewport.getScale(), 0f);
        assertTrue(view.getTileCount() > 0);
        for (FakeRegionSource.Decode decode : reopened.decodes()) {
            assertTrue("Decoded the whole picture again",
                    decode.region.width() < HUGE_WIDTH || decode.region.height() < HUGE_HEIGHT);
        }
        // Reported once, not again for the same picture.
        assertEquals(1, mLoaded);
    }

    /**
     * A view given a new picture while it is away, as a list rebinds a view it keeps aside, lets
     * go of the old copy at once and never draws the old picture when it comes back.
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void aViewGivenANewPictureWhileAwayNeverDrawsTheOldOne() {
        FakeRegionSource first = new FakeRegionSource(4000, 3000, Color.RED);
        LargeImageView view = show(new LargeImageView(mActivity), first,
                ExifInterface.ORIENTATION_NORMAL, null);
        Bitmap base = view.getBase();
        mParent.removeView(view);
        idle();

        FakeRegionSource second = new FakeRegionSource(4000, 3000, Color.BLUE);
        view.setOpener((context, location) ->
                new ImageSources.Opened(second, ExifInterface.ORIENTATION_NORMAL, null));
        view.setFile(new File("second.jpg"));
        assertTrue(base.isRecycled());
        assertEquals(0, view.getHeldPixels());
        assertEquals(0, first.livePixels());

        mParent.addView(view, new FrameLayout.LayoutParams(VIEW_WIDTH, VIEW_HEIGHT));
        assertEquals(Color.TRANSPARENT, drawnColor(view));
        idle();
        settle(view, second);
        assertEquals(Color.BLUE, drawnColor(view));
        assertEquals(2, mLoaded);
    }

    /** A picture taken away while its view is detached takes its copy with it. */
    @Test
    public void clearingADetachedViewLetsGoOfItsCopy() {
        FakeRegionSource source = new FakeRegionSource(4000, 3000, Color.RED);
        LargeImageView view = show(new LargeImageView(mActivity), source,
                ExifInterface.ORIENTATION_NORMAL, null);
        Bitmap base = view.getBase();
        mParent.removeView(view);
        idle();
        assertFalse(base.isRecycled());

        view.setFile(null);
        assertTrue(base.isRecycled());
        assertEquals(0, view.getHeldPixels());
        assertEquals(0, source.livePixels());
    }

    /** Nothing a picture leaves running holds on to a view that is dropped, nor so to its copy. */
    @Test
    public void aDroppedViewCanBeCollected() {
        FakeRegionSource source = new FakeRegionSource(4000, 3000, Color.RED);
        WeakReference<LargeImageView> dropped = dropAfterShowing(source);
        for (int i = 0; i < 50 && dropped.get() != null; i++) {
            System.gc();
            System.runFinalization();
            idle();
        }
        assertNull(dropped.get());
    }

    /** Shows a picture in a view, takes the view out of the window, and lets go of it. */
    private WeakReference<LargeImageView> dropAfterShowing(FakeRegionSource source) {
        LargeImageView view = show(new LargeImageView(mActivity), source,
                ExifInterface.ORIENTATION_NORMAL, null);
        mParent.removeView(view);
        idle();
        return new WeakReference<>(view);
    }

    /** The colour a view draws at its centre. */
    private static int drawnColor(LargeImageView view) {
        Bitmap frame = Bitmap.createBitmap(VIEW_WIDTH, VIEW_HEIGHT, Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(frame));
        int color = frame.getPixel(VIEW_WIDTH / 2, VIEW_HEIGHT / 2);
        frame.recycle();
        return color;
    }

    /** A new picture throws out the old one's tiles, and late tiles for it are dropped. */
    @Test
    public void aNewPictureReplacesTheOld() {
        FakeRegionSource first = new FakeRegionSource(HUGE_WIDTH, HUGE_HEIGHT, Color.RED);
        final FakeRegionSource second = new FakeRegionSource(4000, 3000, Color.BLUE);
        LargeImageView view = show(new LargeImageView(mActivity), first,
                ExifInterface.ORIENTATION_NORMAL, null);
        view.mViewport.scaleTo(0.5f, 0, 0);
        settle(view, first);

        view.setOpener((context, location) ->
                new ImageSources.Opened(second, ExifInterface.ORIENTATION_NORMAL, null));
        view.setFile(new File("second.jpg"));
        idle();
        assertEquals(0, first.livePixels());
        assertTrue(first.isClosed());
        assertTrue(second.livePixels() > 0);
        assertEquals(2, mLoaded);
        // The same picture again changes nothing.
        int decodes = second.decodeCount();
        view.setFile(new File("second.jpg"));
        idle();
        assertEquals(decodes, second.decodeCount());

        view.setFile(null);
        idle();
        assertEquals(0, second.livePixels());
    }

    /** A picture that cannot be opened, or whose copy cannot be decoded, is reported. */
    @Test
    public void reportsAFailure() {
        LargeImageView view = new LargeImageView(mActivity);
        view.setExecutor(Runnable::run);
        view.setImageLoadListener(listener());
        view.setOpener((context, location) -> {
            throw new IOException("Not a picture");
        });
        attach(view);
        view.setFile(new File("missing.jpg"));
        idle();
        assertEquals(1, mFailed);
        assertEquals(0, mLoaded);

        FakeRegionSource broken = new FakeRegionSource(100, 100, Color.RED);
        broken.setFailing(true);
        view.setOpener((context, location) ->
                new ImageSources.Opened(broken, ExifInterface.ORIENTATION_NORMAL, null));
        view.setFile(new File("broken.jpg"));
        idle();
        assertEquals(2, mFailed);
    }

    /** A picture turned a quarter is laid out turned: tall rather than wide. */
    @Test
    public void respectsTheOrientation() {
        FakeRegionSource source = new FakeRegionSource(4000, 1000, Color.RED);
        LargeImageView view = show(new LargeImageView(mActivity), source,
                ExifInterface.ORIENTATION_ROTATE_90, null);

        // Upright it is 1000 x 4000, so it fits by its height.
        assertEquals((float) VIEW_HEIGHT / 4000, view.mViewport.getScale(), 1e-4f);
        view.mViewport.scaleTo(1f, 0, 0);
        settle(view, source);
        // The top-left of the view shows the upright top-left, which was stored at the
        // bottom-left: its tiles are at the stored picture's left, and its last rows.
        boolean bottomLeft = false;
        for (FakeRegionSource.Decode decode : source.decodes()) {
            if (decode.sampleSize == 1 && decode.region.left == 0 && decode.region.bottom == 1000) {
                bottomLeft = true;
            }
        }
        assertTrue(bottomLeft);
    }

    /** Drags pan, pinches zoom, flings carry on, double taps zoom in and back out. */
    @Test
    public void gesturesMoveThePicture() {
        FakeRegionSource source = new FakeRegionSource(8000, 6000, Color.RED);
        LargeImageView view = show(new LargeImageView(mActivity), source,
                ExifInterface.ORIENTATION_NORMAL, null);
        Viewport viewport = view.mViewport;
        float min = viewport.getMinScale();

        // Pinch out about the middle.
        pinch(view, 400, 600);
        assertTrue(viewport.getScale() > min * 1.3f);

        // Drag left: the picture follows the finger.
        float x = viewport.getX();
        drag(view, 600, 1200, 300, 1200);
        assertTrue(viewport.getX() < x);

        // Fling back the other way: it carries on after the finger lifts.
        x = viewport.getX();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        fling(view);
        float lifted = viewport.getX();
        assertTrue(lifted > x);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
        view.computeScroll();
        assertTrue(viewport.getX() > lifted);

        // Double tap zooms back out from anywhere but all the way out...
        doubleTap(view, 540, 1200);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals(min, viewport.getScale(), 1e-4f);
        // ...and in from there.
        doubleTap(view, 540, 1200);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals(min * 3, viewport.getScale(), 1e-3f);
    }

    /**
     * Asked to fill the view, a picture opens cropped to it as a camera preview is, then pinches
     * out until all of it shows, and a double tap zooms in from where it opened and back there.
     */
    @Test
    public void opensFillingTheViewWhenAsked() {
        FakeRegionSource source = new FakeRegionSource(4000, 3000, Color.RED);
        LargeImageView view = new LargeImageView(mActivity);
        view.setScaleType(ImageView.ScaleType.CENTER_CROP);
        assertEquals(ImageView.ScaleType.CENTER_CROP, view.getScaleType());
        show(view, source, ExifInterface.ORIENTATION_NORMAL, null);
        Viewport viewport = view.mViewport;
        float fill = (float) VIEW_HEIGHT / 3000;
        float fit = (float) VIEW_WIDTH / 4000;

        assertEquals(fill, viewport.getScale(), 1e-4f);
        assertEquals((VIEW_WIDTH - 4000 * fill) / 2, viewport.getX(), 0.5f);
        assertEquals(0, viewport.getY(), 0.5f);
        assertEquals(fit, viewport.getMinScale(), 1e-4f);

        doubleTap(view, 540, 1200);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals(fill * 3, viewport.getScale(), 1e-3f);
        doubleTap(view, 540, 1200);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals(fill, viewport.getScale(), 1e-3f);

        // Pinched in, it goes past where it opened to the whole picture, and no further.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        pinch(view, 900, 100);
        pinch(view, 900, 100);
        assertEquals(fit, viewport.getScale(), 1e-4f);
        // A double tap from there goes back to where it opened.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        doubleTap(view, 540, 1200);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals(fill, viewport.getScale(), 1e-3f);
    }

    /** Changing how a picture opens places the one showing again. */
    @Test
    public void choosingToFillPlacesAShowingPictureAgain() {
        FakeRegionSource source = new FakeRegionSource(4000, 3000, Color.RED);
        LargeImageView view = show(new LargeImageView(mActivity), source,
                ExifInterface.ORIENTATION_NORMAL, null);
        assertEquals(ImageView.ScaleType.FIT_CENTER, view.getScaleType());
        assertEquals((float) VIEW_WIDTH / 4000, view.mViewport.getScale(), 1e-4f);

        view.setScaleType(ImageView.ScaleType.CENTER_CROP);
        assertEquals((float) VIEW_HEIGHT / 3000, view.mViewport.getScale(), 1e-4f);
        view.mViewport.scaleTo(2f, 0, 0);
        // Asking again for what it already does leaves the picture where the person put it.
        view.setScaleType(ImageView.ScaleType.CENTER_CROP);
        assertEquals(2f, view.mViewport.getScale(), 1e-4f);
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        assertEquals((float) VIEW_WIDTH / 4000, view.mViewport.getScale(), 1e-4f);
    }

    /**
     * Each scale type opens a picture exactly where ImageView puts one of the same size: larger
     * than the view, smaller than it, and an odd size whose centring ImageView rounds.
     */
    @Test
    public void opensWhereImageViewPlacesEachScaleType() {
        for (ImageView.ScaleType type : ImageView.ScaleType.values()) {
            for (int[] size : new int[][] {{4000, 3000}, {400, 300}, {1001, 333}}) {
                LargeImageView view = new LargeImageView(mActivity);
                view.setScaleType(type);
                show(view, new FakeRegionSource(size[0], size[1], Color.RED),
                        ExifInterface.ORIENTATION_NORMAL, null);
                assertPlaced(type + " " + size[0] + "x" + size[1],
                        ImageViewPlacement.of(type, size[0], size[1], VIEW_WIDTH, VIEW_HEIGHT),
                        placed(view.mViewport, size[0], size[1]), 1e-2f);
                mParent.removeView(view);
            }
        }
    }

    /** A picture its Exif turns a quarter is placed by its upright size. */
    @Test
    public void aTurnedPictureIsPlacedUpright() {
        for (ImageView.ScaleType type : ImageView.ScaleType.values()) {
            LargeImageView view = new LargeImageView(mActivity);
            view.setScaleType(type);
            show(view, new FakeRegionSource(4000, 3000, Color.RED),
                    ExifInterface.ORIENTATION_ROTATE_90, null);
            assertPlaced(type + " turned", ImageViewPlacement.of(type, 3000, 4000, VIEW_WIDTH,
                    VIEW_HEIGHT), placed(view.mViewport, 3000, 4000), 1e-2f);
            mParent.removeView(view);
        }
    }

    /**
     * Where it opens sets how far it zooms: out until all of it shows, unless it opened smaller
     * than that, and in four times past where it opened, or to two screen pixels a picture
     * pixel.
     */
    @Test
    public void theZoomLimitsFollowFromWhereItOpens() {
        // 400 x 300 fits 1080 wide at 2.7, so CENTER, CENTER_INSIDE and MATRIX open smaller.
        for (ImageView.ScaleType type : ImageView.ScaleType.values()) {
            LargeImageView view = new LargeImageView(mActivity);
            view.setScaleType(type);
            show(view, new FakeRegionSource(400, 300, Color.RED),
                    ExifInterface.ORIENTATION_NORMAL, null);
            RectF expected = ImageViewPlacement.of(type, 400, 300, VIEW_WIDTH, VIEW_HEIGHT);
            float start = Math.max(expected.width() / 400, expected.height() / 300);
            float fit = type == ImageView.ScaleType.FIT_XY ? start : VIEW_WIDTH / 400f;
            Viewport viewport = view.mViewport;
            assertEquals(type.toString(), start, viewport.getStartScale(), 1e-4f);
            assertEquals(type.toString(), Math.min(fit, start), viewport.getMinScale(), 1e-4f);
            assertEquals(type.toString(), Math.max(start * Viewport.MAX_ZOOM,
                    Viewport.MAX_PIXEL_SCALE), viewport.getMaxScale(), 1e-4f);
            mParent.removeView(view);
        }
    }

    /**
     * Pinched out smaller than the view, a picture rests where its scale type aligns it: the top
     * left for MATRIX, the middle on whole pixels for CENTER, the bottom right for FIT_END.
     */
    @Test
    public void zoomedOutItRestsWhereTheScaleTypeAlignsIt() {
        float fit = (float) VIEW_WIDTH / 4000;
        float shown = 3000 * fit;
        float[][] expected = {{0, 0}, {0, Math.round((VIEW_HEIGHT - shown) / 2)},
                {0, VIEW_HEIGHT - shown}};
        ImageView.ScaleType[] types = {ImageView.ScaleType.MATRIX, ImageView.ScaleType.CENTER,
                ImageView.ScaleType.FIT_END};
        for (int i = 0; i < types.length; i++) {
            LargeImageView view = new LargeImageView(mActivity);
            view.setScaleType(types[i]);
            show(view, new FakeRegionSource(4000, 3000, Color.RED),
                    ExifInterface.ORIENTATION_NORMAL, null);
            Viewport viewport = view.mViewport;
            viewport.scaleTo(fit * 2, VIEW_WIDTH / 2f, VIEW_HEIGHT / 2f);
            viewport.scaleTo(fit, VIEW_WIDTH / 2f, VIEW_HEIGHT / 2f);
            assertEquals(types[i].toString(), fit, viewport.getScale(), 1e-5f);
            assertEquals(types[i].toString(), expected[i][0], viewport.getX(), 1e-2f);
            assertEquals(types[i].toString(), expected[i][1], viewport.getY(), 1e-2f);
            mParent.removeView(view);
        }
    }

    /**
     * Stretched over the view by FIT_XY, a picture keeps its stretch as it zooms, and the tiles
     * asked for are the part of it on screen.
     */
    @Test
    public void aStretchedPictureZoomsStretched() {
        FakeRegionSource source = new FakeRegionSource(4000, 3000, Color.RED);
        LargeImageView view = new LargeImageView(mActivity);
        view.setScaleType(ImageView.ScaleType.FIT_XY);
        show(view, source, ExifInterface.ORIENTATION_NORMAL, null);
        Viewport viewport = view.mViewport;
        assertEquals((float) VIEW_WIDTH / 4000, viewport.getScaleX(), 1e-5f);
        assertEquals((float) VIEW_HEIGHT / 3000, viewport.getScaleY(), 1e-5f);
        assertArrayEquals(new double[] {0, 0, 4000, 3000}, viewport.visible(0), 1e-2);

        viewport.scaleTo(viewport.getScale() * 2, 0, 0);
        assertEquals((float) VIEW_WIDTH / 2000, viewport.getScaleX(), 1e-5f);
        assertEquals((float) VIEW_HEIGHT / 1500, viewport.getScaleY(), 1e-5f);
        // From the top left corner, half of each side shows.
        assertArrayEquals(new double[] {0, 0, 2000, 1500}, viewport.visible(0), 1e-2);
        settle(view, source);
        assertTrue(view.getTileCount() > 0);
    }

    /** A single tap is the view's click. */
    @Test
    public void aTapClicks() {
        FakeRegionSource source = new FakeRegionSource(800, 600, Color.RED);
        LargeImageView view = show(new LargeImageView(mActivity), source,
                ExifInterface.ORIENTATION_NORMAL, null);
        int[] clicks = {0};
        view.setOnClickListener(v -> clicks[0]++);
        long now = SystemClock.uptimeMillis();
        view.onTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10, 10, 0));
        view.onTouchEvent(MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, 10, 10, 0));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals(1, clicks[0]);
    }

    /** Before a picture opens, touches are left to the view's ordinary handling. */
    @Test
    public void touchesBeforeAPictureAreIgnored() {
        LargeImageView view = new LargeImageView(mActivity);
        long now = SystemClock.uptimeMillis();
        assertFalse(view.onTouchEvent(
                MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10, 10, 0)));
    }

    /** A panorama fills the height, opens where it says to and wraps round. */
    @Test
    public void aPanoramaWrapsRound() {
        GPano gpano = GPanoTest.parse(GPanoTest.SWEEP_PANORAMA_XMP, 3032, 532);
        FakeRegionSource source = new FakeRegionSource(3032, 532, Color.RED);
        PanoramaView view = (PanoramaView) show(new PanoramaView(mActivity), source,
                ExifInterface.ORIENTATION_NORMAL, gpano);
        Viewport viewport = view.mViewport;

        assertTrue(viewport.wraps());
        assertEquals((float) VIEW_HEIGHT / 532, viewport.getScale(), 1e-4f);
        // Heading 2 against a middle at 1.599: just right of the picture's middle.
        float centre = (float) ((2 - 1.599 + 180) / 360 * 3032);
        assertEquals(VIEW_WIDTH / 2f, viewport.getX() + centre * viewport.getScale(), 0.5f);
        // The whole strip fits in the budget, so it is the low-resolution copy itself.
        assertEquals(1, source.decodes().get(0).sampleSize);

        // Dragged past its end, the start follows on.
        for (int i = 0; i < 20; i++) {
            drag(view, 900, 1200, 100, 1200);
        }
        assertTrue(viewport.getX() <= 0 && viewport.getX() > -viewport.scaledWidth());
        settle(view, source);
    }

    /**
     * A panorama is a strip to pan along whatever the scale type, which would shrink a long one
     * to a sliver: it opens filling the view from top to bottom.
     */
    @Test
    public void aPanoramaIgnoresTheScaleType() {
        for (ImageView.ScaleType type : ImageView.ScaleType.values()) {
            PanoramaView view = new PanoramaView(mActivity);
            view.setScaleType(type);
            show(view, new FakeRegionSource(3032, 532, Color.RED),
                    ExifInterface.ORIENTATION_NORMAL, null);
            assertEquals(type.toString(), (float) VIEW_HEIGHT / 532, view.mViewport.getScale(),
                    1e-4f);
            assertEquals(type.toString(), VIEW_WIDTH / 2f,
                    view.mViewport.getX() + 1516 * view.mViewport.getScale(), 0.5f);
            mParent.removeView(view);
        }
    }

    /** A panorama that does not go all the way round, or says nothing, has ends. */
    @Test
    public void aPartialPanoramaHasEnds() {
        GPano partial = GPanoTest.parse(GPanoTest.xmp("CroppedAreaImageWidthPixels=\"1000\" "
                + "FullPanoWidthPixels=\"4000\" FullPanoHeightPixels=\"2000\" "
                + "InitialViewHeadingDegrees=\"170\""), 1000, 300);
        FakeRegionSource source = new FakeRegionSource(1000, 300, Color.RED);
        PanoramaView view = (PanoramaView) show(new PanoramaView(mActivity), source,
                ExifInterface.ORIENTATION_NORMAL, partial);
        assertFalse(view.mViewport.wraps());
        // The heading it asks to open at is off the picture, so it opens at the middle.
        assertEquals(VIEW_WIDTH / 2f,
                view.mViewport.getX() + 500 * view.mViewport.getScale(), 0.5f);

        PanoramaView plain = (PanoramaView) show(new PanoramaView(mActivity),
                new FakeRegionSource(1000, 300, Color.RED), ExifInterface.ORIENTATION_NORMAL,
                null);
        assertFalse(plain.mViewport.wraps());
    }

    /** Where the viewport has put a picture of a size, in view pixels. */
    private static RectF placed(Viewport viewport, int width, int height) {
        return new RectF(viewport.getX(), viewport.getY(),
                viewport.getX() + width * viewport.getScaleX(),
                viewport.getY() + height * viewport.getScaleY());
    }

    /** Holds work until told to run it, so what is asked for stays waiting. */
    private static final class Deferred implements Executor {
        /** The work, in the order it came. */
        private final List<Runnable> mWork = new ArrayList<>();

        @Override
        public void execute(Runnable runnable) {
            mWork.add(runnable);
        }

        void runAll() {
            while (!mWork.isEmpty()) {
                mWork.remove(0).run();
            }
        }
    }

    /** Puts a view on screen at a phone's size, showing a source. */
    private LargeImageView show(LargeImageView view, FakeRegionSource source, int orientation,
            GPano gpano) {
        view.setExecutor(Runnable::run);
        view.setImageLoadListener(listener());
        view.setOpener((context, location) ->
                new ImageSources.Opened(source, orientation, gpano));
        attach(view);
        view.setFile(new File("picture.jpg"));
        idle();
        settle(view, source);
        return view;
    }

    private void attach(LargeImageView view) {
        mParent.addView(view, new FrameLayout.LayoutParams(VIEW_WIDTH, VIEW_HEIGHT));
        idle();
        view.measure(exactly(VIEW_WIDTH), exactly(VIEW_HEIGHT));
        view.layout(0, 0, VIEW_WIDTH, VIEW_HEIGHT);
    }

    private static int exactly(int size) {
        return android.view.View.MeasureSpec.makeMeasureSpec(size,
                android.view.View.MeasureSpec.EXACTLY);
    }

    /** Draws and lets decodes land until nothing more is asked for. */
    private void settle(LargeImageView view, FakeRegionSource source) {
        int decodes = -1;
        for (int i = 0; i < 100 && decodes != source.decodeCount(); i++) {
            decodes = source.decodeCount();
            view.draw(mCanvas);
            idle();
        }
    }

    private ImageLoadListener listener() {
        return new ImageLoadListener() {
            @Override
            public void onImageLoaded() {
                mLoaded++;
            }

            @Override
            public void onImageFailed() {
                mFailed++;
            }
        };
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static void drag(LargeImageView view, float fromX, float fromY, float toX,
            float toY) {
        long now = SystemClock.uptimeMillis();
        view.onTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, fromX, fromY, 0));
        for (int step = 1; step <= 10; step++) {
            float x = fromX + (toX - fromX) * step / 10;
            float y = fromY + (toY - fromY) * step / 10;
            view.onTouchEvent(MotionEvent.obtain(now, now + step * 100L, MotionEvent.ACTION_MOVE,
                    x, y, 0));
        }
        view.onTouchEvent(MotionEvent.obtain(now, now + 1100, MotionEvent.ACTION_UP, toX, toY,
                0));
    }

    private static void fling(LargeImageView view) {
        long now = SystemClock.uptimeMillis();
        // Short and quick: 90 pixels in 15 milliseconds, rightward.
        view.onTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 300, 1200, 0));
        for (int step = 1; step <= 3; step++) {
            view.onTouchEvent(MotionEvent.obtain(now, now + step * 5L,
                    MotionEvent.ACTION_MOVE, 300 + step * 30, 1200, 0));
        }
        view.onTouchEvent(MotionEvent.obtain(now, now + 16, MotionEvent.ACTION_UP, 390, 1200, 0));
    }

    private static void doubleTap(LargeImageView view, float x, float y) {
        long now = SystemClock.uptimeMillis();
        view.onTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0));
        view.onTouchEvent(MotionEvent.obtain(now, now + 30, MotionEvent.ACTION_UP, x, y, 0));
        view.onTouchEvent(MotionEvent.obtain(now + 80, now + 80, MotionEvent.ACTION_DOWN, x, y,
                0));
        view.onTouchEvent(MotionEvent.obtain(now + 80, now + 110, MotionEvent.ACTION_UP, x, y,
                0));
    }

    /** Two fingers moving apart about the middle of the view. */
    static void pinch(android.view.View view, float fromSpan, float toSpan) {
        long now = SystemClock.uptimeMillis();
        float cx = 540;
        float cy = 1200;
        MotionEvent.PointerProperties[] properties = {property(0), property(1)};
        view.onTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 1,
                properties, coords(cx - fromSpan / 2, cy), 0, 0, 1, 1, 0, 0, 0, 0));
        view.onTouchEvent(MotionEvent.obtain(now, now + 10,
                MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                2, properties, coords2(cx, cy, fromSpan), 0, 0, 1, 1, 0, 0, 0, 0));
        for (int step = 1; step <= 10; step++) {
            float span = fromSpan + (toSpan - fromSpan) * step / 10;
            view.onTouchEvent(MotionEvent.obtain(now, now + 10 + step * 20L,
                    MotionEvent.ACTION_MOVE, 2, properties, coords2(cx, cy, span), 0, 0, 1, 1,
                    0, 0, 0, 0));
        }
        view.onTouchEvent(MotionEvent.obtain(now, now + 250,
                MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2,
                properties, coords2(cx, cy, toSpan), 0, 0, 1, 1, 0, 0, 0, 0));
        view.onTouchEvent(MotionEvent.obtain(now, now + 260, MotionEvent.ACTION_UP, 1,
                properties, coords(cx - toSpan / 2, cy), 0, 0, 1, 1, 0, 0, 0, 0));
    }

    private static MotionEvent.PointerProperties property(int id) {
        MotionEvent.PointerProperties property = new MotionEvent.PointerProperties();
        property.id = id;
        property.toolType = MotionEvent.TOOL_TYPE_FINGER;
        return property;
    }

    private static MotionEvent.PointerCoords[] coords(float x, float y) {
        MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
        coords.x = x;
        coords.y = y;
        coords.pressure = 1;
        coords.size = 1;
        return new MotionEvent.PointerCoords[] {coords, coords};
    }

    private static MotionEvent.PointerCoords[] coords2(float cx, float cy, float span) {
        MotionEvent.PointerCoords left = new MotionEvent.PointerCoords();
        left.x = cx - span / 2;
        left.y = cy;
        left.pressure = 1;
        left.size = 1;
        MotionEvent.PointerCoords right = new MotionEvent.PointerCoords();
        right.x = cx + span / 2;
        right.y = cy;
        right.pressure = 1;
        right.size = 1;
        return new MotionEvent.PointerCoords[] {left, right};
    }
}
