package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.animation.ValueAnimator;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;

import com.xlythe.view.camera.gl.ColorMatrix;
import com.xlythe.view.camera.ui.Haptics;
import com.xlythe.view.camera.ui.Motion;
import com.xlythe.view.camera.ui.Scrim;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** The crop view's geometry, dragged and turned as a user would. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 37)
public class CropViewTest {
    private CropView view;
    private final List<PictureEdits> changes = new ArrayList<>();

    /** A page photographed at an angle, as fractions of the 800x400 picture. */
    private static final float[] PAGE = {0.18f, 0.12f, 0.80f, 0.20f, 0.86f, 0.90f, 0.12f, 0.82f};

    @Before
    public void setUp() {
        setDurationScale(1f);
        view = new CropView(RuntimeEnvironment.getApplication());
        view.layout(0, 0, 448, 248);
        view.setPicture(Bitmap.createBitmap(800, 400, Bitmap.Config.ARGB_8888));
        view.setOnEditsChangedListener(changes::add);
    }

    @After
    public void tearDown() {
        setDurationScale(1f);
    }

    @Test
    public void draggingACornerCropsAndTheRestOfTheEditsAreKept() {
        view.setEdits(new PictureEdits.Builder().setColorMatrix(ColorMatrix.sepia()).build());
        // The picture fills 400x200 of the view from (24, 24); its bottom right corner is at
        // (424, 224). Dragging it halfway in keeps the top left quarter.
        drag(424, 224, 224, 124);
        RectF crop = view.getEdits().getCrop();
        assertNotNull(crop);
        assertEquals(0.5f, crop.right, 0.01f);
        assertEquals(0.5f, crop.bottom, 0.01f);
        assertNotNull("the filter is kept", view.getEdits().getColorMatrix());
        assertEquals(1, changes.size());
    }

    @Test
    public void aFixedProportionKeepsItsShapeAndPivotsOnTheOppositeCorner() {
        view.setAspectRatio(1, 1);
        RectF square = view.getEdits().getCrop();
        assertNotNull(square);
        assertEquals("a square of a 2:1 picture is half its width", 0.5f,
                square.width(), 0.01f);
        assertEquals(1f, square.height(), 0.01f);
        view.setFreeAspectRatio();
        view.setOriginalAspectRatio();
        RectF original = view.getEdits().getCrop();
        assertEquals(2f, original.width() * 800 / (original.height() * 400), 0.02f);
    }

    @Test
    public void aQuarterTurnTurnsTheFrameWithThePicture() {
        drag(424, 224, 224, 224);
        view.rotate90(true);
        PictureEdits edits = view.getEdits();
        assertEquals(90, edits.getRotationDegrees());
        // The left half as seen, turned clockwise, is the top half.
        RectF crop = edits.getCrop();
        assertNotNull(crop);
        assertEquals(0f, crop.top, 0.01f);
        assertEquals(0.5f, crop.bottom, 0.01f);
        assertEquals(1f, crop.width(), 0.01f);
        view.rotate90(false);
        assertEquals(0, view.getEdits().getRotationDegrees());
    }

    @Test
    public void aFlipThenATurnIsTheTurnAsSeen() {
        view.flipHorizontal();
        assertTrue(view.getEdits().isFlippedHorizontally());
        view.rotate90(true);
        // Mirrored, a turn as seen is the other way on the picture.
        assertEquals(270, view.getEdits().getRotationDegrees());
        assertTrue(view.getEdits().isFlippedHorizontally());
        view.flipVertical();
        view.reset();
        assertEquals(0, view.getEdits().getRotationDegrees());
        assertFalse(view.getEdits().isFlippedHorizontally());
        assertNull(view.getEdits().getCrop());
    }

    @Test
    public void straighteningShrinksTheFrameIntoThePicture() {
        view.setStraightenDegrees(10);
        assertEquals(10f, view.getStraightenDegrees(), 0f);
        RectF crop = view.getEdits().getCrop();
        assertNotNull(crop);
        assertTrue(crop.width() < 1f);
        assertEquals("about its middle", 0.5f, crop.centerX(), 0.01f);
        assertEquals(1f, PictureGeometry.insideScale(800, 400, 10, new RectF(
                crop.left * 800, crop.top * 400, crop.right * 800, crop.bottom * 400)), 0.001f);
    }

    @Test
    public void aDragNeverTakesTheFrameOutOfThePicture() {
        view.setStraightenDegrees(10);
        RectF before = view.getEdits().getCrop();
        drag(224, 124, 424, 224);
        RectF after = view.getEdits().getCrop();
        assertTrue(after.right <= 1f && after.bottom <= 1f);
        assertEquals(before.width(), after.width(), 0.001f);
    }

    @Test
    public void turnsAsSeenComeBackToAnOrientation() {
        int[] seen = PictureGeometry.turnSeen(0, false, false, 90);
        assertEquals(90, seen[0]);
        seen = PictureGeometry.turnSeen(0, true, false, 90);
        assertEquals(270, seen[0]);
        assertEquals(1, seen[1]);
        // A vertical flip is a horizontal one and a half turn.
        seen = PictureGeometry.turnSeen(0, false, true, 0);
        assertEquals(180, seen[0]);
        assertEquals(1, seen[1]);
        assertEquals(0f, PictureGeometry.insideScale(100, 100, 0,
                new RectF(200, 200, 210, 210)), 0f);
    }

    @Test
    public void undoTakesBackEachChangeAndARunOfStraighteningIsOne() {
        drag(424, 224, 224, 224);
        view.rotate90(true);
        view.setStraightenDegrees(2);
        view.setStraightenDegrees(4);
        view.setStraightenDegrees(6);
        assertTrue(view.canUndo());
        view.undo();
        assertEquals("the straightening went in one step", 0f, view.getStraightenDegrees(), 0f);
        assertEquals(90, view.getEdits().getRotationDegrees());
        view.undo();
        assertEquals(0, view.getEdits().getRotationDegrees());
        view.undo();
        assertNull(view.getEdits().getCrop());
        assertFalse(view.canUndo());
        view.redo();
        assertNotNull(view.getEdits().getCrop());
        assertEquals("undo is heard", changes.get(changes.size() - 1), view.getEdits());
    }

    @Test
    public void theFrameSnapsToAScreenshotsBar() {
        view.layout(0, 0, 448, 848);
        view.setPicture(DocumentPictures.screenshot(540, 1200, 63, 84));
        // The picture fills 360x800 of the view from (44, 24), at two thirds of its size: the
        // status bar ends at 66. Dragged to 62, the top edge snaps to it.
        drag(224, 24, 224, 62);
        RectF crop = view.getEdits().getCrop();
        assertNotNull(crop);
        assertEquals(63 / 1200f, crop.top, 0.002f);
        assertEquals("a snap is a detent", Haptics.detentFeedback(),
                shadowOf(view).lastHapticFeedbackPerformed());
        drag(224, 824, 224, 772);
        assertEquals(1 - 84 / 1200f, view.getEdits().getCrop().bottom, 0.002f);
        view.setSnappingEnabled(false);
        drag(224, 66, 224, 70);
        assertTrue(view.getEdits().getCrop().top > 64 / 1200f);
    }

    @Test
    public void aNewPictureIsFittedAfterAnother() {
        view.layout(0, 0, 1080, 1916);
        view.setPicture(Bitmap.createBitmap(1200, 800, Bitmap.Config.ARGB_8888));
        drag(1056, 1290, 600, 1290);
        view.undo();
        view.setPicture(DocumentPictures.screenshot(1080, 2400, 126, 168));
        // 1080x2400 fits 1032x1868 at 0.778: 840 wide from 120, 1868 tall from 24.
        assertEquals("the top edge", 4, view.dragAt(540, 25));
        assertEquals("the bottom edge", 16, view.dragAt(540, 1891));
        assertEquals("the left edge", 2, view.dragAt(121, 900));
    }

    @Test
    public void aSlowDragPullsPastWhatItSnapsTo() {
        // From the 2:1 picture's own proportion, a corner dragged in small steps leaves it.
        float x = 424;
        view.dispatchTouchEvent(MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, x, 224, 0));
        for (int i = 1; i <= 40; i++) {
            x -= 3;
            view.dispatchTouchEvent(MotionEvent.obtain(0, i * 10, MotionEvent.ACTION_MOVE, x, 224,
                    0));
        }
        view.dispatchTouchEvent(MotionEvent.obtain(0, 500, MotionEvent.ACTION_UP, x, 224, 0));
        RectF crop = view.getEdits().getCrop();
        assertNotNull("the frame moved", crop);
        assertEquals((x - 24) / 400f, crop.right, 0.01f);
    }

    @Test
    public void aCornerSnapsToASquare() {
        // Dragged to 202 by 200 on screen, the frame becomes square.
        drag(424, 224, 226, 224);
        RectF crop = view.getEdits().getCrop();
        assertEquals(1f, crop.width() * 800 / (crop.height() * 400), 0.001f);
        // Far from any proportion, it stays where it was dragged.
        view.reset();
        drag(424, 224, 300, 160);
        crop = view.getEdits().getCrop();
        float proportion = crop.width() * 800 / (crop.height() * 400);
        for (float known : CropView.PROPORTIONS) {
            assertTrue("not snapped to " + known, Math.abs(proportion - known) > 0.01f);
        }
    }

    @Test
    public void aPhotographedPageIsSquaredUpInOneStep() {
        float[] corners = {0.18f, 0.12f, 0.80f, 0.20f, 0.86f, 0.90f, 0.12f, 0.82f};
        view.setPicture(DocumentPictures.photographed(DocumentPictures.page(420, 594), 800, 400,
                corners));
        assertTrue(view.hasDocument());
        assertTrue(view.fitDocument());
        float[] perspective = view.getEdits().getPerspective();
        assertNotNull(perspective);
        for (int i = 0; i < 8; i++) {
            assertEquals(corners[i], perspective[i], 0.02f);
        }
        view.undo();
        assertNull(view.getEdits().getPerspective());
    }

    @Test
    public void aFoundPageIsOutlinedThenSquaredUpWithOneTick() {
        view.setPicture(DocumentPictures.photographed(DocumentPictures.page(420, 594), 800, 400,
                PAGE));
        changes.clear();
        assertTrue(view.fitDocument());
        assertNotNull("the edits change at once", view.getEdits().getPerspective());
        assertEquals(1, changes.size());
        assertTrue(view.isSettling());

        // It starts on the frame: the whole picture, 400x200 from (24, 24).
        float[] outline = view.shownOutline();
        assertNotNull(outline);
        float[][] frame = {{24, 24}, {424, 24}, {424, 224}, {24, 224}};
        for (int i = 0; i < 4; i++) {
            assertTrue("corner " + i + " on the frame", nearAny(outline[2 * i],
                    outline[2 * i + 1], frame, 0.5f));
        }
        assertEquals("no tick before it lands", -1, shadowOf(view).lastHapticFeedbackPerformed());

        // As it lands, it's on the page, and the phone ticks once.
        idle(Math.round(DocumentFit.SQUARE_START_MILLIS) + 1);
        assertEquals(Haptics.foundFeedback(), shadowOf(view).lastHapticFeedbackPerformed());
        outline = view.shownOutline();
        for (int i = 0; i < 4; i++) {
            float[] page = cornerInView(PAGE, i);
            assertEquals("on the page's corner " + i, page[0], outline[2 * i], 8);
            assertEquals(page[1], outline[2 * i + 1], 8);
        }

        // Halfway through squaring up it draws the page inside the outline, the rest dimmed.
        idle(450);
        Bitmap drawn = draw();
        assertTrue("the page shows in the middle",
                Color.red(drawn.getPixel(224, 124)) > 200);
        assertEquals("the scrim beyond the picture", Math.round(255 * scrimDim()),
                Color.alpha(drawn.getPixel(4, 4)), 2);

        // Squared up, it's a rectangle: the frame the view now draws.
        idle(Math.round(DocumentFit.END_MILLIS));
        assertFalse(view.isSettling());
        outline = view.shownOutline();
        assertEquals(outline[0], outline[6], 0.5f);
        assertEquals(outline[1], outline[3], 0.5f);
        assertEquals(outline[2], outline[4], 0.5f);
        assertEquals(outline[5], outline[7], 0.5f);
        // Robolectric keeps only the last tick, so it is cleared to see whether another comes.
        ReflectionHelpers.setField(shadowOf(view), "hapticFeedbackPerformed", -1);
        idle(2000);
        assertEquals("only one tick", -1, shadowOf(view).lastHapticFeedbackPerformed());
    }

    @Test
    public void withAnimationsOffAFitTicksAndShowsItsEndAtOnce() {
        setDurationScale(0f);
        view.setPicture(DocumentPictures.photographed(DocumentPictures.page(420, 594), 800, 400,
                PAGE));
        assertTrue(view.fitDocument());
        assertEquals(Haptics.foundFeedback(), shadowOf(view).lastHapticFeedbackPerformed());
        assertFalse(view.isSettling());
        assertNull(view.shownOutline());
    }

    @Test
    public void aTouchPutsAFitAwayWithNoTick() {
        view.setPicture(DocumentPictures.photographed(DocumentPictures.page(420, 594), 800, 400,
                PAGE));
        assertTrue(view.fitDocument());
        view.dispatchTouchEvent(MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 224, 124, 0));
        assertFalse(view.isSettling());
        idle(2000);
        assertEquals(-1, shadowOf(view).lastHapticFeedbackPerformed());
        assertNotNull("the fit itself stands", view.getEdits().getPerspective());
    }

    @Test
    public void inPerspectiveModeTheHandlesPullOntoAFoundPage() {
        view.setPicture(DocumentPictures.photographed(DocumentPictures.page(420, 594), 800, 400,
                PAGE));
        view.setPerspectiveMode(true);
        assertTrue(view.isSettling());
        float[] handles = view.shownHandles();
        float[] whole = {24, 24, 424, 24, 424, 224, 24, 224};
        for (int i = 0; i < 8; i++) {
            assertEquals("from the picture's corners", whole[i], handles[i], 0.5f);
        }

        idle(Math.round(DocumentFit.SQUARE_START_MILLIS) + 1);
        assertEquals(Haptics.foundFeedback(), shadowOf(view).lastHapticFeedbackPerformed());
        idle(Motion.MORPH_MILLIS);
        assertFalse(view.isSettling());
        handles = view.shownHandles();
        // The page is found to within 2% of the picture, as in
        // aPhotographedPageIsSquaredUpInOneStep.
        for (int i = 0; i < 4; i++) {
            float[] page = cornerInView(PAGE, i);
            assertEquals("onto the page's corner " + i, page[0], handles[2 * i], 8);
            assertEquals(page[1], handles[2 * i + 1], 4);
        }
        float[] settled = handles.clone();
        idle(1000);
        assertArrayEquals("and still there", settled, view.shownHandles(), 0f);
    }

    @Test
    public void theScrimIsTheLanguagesDim() {
        view.setPicture(solid(800, 400, Color.WHITE));
        drag(424, 224, 224, 124);
        Bitmap drawn = draw();
        assertEquals("black beyond the picture", Math.round(255 * scrimDim()),
                Color.alpha(drawn.getPixel(4, 4)), 2);
        assertEquals(0, Color.red(drawn.getPixel(4, 4)));
        int outside = drawn.getPixel(400, 200);
        assertEquals("the picture outside the frame, dimmed",
                Math.round(255 * (1 - scrimDim())), Color.red(outside), 3);
        assertEquals("the picture inside the frame, as it is", 255,
                Color.red(drawn.getPixel(100, 100)));
    }

    @Test
    public void newFiltersAndOverlaysKeepTheStepsToUndo() {
        Bitmap overlay = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888);
        drag(424, 224, 224, 124);
        view.rotate90(true);
        assertTrue(view.canUndo());
        changes.clear();
        view.setEdits(new PictureEdits.Builder(view.getEdits())
                .setColorMatrix(ColorMatrix.sepia()).setOverlay(overlay).build());
        assertTrue("the turn and the crop can still be undone", view.canUndo());
        assertTrue("nothing about the geometry was told", changes.isEmpty());

        view.undo();
        assertEquals("undo took back the turn", 0, view.getEdits().getRotationDegrees());
        assertNotNull(view.getEdits().getCrop());
        assertSame("and kept the overlay", overlay, view.getEdits().getOverlay());
        assertNotNull("and the filter", view.getEdits().getColorMatrix());
        view.undo();
        assertNull("then the crop", view.getEdits().getCrop());
        assertSame(overlay, view.getEdits().getOverlay());
        view.redo();
        view.redo();
        assertEquals(90, view.getEdits().getRotationDegrees());
        assertNotNull(view.getEdits().getCrop());
        assertSame(overlay, view.getEdits().getOverlay());
    }

    @Test
    public void editsWithOtherGeometryStartAgain() {
        view.rotate90(true);
        assertTrue(view.canUndo());
        view.setEdits(new PictureEdits.Builder(view.getEdits()).setRotationDegrees(180).build());
        assertFalse(view.canUndo());
        assertEquals(180, view.getEdits().getRotationDegrees());
    }

    @Test
    public void theFilterAndOverlayAreDrawnOverThePicture() {
        Bitmap grey = Bitmap.createBitmap(800, 400, Bitmap.Config.ARGB_8888);
        grey.eraseColor(Color.rgb(64, 64, 64));
        view.setPicture(grey);
        // A red block over the middle of the picture, in an overlay of a quarter its size.
        Bitmap overlay = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888);
        new Canvas(overlay).drawRect(75, 25, 125, 75, solid(Color.RED));
        view.setEdits(new PictureEdits.Builder().setColorMatrix(ColorMatrix.invert())
                .setOverlay(overlay).build());
        Bitmap shown = Bitmap.createBitmap(448, 248, Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(shown));
        // The picture fills 400x200 of the view from (24, 24).
        int picture = shown.getPixel(24 + 40, 24 + 40);
        assertEquals("the grey is drawn inverted", 191, Color.red(picture), 3);
        int sticker = shown.getPixel(24 + 200, 24 + 100);
        assertEquals("the overlay is drawn over it, unfiltered", 255, Color.red(sticker), 3);
        assertEquals(0, Color.green(sticker), 3);
    }

    @Test
    public void aStickerOverThePageDoesNotHideIt() {
        float[] corners = {0.18f, 0.12f, 0.80f, 0.20f, 0.86f, 0.90f, 0.12f, 0.82f};
        Bitmap photo = DocumentPictures.photographed(DocumentPictures.page(420, 594), 800, 400,
                corners);
        // A dark sticker over the middle of the page, as big as half the page across.
        Bitmap overlay = Bitmap.createBitmap(800, 400, Bitmap.Config.ARGB_8888);
        new Canvas(overlay).drawCircle(400, 200, 120, solid(Color.rgb(200, 20, 40)));
        view.setPicture(photo);
        view.setEdits(new PictureEdits.Builder().setOverlay(overlay).build());
        assertTrue("the page is found in the picture beneath the sticker", view.hasDocument());
        assertTrue(view.fitDocument());
        float[] perspective = view.getEdits().getPerspective();
        assertNotNull(perspective);
        for (int i = 0; i < 8; i++) {
            assertEquals(corners[i], perspective[i], 0.02f);
        }
        assertSame("the sticker stays", overlay, view.getEdits().getOverlay());
    }

    @Test
    public void inPerspectiveModeACornerIsDraggedAndSnapsToThePage() {
        float[] corners = {0.18f, 0.12f, 0.80f, 0.20f, 0.86f, 0.90f, 0.12f, 0.82f};
        view.setPicture(DocumentPictures.photographed(DocumentPictures.page(420, 594), 800, 400,
                corners));
        view.setPerspectiveMode(true);
        assertTrue(view.isPerspectiveMode());
        // It starts on the page; the top left corner is dragged away, then back near it.
        float[] start = cornerInView(corners, 0);
        drag(start[0], start[1], start[0] - 30, start[1] - 20);
        float[] moved = view.getEdits().getPerspective();
        assertNotNull(moved);
        assertTrue(Math.abs(moved[0] - corners[0]) > 0.03f);
        float[] away = cornerInView(moved, 0);
        drag(away[0], away[1], start[0] + 4, start[1] - 3);
        float[] snapped = view.getEdits().getPerspective();
        assertNotNull(snapped);
        assertEquals("snapped to the page's corner", corners[0], snapped[0], 0.02f);
        assertEquals(corners[1], snapped[1], 0.02f);
        view.setPerspectiveMode(false);
        assertFalse(view.isPerspectiveMode());
    }

    @Test
    public void oneUndoSpansTheCropAndTheFilters() {
        FilterStripView strip = new FilterStripView(RuntimeEnvironment.getApplication());
        EditHistory history = new EditHistory();
        history.attach(view);
        history.attach(strip);
        drag(424, 224, 224, 224);
        strip.getChildAt(0).layout(0, 0, 600, 80);
        ((ViewGroup) strip.getChildAt(0)).getChildAt(1).layout(0, 0, 64, 64);
        View thumb = ((ViewGroup) strip.getChildAt(0)).getChildAt(1);
        thumb.dispatchTouchEvent(MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 5, 5, 0));
        thumb.dispatchTouchEvent(MotionEvent.obtain(0, 10, MotionEvent.ACTION_UP, 5, 5, 0));
        assertEquals(1, strip.getSelectedIndex());
        view.rotate90(true);
        history.undo();
        assertEquals(0, view.getEdits().getRotationDegrees());
        history.undo();
        assertEquals("then the filter", 0, strip.getSelectedIndex());
        history.undo();
        assertNull("then the crop", view.getEdits().getCrop());
        assertFalse(history.canUndo());
    }

    /** Where a corner, as fractions of the 800x400 picture, is in the 448x248 view. */
    private static Paint solid(int color) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(color);
        return paint;
    }

    private static float[] cornerInView(float[] corners, int corner) {
        return new float[] {24 + corners[corner * 2] * 400, 24 + corners[corner * 2 + 1] * 200};
    }

    private static boolean nearAny(float x, float y, float[][] points, float within) {
        for (float[] point : points) {
            if (Math.abs(point[0] - x) <= within && Math.abs(point[1] - y) <= within) {
                return true;
            }
        }
        return false;
    }

    private float scrimDim() {
        return new Scrim(RuntimeEnvironment.getApplication()).dim();
    }

    private Bitmap draw() {
        Bitmap drawn = Bitmap.createBitmap(448, 248, Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(drawn));
        return drawn;
    }

    private static Bitmap solid(int width, int height, int color) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(color);
        return bitmap;
    }

    /** Moves the clock on, running what falls due. */
    private static void idle(long millis) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis));
    }

    /** Sets the animator duration scale the system's settings would, 0 turning animations off. */
    private static void setDurationScale(float scale) {
        try {
            ValueAnimator.class.getMethod("setDurationScale", float.class).invoke(null, scale);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }


    private void drag(float x0, float y0, float x1, float y1) {
        view.dispatchTouchEvent(MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, x0, y0, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(0, 10, MotionEvent.ACTION_MOVE,
                (x0 + x1) / 2, (y0 + y1) / 2, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(0, 20, MotionEvent.ACTION_MOVE, x1, y1, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(0, 30, MotionEvent.ACTION_UP, x1, y1, 0));
    }
}
