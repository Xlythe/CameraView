package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.content.ClipData;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PointF;
import android.net.Uri;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.SystemClock;
import android.view.DragEvent;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.DragEventBuilder;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowWindowManagerGlobal;

import com.xlythe.view.camera.ui.Haptics;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Stickers and text, placed, moved, pinched, flipped, reordered and removed. The view is 400x200
 * over a 800x400 picture, so a mistake in the mapping between them shows.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 37)
public class OverlayViewTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private OverlayView view;
    private final List<List<Overlay>> changes = new ArrayList<>();
    private final List<Overlay> selections = new ArrayList<>();
    /** The haptic feedback the view has performed, in order. */
    private final List<Integer> haptics = new ArrayList<>();

    @Before
    public void setUp() {
        view = new OverlayView(RuntimeEnvironment.getApplication()) {
            @Override
            public boolean performHapticFeedback(int feedbackConstant) {
                haptics.add(feedbackConstant);
                return super.performHapticFeedback(feedbackConstant);
            }
        };
        view.layout(0, 0, 400, 200);
        view.setCanvasSize(800, 400);
        view.setOnOverlayChangedListener(new OverlayView.OnOverlayChangedListener() {
            @Override
            public void onOverlaysChanged(List<Overlay> overlays) {
                changes.add(overlays);
            }

            @Override
            public void onSelectionChanged(Overlay overlay) {
                selections.add(overlay);
            }
        });
    }

    @Test
    public void aStickerIsAddedChosenAndSizedToItsPicture() throws IOException {
        Overlay added = addSticker(ring(200, 100), new PointF(200, 100));
        Overlay shown = view.getOverlays().get(0);
        assertEquals(added.getId(), shown.getId());
        assertEquals(added.getId(), view.getSelectedId());
        assertEquals(200f, shown.getCenterX(), 0f);
        assertEquals("it keeps its picture's proportions", 2f,
                shown.getWidth() / shown.getHeight(), 0.01f);
        assertFalse(view.isAnimated());
    }

    @Test
    public void aStickerIsMovedByDraggingIt() throws IOException {
        addSticker(solid(100, 100, Color.RED), new PointF(200, 200));
        // The sticker's middle is at (100, 100) in the view; drag it 50 right.
        drag(100, 100, 150, 100);
        Overlay moved = view.getOverlays().get(0);
        assertEquals("50 view pixels are 100 of the picture's", 300f, moved.getCenterX(), 1f);
        view.undo();
        assertEquals("the drag is one step", 200f, view.getOverlays().get(0).getCenterX(), 0f);
        view.redo();
        assertEquals(300f, view.getOverlays().get(0).getCenterX(), 1f);
    }

    @Test
    public void whereTheFingerLiftsIsWhereTheStickerStays() throws IOException {
        addSticker(solid(100, 100, Color.RED), new PointF(200, 200));
        view.dispatchTouchEvent(MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 100, 100, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(0, 10, MotionEvent.ACTION_MOVE, 120, 100, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(0, 20, MotionEvent.ACTION_UP, 150, 110, 0));
        Overlay moved = view.getOverlays().get(0);
        assertEquals(300f, moved.getCenterX(), 1f);
        assertEquals(220f, moved.getCenterY(), 1f);
        view.undo();
        assertEquals("still one step", 200f, view.getOverlays().get(0).getCenterX(), 0f);
        int steps = changes.size();
        tap(100, 100);
        assertEquals("a tap moves nothing", steps, changes.size());
    }

    @Test
    public void aTouchOnATransparentPartPassesThrough() throws IOException {
        // A ring, clear in its middle.
        addSticker(ring(100, 100), new PointF(400, 200));
        assertNull("the hole is not the sticker", view.itemAt(200, 100));
        assertNotNull("the ring is", view.itemAt(200 - 22, 100));
        assertFalse(view.dispatchTouchEvent(MotionEvent.obtain(0, 0,
                MotionEvent.ACTION_DOWN, 200, 100, 0)));
        assertNull("touching nothing chooses nothing", view.getSelectedId());
    }

    @Test
    public void theTopmostStickerIsTouchedAndTheOrderCanChange() throws IOException {
        Overlay bottom = addSticker(solid(100, 100, Color.RED), new PointF(400, 200));
        Overlay top = addSticker(solid(100, 100, Color.BLUE), new PointF(400, 200));
        assertSame(top.getId(), view.itemAt(200, 100).getId());
        view.sendToBack(top.getId());
        assertEquals(top.getId(), view.getOverlays().get(0).getId());
        assertSame(bottom.getId(), view.itemAt(200, 100).getId());
        view.bringToFront(top.getId());
        assertEquals(top.getId(), view.getOverlays().get(1).getId());
        view.moveOverlay(top.getId(), 0);
        assertEquals(top.getId(), view.getOverlays().get(0).getId());
    }

    @Test
    public void twoFingersScaleAndTurnASticker() throws IOException {
        addSticker(solid(100, 100, Color.RED), new PointF(400, 200));
        MotionEvent.PointerProperties[] properties = properties(2);
        view.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, properties, 1, 190, 100, 0, 0));
        view.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN
                | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), properties, 2, 190, 100, 210,
                100));
        // Twice as far apart, and turned a quarter.
        view.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, properties, 2, 200, 80, 200,
                120));
        view.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_UP
                | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), properties, 2, 200, 80, 200,
                120));
        view.dispatchTouchEvent(event(MotionEvent.ACTION_UP, properties, 1, 200, 80, 0, 0));
        Overlay pinched = view.getOverlays().get(0);
        assertEquals(2f, pinched.getScale(), 0.05f);
        assertEquals(90f, pinched.getRotationDegrees(), 1f);
    }

    @Test
    public void theHandlesFlipAndRemoveAndStayAtTheirCorners() throws IOException {
        Overlay sticker = addSticker(solid(100, 100, Color.RED), new PointF(400, 200));
        // 100 picture pixels square around (400, 200) is 50 view pixels around (200, 100).
        tap(175, 75);
        assertTrue(view.getOverlays().get(0).isFlippedHorizontally());
        // Flipped, the remove handle is still at the top right.
        tap(225, 75);
        assertTrue(view.getOverlays().isEmpty());
        view.undo();
        assertEquals(sticker.getId(), view.getOverlays().get(0).getId());
    }

    @Test
    public void theCornerHandleScalesAndTurns() throws IOException {
        addSticker(solid(100, 100, Color.RED), new PointF(400, 200));
        // From the bottom right corner out to twice as far, turned a quarter clockwise.
        drag(225, 125, 150, 150);
        Overlay turned = view.getOverlays().get(0);
        assertEquals(2f, turned.getScale(), 0.05f);
        assertEquals(90f, turned.getRotationDegrees(), 1f);
    }

    @Test
    public void textIsLaidOutAndCanChange() {
        Overlay text = view.addText("Hello", Color.YELLOW);
        assertEquals(Overlay.KIND_TEXT, text.getKind());
        assertTrue(text.getWidth() > text.getHeight());
        view.updateOverlay(new Overlay.Builder(view.getOverlays().get(0))
                .setText("Hello, world").setBackground(Overlay.BACKGROUND_SOLID, Color.BLACK)
                .build());
        Overlay longer = view.getOverlays().get(0);
        assertEquals("Hello, world", longer.getText().toString());
        assertTrue(longer.getWidth() > text.getWidth());
        Bitmap drawn = view.toBitmap(800, 400, 0);
        assertTrue("its block is drawn", Color.alpha(drawn.getPixel(400, 200)) > 0);
    }

    @Test
    public void anAnimatedPngShowsTheFrameForTheMoment() throws IOException {
        byte[] png = AnimationsTest.resource("media/apng_bouncing_beach_ball.png");
        Animation frames = Animations.decodePng(png, Long.MAX_VALUE);
        assertNotNull(frames);
        File file = folder.newFile("ball.png");
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(png);
        }
        view.addImage(Uri.fromFile(file), "image/png", new PointF(400, 200));
        awaitDecode();
        assertTrue(view.isAnimated());
        long second = Math.max(1, frames.delays[0]);
        Bitmap first = view.toBitmap(800, 400, 0);
        Bitmap later = view.toBitmap(800, 400, second);
        assertFalse("the ball moved", first.sameAs(later));
        // In a video, it plays from when it starts showing.
        view.updateOverlay(new Overlay.Builder(view.getOverlays().get(0))
                .setTimeRangeMillis(1000, Overlay.UNSET_TIME).build());
        assertTrue(first.sameAs(view.toBitmap(800, 400, 1000)));
        assertTrue(later.sameAs(view.toBitmap(800, 400, 1000 + second)));
    }

    @Test
    public void anAnimatedGifPlaysThroughThePlatform() throws IOException {
        addGif();
        assertTrue(view.isAnimated());
        Overlay overlay = view.getOverlays().get(0);
        assertEquals("it keeps the GIF's proportions", 2f,
                overlay.getWidth() / overlay.getHeight(), 0.01f);
        Bitmap shown = view.toBitmap(800, 400, 0);
        int y = Math.round(overlay.getCenterY());
        int left = Math.round(overlay.getCenterX() - overlay.getWidth() / 4);
        assertEquals("its first frame is red on the left", Color.RED,
                shown.getPixel(left, y) | 0xFF000000);
    }

    @Test
    @Config(sdk = 27)
    public void beforeAndroid9AGifAnimatesFrameByFrame() throws IOException {
        addGif();
        assertTrue(view.isAnimated());
        Overlay overlay = view.getOverlays().get(0);
        Bitmap first = view.toBitmap(800, 400, 0);
        Bitmap second = view.toBitmap(800, 400, 150);
        int y = Math.round(overlay.getCenterY());
        int left = Math.round(overlay.getCenterX() - overlay.getWidth() / 4);
        int right = Math.round(overlay.getCenterX() + overlay.getWidth() / 4);
        assertEquals(Color.RED, first.getPixel(left, y) | 0xFF000000);
        assertEquals(0, Color.alpha(first.getPixel(right, y)));
        assertEquals(Color.BLUE, second.getPixel(right, y) | 0xFF000000);
    }

    @Test
    @Config(sdk = 27)
    public void beforeAndroid9AnAnimatedWebpShowsStill() throws IOException {
        File webp = folder.newFile("stoplight.webp");
        try (OutputStream out = new FileOutputStream(webp)) {
            out.write(AnimationsTest.resource("media/skia_stoplight_animated.webp"));
        }
        view.addImage(Uri.fromFile(webp), "image/webp", new PointF(400, 200));
        awaitDecode();
        assertEquals(1, view.getOverlays().size());
        assertFalse(view.isAnimated());
    }

    private void addGif() throws IOException {
        File gif = folder.newFile("two.gif");
        try (OutputStream out = new FileOutputStream(gif)) {
            out.write(AnimationsTest.resource("editor/two_frames.gif"));
        }
        view.addImage(Uri.fromFile(gif), "image/gif", new PointF(400, 200));
        awaitDecode();
    }

    @Test
    public void draggingOntoTheDeleteZoneRemovesItAsOneStep() throws IOException {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        FrameLayout root = new FrameLayout(activity);
        View zone = new View(activity);
        root.addView(view, new FrameLayout.LayoutParams(400, 200));
        root.addView(zone, new FrameLayout.LayoutParams(50, 50, Gravity.TOP | Gravity.START));
        ((FrameLayout.LayoutParams) zone.getLayoutParams()).leftMargin = 300;
        ((FrameLayout.LayoutParams) zone.getLayoutParams()).topMargin = 120;
        activity.setContentView(root);
        ShadowLooper.idleMainLooper();
        view.setDeleteZone(zone);
        Overlay sticker = addSticker(solid(100, 100, Color.RED), new PointF(200, 200));
        int before = changes.size();
        int[] at = new int[2];
        view.getLocationOnScreen(at);
        // From the sticker's middle to the zone's, as the screen sees it.
        dragOnScreen(at, 100, 100, 325, 145);
        assertTrue(view.getOverlays().isEmpty());
        assertFalse("the zone is left as it was", zone.isActivated());
        view.undo();
        assertEquals("one undo puts it back where it was", 200f,
                view.getOverlays().get(0).getCenterX(), 0f);
        assertEquals(sticker.getId(), view.getOverlays().get(0).getId());
        assertTrue(changes.size() > before);
    }

    /**
     * A sticker long pressed, which drags it out for another app, and dropped back on the same
     * view moves there as one step, rather than being added a second time.
     */
    @Test
    public void aStickerDraggedOutAndDroppedBackMovesRatherThanCopies() throws IOException {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        FrameLayout root = new FrameLayout(activity);
        root.addView(view, new FrameLayout.LayoutParams(400, 200));
        activity.setContentView(root);
        ShadowLooper.idleMainLooper();
        view.setDropTargetEnabled(true);
        Overlay sticker = addSticker(solid(100, 100, Color.RED), new PointF(200, 200));
        ShadowWindowManagerGlobal.clearLastDragClipData();

        // Held on the sticker's middle, (100, 100) in the view, until it is long pressed.
        long down = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN,
                100, 100, 0));
        ShadowLooper.idleMainLooper(ViewConfiguration.getLongPressTimeout()
                + ViewConfiguration.getTapTimeout() + 100, TimeUnit.MILLISECONDS);
        ClipData clip = ShadowWindowManagerGlobal.getLastDragClipData();
        assertNotNull("the long press dragged it out", clip);
        view.dispatchTouchEvent(MotionEvent.obtain(down, SystemClock.uptimeMillis(),
                MotionEvent.ACTION_CANCEL, 100, 100, 0));

        Uri uri = clip.getItemAt(0).getUri();
        view.dispatchDragEvent(DragEventBuilder.newBuilder()
                .setAction(DragEvent.ACTION_DRAG_STARTED).setLocalState(uri)
                .setClipDescription(clip.getDescription()).build());
        view.dispatchDragEvent(DragEventBuilder.newBuilder()
                .setAction(DragEvent.ACTION_DROP).setX(300).setY(50).setLocalState(uri)
                .setClipDescription(clip.getDescription()).setClipData(clip).build());
        view.dispatchDragEvent(DragEventBuilder.newBuilder()
                .setAction(DragEvent.ACTION_DRAG_ENDED).setResult(true).build());
        awaitDecode();

        assertEquals("still one sticker", 1, view.getOverlays().size());
        Overlay moved = view.getOverlays().get(0);
        assertEquals(sticker.getId(), moved.getId());
        assertEquals("(300, 50) in the view is (600, 100) in the picture", 600f,
                moved.getCenterX(), 1f);
        assertEquals(100f, moved.getCenterY(), 1f);
        assertEquals(sticker.getId(), view.getSelectedId());
        view.undo();
        assertEquals("one undo puts it back", 200f, view.getOverlays().get(0).getCenterX(), 0f);
        assertEquals(1, view.getOverlays().size());
    }

    @Test
    public void theDrawingGoesBeneathTheStickers() throws IOException {
        addSticker(solid(100, 100, Color.RED), new PointF(400, 200));
        // A blue line across the middle of a drawing a tenth the picture's size.
        Drawing drawing = new Drawing(80, 40).withStrokes(Collections.singletonList(
                DrawingTest.stroke(Brush.MARKER.withColor(Color.BLUE).withWidth(4), "line",
                        0, 20, 80, 20)));
        Bitmap flat = view.toBitmap(80, 40, 0, drawing);
        assertEquals("the sticker is over the ink", Color.RED, flat.getPixel(40, 20));
        assertEquals("the ink fills the picture", Color.BLUE,
                flat.getPixel(10, 20) | 0xFF000000);
        assertEquals(0, Color.alpha(flat.getPixel(10, 5)));
    }

    @Test
    public void aMomentOfAVideoShowsOnlyTheItemsShownThen() throws IOException {
        addSticker(solid(100, 100, Color.RED), new PointF(400, 200));
        view.updateOverlay(new Overlay.Builder(view.getOverlays().get(0))
                .setTimeRangeMillis(1000, 2000).build());
        assertEquals(0, Color.alpha(view.toBitmap(80, 40, 500).getPixel(40, 20)));
        assertEquals(Color.RED, view.toBitmap(80, 40, 1500).getPixel(40, 20));
        assertEquals(0, Color.alpha(view.toBitmap(80, 40, 2000).getPixel(40, 20)));
    }

    @Test
    public void aMomentOfAVideoShowsEachItemWhereItsKeyframesPutIt() throws IOException {
        addSticker(solid(100, 100, Color.RED), new PointF(400, 200));
        // From 1 s it slides from a quarter of the way across to three quarters, fading out.
        view.updateOverlay(new Overlay.Builder(view.getOverlays().get(0))
                .setTimeRangeMillis(1000, Overlay.UNSET_TIME)
                .setKeyframes(Arrays.asList(
                        new Keyframe.Builder(0).setCenter(200, 200).setOpacity(1).build(),
                        new Keyframe.Builder(1000).setCenter(600, 200).setOpacity(0).build()))
                .build());

        Bitmap start = view.toBitmap(80, 40, 1000);
        assertEquals(Color.RED, start.getPixel(20, 20));
        assertEquals(0, Color.alpha(start.getPixel(40, 20)));

        Bitmap halfway = view.toBitmap(80, 40, 1500);
        assertEquals(0, Color.alpha(halfway.getPixel(20, 20)));
        assertEquals("half faded", 128, Color.alpha(halfway.getPixel(40, 20)), 2);

        Bitmap end = view.toBitmap(80, 40, 2500);
        assertEquals("faded out where it stopped", 0, Color.alpha(end.getPixel(60, 20)));
    }

    @Test
    public void anItemIsDrawnAsOpaqueAsItIs() throws IOException {
        addSticker(solid(100, 100, Color.RED), new PointF(400, 200));
        view.updateOverlay(new Overlay.Builder(view.getOverlays().get(0)).setOpacity(0.25f)
                .build());

        assertEquals(64, Color.alpha(view.toBitmap(80, 40, 0).getPixel(40, 20)), 2);
    }

    @Test
    public void aStickerThatWillNotDecodeIsRemoved() throws IOException {
        File junk = folder.newFile("junk.png");
        try (OutputStream out = new FileOutputStream(junk)) {
            out.write(new byte[] {1, 2, 3});
        }
        view.addImage(Uri.fromFile(junk), null, null);
        awaitDecode();
        assertTrue(view.getOverlays().isEmpty());
    }

    @Test
    public void theLimitsAreKept() throws IOException {
        view.setLimits(1, 64);
        addSticker(solid(100, 100, Color.RED), null);
        view.addText("no room", Color.WHITE);
        assertEquals(1, view.getOverlays().size());
    }

    @Test
    public void itemsCanBeShownAndRemovedAndSaidToChange() throws IOException {
        Overlay sticker = addSticker(solid(10, 10, Color.RED), null);
        int before = changes.size();
        view.remove(sticker.getId());
        assertEquals(before + 1, changes.size());
        assertNull(view.getSelectedId());
        view.setOverlays(Collections.singletonList(sticker));
        assertEquals(1, view.getOverlays().size());
        assertFalse("shown items have nothing to undo", view.canUndo());
        view.select(sticker.getId());
        assertEquals(sticker.getId(), selections.get(selections.size() - 1).getId());
        view.select("no such item");
        assertNull(view.getSelectedId());
    }

    @Test
    public void anItemIsPlacedByItsMiddleScaleTurnAndFlip() {
        Overlay overlay = Overlay.Builder.text("x").setCenter(10, 20).setSize(4, 2)
                .setScale(2).setRotationDegrees(-90).setFlippedVertically(true)
                .setTimeRangeMillis(1000, 2000).build();
        assertEquals(270f, overlay.getRotationDegrees(), 0f);
        assertTrue(overlay.isShownAt(1500));
        assertFalse(overlay.isShownAt(2000));
        float[] corner = {0, 0};
        overlay.matrix().mapPoints(corner);
        assertEquals(new Overlay.Builder(overlay).build(), overlay);
        assertThrows(IllegalArgumentException.class,
                () -> Overlay.Builder.text("x").setTimeRangeMillis(5, 5));
        assertThrows(IllegalArgumentException.class,
                () -> Overlay.Builder.text("x").setSize(0, 1));
    }

    @Test
    public void itemsAndTheChoiceSurviveAConfigurationChange() {
        Overlay text = view.addText("kept", Color.YELLOW);
        Overlay image = Overlay.Builder.image(Uri.parse("content://stickers/star"), "image/gif")
                .setCenter(100, 50).setSize(30, 40).setScale(2).setRotationDegrees(30)
                .setFlippedHorizontally(true).setTimeRangeMillis(5, 9).build();
        Parcel single = Parcel.obtain();
        image.writeToParcel(single, 0);
        single.setDataPosition(0);
        assertEquals(image, Overlay.CREATOR.createFromParcel(single));
        single.recycle();

        Parcelable state = view.onSaveInstanceState();
        Parcel parcel = Parcel.obtain();
        parcel.writeParcelable(state, 0);
        parcel.setDataPosition(0);
        Parcelable read = parcel.readParcelable(OverlayView.class.getClassLoader());
        parcel.recycle();
        OverlayView restored = new OverlayView(RuntimeEnvironment.getApplication());
        restored.layout(0, 0, 400, 200);
        restored.setCanvasSize(800, 400);
        restored.onRestoreInstanceState(read);
        assertEquals(view.getOverlays(), restored.getOverlays());
        assertEquals(text.getId(), restored.getSelectedId());
        assertTrue(restored.isDecoded());
    }

    // ---------- Over a video ----------

    /** A red sticker at (200, 200), keyed to slide to (600, 200) over 2 s, shown for 3 s. */
    private Overlay addSlidingSticker() throws IOException {
        Overlay sticker = addSticker(solid(100, 100, Color.RED), new PointF(200, 200));
        view.updateOverlay(new Overlay.Builder(view.getOverlays().get(0))
                .setTimeRangeMillis(0, 3000)
                .setKeyframes(Arrays.asList(
                        new Keyframe.Builder(0).setCenter(200, 200).build(),
                        new Keyframe.Builder(2000).setCenter(600, 200).build()))
                .build());
        return view.getOverlays().get(0);
    }

    @Test
    public void withATimeItemsShowWhereTheirKeyframesPutThemWhileTheyShow() throws IOException {
        Overlay sticker = addSlidingSticker();

        view.setTime(1, TimeUnit.SECONDS);
        assertNotNull("halfway, at (400, 200), or (200, 100) in the view", view.itemAt(200, 100));
        assertNull("not where it was placed", view.itemAt(100, 100));

        view.setTime(3500, TimeUnit.MILLISECONDS);
        assertNull("not shown after its time", view.itemAt(300, 100));
        assertNull(view.itemAt(100, 100));

        view.setTime(Overlay.UNSET_TIME, TimeUnit.MILLISECONDS);
        assertNotNull("with no time, where it was placed", view.itemAt(100, 100));
        assertEquals(sticker, view.getOverlays().get(0));
    }

    @Test
    public void aDragAtATimeSetsTheKeyframeThereOnceAnItemHasKeyframes() throws IOException {
        addSlidingSticker();
        view.setTime(1_000_000, TimeUnit.MICROSECONDS);

        // From halfway, at (200, 100) in the view, 50 down: 100 down in the picture.
        drag(200, 100, 200, 150);
        List<Keyframe> keyframes = view.getOverlays().get(0).getKeyframes();
        assertEquals(3, keyframes.size());
        Keyframe added = keyframes.get(1);
        assertEquals(1000, added.getTimeMillis());
        assertEquals(400f, added.getCenterX(), 1f);
        assertEquals(300f, added.getCenterY(), 1f);
        assertEquals("every value is set", 1f, added.getScale(), 1e-3f);
        assertEquals(0f, added.getRotationDegrees(), 1e-3f);
        assertEquals(1f, added.getOpacity(), 1e-3f);
        assertEquals(OverlayView.NEW_KEYFRAME_EASING, added.getEasing());
        assertEquals("the others are untouched", 200f, keyframes.get(0).getCenterX(), 0f);
        assertEquals(600f, keyframes.get(2).getCenterX(), 0f);
        assertTrue(view.isOnKeyframe(view.getOverlays().get(0)));
        assertEquals("one tick as it lands",
                Collections.singletonList(Haptics.foundFeedback()), haptics);

        // Dragged again there, the keyframe moves, keeping its easing, and nothing ticks.
        view.updateOverlay(withEasing(view.getOverlays().get(0), 1, Keyframe.EASING_SPRING));
        haptics.clear();
        drag(200, 150, 250, 150);
        keyframes = view.getOverlays().get(0).getKeyframes();
        assertEquals(3, keyframes.size());
        assertEquals(500f, keyframes.get(1).getCenterX(), 1f);
        assertEquals(Keyframe.EASING_SPRING, keyframes.get(1).getEasing());
        assertTrue("no tick for a keyframe moved", haptics.isEmpty());

        view.undo();
        view.undo();
        view.undo();
        assertEquals("each drag is one step", 2, view.getOverlays().get(0).getKeyframes().size());
    }

    @Test
    public void anItemWithoutKeyframesMovesAsAWholeAtATime() throws IOException {
        addSticker(solid(100, 100, Color.RED), new PointF(200, 200));
        view.setTime(1500, TimeUnit.MILLISECONDS);

        drag(100, 100, 150, 100);
        Overlay moved = view.getOverlays().get(0);
        assertTrue("no keyframes", moved.getKeyframes().isEmpty());
        assertEquals(300f, moved.getCenterX(), 1f);
        view.setTime(0, TimeUnit.MILLISECONDS);
        assertNotNull("moved at every moment", view.itemAt(150, 100));
    }

    @Test
    public void theDiamondSetsAndTakesAwayAKeyframeAtTheTime() throws IOException {
        Overlay sticker = addSticker(solid(100, 100, Color.RED), new PointF(200, 200));
        view.setTime(500, TimeUnit.MILLISECONDS);
        assertFalse(view.isOnKeyframe(view.getOverlays().get(0)));

        // The sticker spans (75, 75) to (125, 125) in the view; the diamond is its bottom left.
        tap(75, 125);
        List<Keyframe> keyframes = view.getOverlays().get(0).getKeyframes();
        assertEquals(1, keyframes.size());
        assertEquals(500, keyframes.get(0).getTimeMillis());
        assertEquals("where it stands", 200f, keyframes.get(0).getCenterX(), 0f);
        assertEquals(1f, keyframes.get(0).getScale(), 0f);
        assertTrue(view.isOnKeyframe(view.getOverlays().get(0)));
        assertEquals(Collections.singletonList(Haptics.foundFeedback()), haptics);

        // A second moment, moved there: the item now moves between the two.
        view.setTime(1500, TimeUnit.MILLISECONDS);
        assertFalse(view.isOnKeyframe(view.getOverlays().get(0)));
        drag(100, 100, 200, 100);
        Overlay moving = view.getOverlays().get(0);
        assertEquals(2, moving.getKeyframes().size());
        assertEquals(200f, moving.at(500).getCenterX(), 1f);
        assertEquals(400f, moving.at(1500).getCenterX(), 1f);
        assertEquals("eased in between", 300f, moving.at(1000).getCenterX(), 1f);

        // Taking the first away leaves the second; taking that away leaves it where it shows.
        view.setTime(500, TimeUnit.MILLISECONDS);
        tap(75, 125);
        assertEquals(1, view.getOverlays().get(0).getKeyframes().size());
        view.setTime(1500, TimeUnit.MILLISECONDS);
        tap(175, 125);
        Overlay still = view.getOverlays().get(0);
        assertTrue(still.getKeyframes().isEmpty());
        assertEquals(400f, still.getCenterX(), 1f);
        assertEquals(sticker.getId(), still.getId());

        view.undo();
        assertEquals("each tap is one step", 1, view.getOverlays().get(0).getKeyframes().size());
    }

    @Test
    public void withNoTimeThereIsNoDiamond() throws IOException {
        addSticker(solid(100, 100, Color.RED), new PointF(200, 200));
        tap(75, 125);
        assertTrue(view.getOverlays().get(0).getKeyframes().isEmpty());
        assertFalse(view.isOnKeyframe(view.getOverlays().get(0)));
    }

    @Test
    public void aGestureKeepsToTheMomentItBeganAt() throws IOException {
        addSlidingSticker();
        view.setTime(1000, TimeUnit.MILLISECONDS);
        view.dispatchTouchEvent(MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 200, 100, 0));
        // The video plays on while the finger moves.
        view.setTime(1500, TimeUnit.MILLISECONDS);
        view.dispatchTouchEvent(MotionEvent.obtain(0, 10, MotionEvent.ACTION_MOVE, 200, 125, 0));
        view.setTime(1700, TimeUnit.MILLISECONDS);
        view.dispatchTouchEvent(MotionEvent.obtain(0, 20, MotionEvent.ACTION_UP, 200, 150, 0));

        List<Keyframe> keyframes = view.getOverlays().get(0).getKeyframes();
        assertEquals("one keyframe added, not one a frame", 3, keyframes.size());
        assertEquals(1000, keyframes.get(1).getTimeMillis());
        assertEquals(300f, keyframes.get(1).getCenterY(), 1f);
    }

    @Test
    public void aTwistPastUprightStaysSmall() throws IOException {
        addSticker(solid(100, 100, Color.RED), new PointF(200, 200));
        view.updateOverlay(new Overlay.Builder(view.getOverlays().get(0))
                .setKeyframes(Arrays.asList(
                        new Keyframe.Builder(0).setRotationDegrees(350).build(),
                        new Keyframe.Builder(2000).setRotationDegrees(350).build()))
                .build());
        view.setTime(1000, TimeUnit.MILLISECONDS);

        // Two fingers either side of its middle, at (100, 100) in the view, turned 20 degrees.
        MotionEvent.PointerProperties[] properties = properties(2);
        double turn = Math.toRadians(20);
        float dx = (float) (10 * Math.cos(turn));
        float dy = (float) (10 * Math.sin(turn));
        view.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, properties, 1, 90, 100, 0, 0));
        view.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN
                | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), properties, 2, 90, 100, 110,
                100));
        view.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, properties, 2, 100 - dx,
                100 - dy, 100 + dx, 100 + dy));
        view.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_UP
                | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), properties, 2, 100 - dx,
                100 - dy, 100 + dx, 100 + dy));
        view.dispatchTouchEvent(event(MotionEvent.ACTION_UP, properties, 1, 100 - dx, 100 - dy,
                0, 0));

        Keyframe twisted = view.getOverlays().get(0).getKeyframes().get(1);
        assertEquals(1000, twisted.getTimeMillis());
        assertEquals("350 and 20 more is 370, not 10 the long way round",
                370f, twisted.getRotationDegrees(), 0.5f);
    }

    /** Before Android 9 the library decodes a GIF's frames itself, so they follow the time. */
    @Test
    @Config(sdk = 27)
    public void aScrubbedAnimationShowsItsFrameAtTheMoment() throws IOException {
        addGif();
        Overlay gif = view.getOverlays().get(0);
        view.setTime(gif.getStartMillis(), TimeUnit.MILLISECONDS);
        Bitmap first = drawn();
        view.setTime(gif.getStartMillis() + 150, TimeUnit.MILLISECONDS);
        Bitmap later = drawn();
        view.setTime(gif.getStartMillis(), TimeUnit.MILLISECONDS);
        assertFalse("the second frame 150 ms in", first.sameAs(later));
        assertTrue("the same frame back at the start", first.sameAs(drawn()));
    }

    /** What the view draws now. */
    private Bitmap drawn() {
        Bitmap bitmap = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(bitmap));
        return bitmap;
    }

    /** An item with one keyframe's easing changed, as an app's easing picker would. */
    private static Overlay withEasing(Overlay overlay, int index, int easing) {
        List<Keyframe> keyframes = new ArrayList<>(overlay.getKeyframes());
        keyframes.set(index, new Keyframe.Builder(keyframes.get(index)).setEasing(easing).build());
        return new Overlay.Builder(overlay).setKeyframes(keyframes).build();
    }

    private Overlay addSticker(Bitmap bitmap, PointF at) throws IOException {
        File file = folder.newFile();
        try (OutputStream out = new FileOutputStream(file)) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
        Overlay overlay = view.addImage(Uri.fromFile(file), "image/png", at);
        awaitDecode();
        // A square sticker of 100 picture pixels, whatever share of the picture it was given.
        Overlay shown = view.getOverlays().isEmpty() ? overlay
                : view.getOverlays().get(view.getOverlays().size() - 1);
        if (!view.getOverlays().isEmpty()) {
            float side = Math.max(bitmap.getWidth(), bitmap.getHeight());
            view.updateOverlay(new Overlay.Builder(shown)
                    .setSize(bitmap.getWidth() * 100f / side, bitmap.getHeight() * 100f / side)
                    .build());
            if (at == null) {
                return view.getOverlays().get(view.getOverlays().size() - 1);
            }
        }
        return overlay;
    }

    private void awaitDecode() {
        long until = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < until) {
            ShadowLooper.idleMainLooper();
            if (view.isDecoded()) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void drag(float x0, float y0, float x1, float y1) {
        view.dispatchTouchEvent(MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, x0, y0, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(0, 10, MotionEvent.ACTION_MOVE,
                (x0 + x1) / 2, (y0 + y1) / 2, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(0, 20, MotionEvent.ACTION_MOVE, x1, y1, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(0, 30, MotionEvent.ACTION_UP, x1, y1, 0));
    }

    /** A drag with each event at its place on the screen, offset into the view as delivered. */
    private void dragOnScreen(int[] at, float x0, float y0, float x1, float y1) {
        float[][] points = {{x0, y0}, {(x0 + x1) / 2, (y0 + y1) / 2}, {x1, y1}, {x1, y1}};
        int[] actions = {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE,
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP};
        for (int i = 0; i < points.length; i++) {
            MotionEvent event = MotionEvent.obtain(0, i * 10L, actions[i],
                    at[0] + points[i][0], at[1] + points[i][1], 0);
            event.offsetLocation(-at[0], -at[1]);
            view.dispatchTouchEvent(event);
            event.recycle();
        }
    }

    private void tap(float x, float y) {
        view.dispatchTouchEvent(MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, x, y, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(0, 30, MotionEvent.ACTION_UP, x, y, 0));
    }

    private static MotionEvent.PointerProperties[] properties(int count) {
        MotionEvent.PointerProperties[] properties = new MotionEvent.PointerProperties[count];
        for (int i = 0; i < count; i++) {
            properties[i] = new MotionEvent.PointerProperties();
            properties[i].id = i;
            properties[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
        }
        return properties;
    }

    private static MotionEvent event(int action, MotionEvent.PointerProperties[] properties,
            int count, float x0, float y0, float x1, float y1) {
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
        float[][] points = {{x0, y0}, {x1, y1}};
        for (int i = 0; i < count; i++) {
            coords[i] = new MotionEvent.PointerCoords();
            coords[i].x = points[i][0];
            coords[i].y = points[i][1];
            coords[i].pressure = 1;
        }
        MotionEvent.PointerProperties[] used = new MotionEvent.PointerProperties[count];
        System.arraycopy(properties, 0, used, 0, count);
        return MotionEvent.obtain(0, 0, action, count, used, coords, 0, 0, 1, 1, 0, 0, 0, 0);
    }

    private static Bitmap solid(int width, int height, int color) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(color);
        return bitmap;
    }

    private static Bitmap ring(int width, int height) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.min(width, height) / 5f);
        paint.setColor(Color.GREEN);
        new Canvas(bitmap).drawCircle(width / 2f, height / 2f, Math.min(width, height) / 2.5f,
                paint);
        return bitmap;
    }
}
