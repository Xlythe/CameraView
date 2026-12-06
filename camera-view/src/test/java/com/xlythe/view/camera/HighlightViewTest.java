package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.animation.ValueAnimator;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Looper;
import android.view.View;

import androidx.test.core.app.ApplicationProvider;

import com.xlythe.view.camera.ui.Contour;
import com.xlythe.view.camera.ui.Haptics;
import com.xlythe.view.camera.ui.Motion;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.time.Duration;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class HighlightViewTest {
    /** The view's size: a phone held upright. */
    private static final int WIDTH = 1080;
    private static final int HEIGHT = 1920;
    /** When a new outline lands. */
    private static final long LANDING = Math.round(Motion.ARRIVAL * Motion.MORPH_MILLIS);
    /** Long enough for anything to have landed and settled. */
    private static final long SETTLED = Motion.REVEAL_MILLIS + 600;

    /** How many times the view has ticked. */
    private int ticks;
    private HighlightView view;

    @Before
    public void setUp() {
        setDurationScale(1f);
        // Masks are traced at once, on the test's thread.
        HighlightView.setWorker(Runnable::run);
        ticks = 0;
        view = new HighlightView(ApplicationProvider.getApplicationContext()) {
            @Override
            public boolean performHapticFeedback(int feedbackConstant) {
                if (feedbackConstant == Haptics.foundFeedback()) {
                    ticks++;
                }
                return super.performHapticFeedback(feedbackConstant);
            }
        };
        view.measure(View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, WIDTH, HEIGHT);
    }

    @After
    public void tearDown() {
        HighlightView.setWorker(null);
    }

    @Test
    public void aPathGlowsAlongItsLargestPiece() {
        Path shape = car(0f);
        // A speck beside it, which isn't the subject.
        shape.addCircle(100, 300, 20, Path.Direction.CW);

        view.setOutline(shape);

        float[] target = view.outlineTarget();
        assertNotNull(target);
        assertEquals(HighlightView.POINTS * 2, target.length);
        RectF bounds = bounds(target);
        assertEquals(240, bounds.left, 2);
        assertEquals(840, bounds.right, 2);
        assertEquals(700, bounds.top, 2);
        assertEquals(1160, bounds.bottom, 2);
        assertTrue(view.isShowing());
    }

    @Test
    public void anOutlineRunsClockwiseWhicheverWayThePathDoes() {
        Path anticlockwise = new Path();
        anticlockwise.addRect(new RectF(200, 200, 600, 500), Path.Direction.CCW);

        float[] points = HighlightView.flatten(anticlockwise);

        assertNotNull(points);
        assertTrue(Contour.signedArea(points, HighlightView.POINTS) > 0);
    }

    @Test
    public void anEmptyPathLetsGo() {
        view.setOutline(car(0f));
        idle(SETTLED);

        view.setOutline(new Path());

        assertNull(view.outlineTarget());
    }

    @Test
    public void letGoItFadesAndIsGone() {
        view.setOutline(car(0f));
        idle(SETTLED);
        draw();

        view.setOutline(null);
        assertNull(view.outlineTarget());
        assertTrue("still fading", view.isShowing());
        idle(Motion.CLEAR_MILLIS + 50);
        draw();

        assertFalse(view.isShowing());
    }

    @Test
    public void oneTickAsItLands() {
        view.setOutline(car(0f));
        idle(LANDING - 50);
        assertEquals(0, ticks);

        idle(100);

        assertEquals(1, ticks);
    }

    @Test
    public void followingTheOutlineDoesntGrowOrTickAgain() {
        view.setOutline(car(0f));
        idle(SETTLED);
        long started = view.outlineStartsAt();

        view.setOutline(car(80f));
        idle(SETTLED);

        assertEquals(1, ticks);
        assertEquals("it moves rather than growing afresh", started, view.outlineStartsAt());
        assertEquals(320, bounds(view.outlineTarget()).left, 2);
    }

    @Test
    public void letGoBeforeItLandsItNeverTicks() {
        view.setOutline(car(0f));
        idle(LANDING / 2);

        view.setOutline(null);
        idle(SETTLED);

        assertEquals(0, ticks);
    }

    @Test
    public void aNewOutlineGrowsFromARingAtItsMiddle() {
        view.setOutline(car(0f));

        RectF seed = bounds(view.seed());
        float density = view.getResources().getDisplayMetrics().density;
        assertEquals(540, seed.centerX(), 1);
        assertEquals(930, seed.centerY(), 1);
        assertEquals(20 * density, seed.width(), 1);
    }

    @Test
    public void theRestOfThePreviewDimsAndTheSubjectDoesnt() {
        view.setOutline(car(0f));
        idle(SETTLED);
        Bitmap drawn = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        drawn.eraseColor(Color.WHITE);

        view.draw(new Canvas(drawn));

        int inside = drawn.getPixel(540, 1000);
        int outside = drawn.getPixel(540, 300);
        assertEquals("the subject: " + Integer.toHexString(inside), Color.WHITE, inside);
        assertTrue("dimmed round it: " + Integer.toHexString(outside),
                Color.red(outside) < 230 && Color.red(outside) > 60);
    }

    @Test
    public void lightRunsAlongTheOutlineAndNotAcrossIt() {
        view.setOutline(car(0f));
        idle(SETTLED);
        Bitmap drawn = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        drawn.eraseColor(Color.BLACK);

        view.draw(new Canvas(drawn));

        // On the car's flank and its roof's slope, and none in the middle or far outside.
        assertTrue("lit along the flank", brightest(drawn, 230, 980, 250, 1000) > 120);
        assertTrue("lit along the roof's slope", brightest(drawn, 380, 760, 420, 800) > 120);
        assertTrue("dark inside", brightest(drawn, 520, 980, 560, 1020) < 40);
        assertTrue("dark far outside", brightest(drawn, 520, 300, 560, 340) < 40);
    }

    @Test
    public void aMaskGlowsAlongItsSubject() {
        // A mask half the view's size, opaque on a disc, mapped onto the view at twice the size.
        Bitmap mask = Bitmap.createBitmap(WIDTH / 2, HEIGHT / 2, Bitmap.Config.ALPHA_8);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.BLACK);
        new Canvas(mask).drawCircle(270, 480, 150, paint);
        Matrix toView = new Matrix();
        toView.setScale(2f, 2f);

        view.setOutline(mask, toView);
        idle(0);

        float[] target = view.outlineTarget();
        assertNotNull("the mask is traced and its outline shown", target);
        RectF bounds = bounds(target);
        assertEquals(540, bounds.centerX(), 8);
        assertEquals(960, bounds.centerY(), 8);
        assertEquals(600, bounds.width(), 24);
        assertTrue(Contour.signedArea(target, HighlightView.POINTS) > 0);
    }

    @Test
    public void anEmptyMaskLetsGo() {
        view.setOutline(car(0f));
        idle(SETTLED);

        view.setOutline(Bitmap.createBitmap(64, 64, Bitmap.Config.ALPHA_8), new Matrix());
        idle(0);

        assertNull(view.outlineTarget());
    }

    @Test
    public void aMaskTracedAfterANewerOutlineIsDropped() {
        java.util.List<Runnable> queued = new java.util.ArrayList<>();
        HighlightView.setWorker(queued::add);
        Bitmap mask = Bitmap.createBitmap(64, 64, Bitmap.Config.ALPHA_8);
        mask.eraseColor(Color.BLACK);

        view.setOutline(mask, new Matrix());
        view.setOutline(car(0f));
        queued.get(0).run();
        idle(0);

        assertEquals("the newer outline stays", 240, bounds(view.outlineTarget()).left, 2);
    }

    @Test
    public void aMatchLiftsSquaredUpIntoTheMiddle() {
        Bitmap picture = skewedPlate();

        view.setMatch(picture, PLATE, new Matrix());
        idle(SETTLED);
        draw();

        float[] drawn = view.matchDrawn();
        // Upright and centred, its longer side 0.6 of the view's shorter, as a code's is.
        float width = drawn[2] - drawn[0];
        float height = drawn[7] - drawn[1];
        assertEquals(0.6f * WIDTH, width, 2);
        assertEquals(drawn[1], drawn[3], 1);
        assertEquals(drawn[0], drawn[6], 1);
        assertEquals(WIDTH / 2f, (drawn[0] + drawn[2]) / 2f, 2);
        assertEquals(HEIGHT / 2f, (drawn[1] + drawn[7]) / 2f, 2);
        assertEquals("the plate's own shape, measured along its sides", 2.83f, width / height,
                0.05f);
        assertEquals(1, ticks);
    }

    @Test
    public void aMatchsPixelsAreDeskewed() {
        view.setMatch(skewedPlate(), PLATE, new Matrix());

        Bitmap card = view.card();
        assertNotNull(card);
        // Squared up, the plate's left half is red and its right half blue, edge to edge.
        assertEquals(Color.RED, card.getPixel(card.getWidth() / 10, card.getHeight() / 2));
        assertEquals(Color.RED, card.getPixel(card.getWidth() * 4 / 10, card.getHeight() / 10));
        assertEquals(Color.BLUE, card.getPixel(card.getWidth() * 9 / 10, card.getHeight() / 2));
        assertEquals(Color.BLUE,
                card.getPixel(card.getWidth() * 6 / 10, card.getHeight() * 9 / 10));
    }

    @Test
    public void clearedTheMatchGoesBackAndIsGone() {
        view.setMatch(skewedPlate(), PLATE, new Matrix());
        idle(SETTLED);
        draw();

        view.clearMatch();
        idle(Motion.MORPH_MILLIS + 50);
        draw();

        assertFalse(view.isShowing());
        assertNull(view.card());
    }

    @Test
    public void anOutlineWaitsForTheMatchToBeSeenThenGrowsOutOfIt() {
        view.setMatch(skewedPlate(), PLATE, new Matrix());
        idle(200);

        view.setOutline(car(0f));

        // It takes over once the match has been up for a while.
        long wait = view.outlineStartsAt() - android.view.animation.AnimationUtils
                .currentAnimationTimeMillis();
        assertEquals(HighlightView.MATCH_MILLIS - 200, wait, 20);
        assertFalse("the match goes back as it does", view.isMatchHeld());
        // And grows out of the match's corners.
        RectF seed = bounds(view.seed());
        assertEquals(400, seed.left, 1);
        assertEquals(1000, seed.top, 1);
        assertEquals(680, seed.right, 1);
        assertEquals(1140, seed.bottom, 1);

        idle(wait + SETTLED);
        draw();
        assertEquals("the match and the outline each tick as they land", 2, ticks);
        assertNotNull(view.outlineTarget());
        idle(Motion.MORPH_MILLIS);
        draw();
        assertNull("the match is gone", view.card());
    }

    @Test
    public void anOutlineLetGoBeforeItGrowsLeavesTheMatchUp() {
        view.setMatch(skewedPlate(), PLATE, new Matrix());
        idle(200);
        view.setOutline(car(0f));

        view.setOutline(null);

        assertTrue(view.isMatchHeld());
        idle(HighlightView.MATCH_MILLIS + SETTLED);
        draw();
        assertNotNull("still up", view.card());
    }

    @Test
    public void withAnimationsOffItLandsAndTicksAtOnce() {
        setDurationScale(0f);

        view.setOutline(car(0f));

        assertEquals(1, ticks);
        Bitmap drawn = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        drawn.eraseColor(Color.BLACK);
        view.draw(new Canvas(drawn));
        assertTrue(brightest(drawn, 230, 980, 250, 1000) > 120);

        view.setOutline(null);
        draw();
        assertFalse(view.isShowing());
    }

    /** A plate's corners in the picture, leaning as a plate seen from the side does. */
    private static final float[] PLATE = {400, 1000, 680, 1040, 680, 1140, 400, 1100};

    /** A picture with the plate in it, its left half red and its right half blue. */
    private static Bitmap skewedPlate() {
        Bitmap picture = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        picture.eraseColor(Color.GRAY);
        Canvas canvas = new Canvas(picture);
        Paint paint = new Paint();
        Path left = new Path();
        left.moveTo(PLATE[0], PLATE[1]);
        left.lineTo(540, 1020);
        left.lineTo(540, 1120);
        left.lineTo(PLATE[6], PLATE[7]);
        left.close();
        paint.setColor(Color.RED);
        canvas.drawPath(left, paint);
        Path right = new Path();
        right.moveTo(540, 1020);
        right.lineTo(PLATE[2], PLATE[3]);
        right.lineTo(PLATE[4], PLATE[5]);
        right.lineTo(540, 1120);
        right.close();
        paint.setColor(Color.BLUE);
        canvas.drawPath(right, paint);
        return picture;
    }

    /** A car's side, roughly: a body with a cabin on top, moved across by {@code dx}. */
    private static Path car(float dx) {
        Path path = new Path();
        path.moveTo(240 + dx, 900);
        path.lineTo(360 + dx, 880);
        path.lineTo(440 + dx, 700);
        path.lineTo(680 + dx, 700);
        path.lineTo(760 + dx, 880);
        path.lineTo(840 + dx, 900);
        path.lineTo(840 + dx, 1160);
        path.lineTo(240 + dx, 1160);
        path.close();
        return path;
    }

    private static RectF bounds(float[] points) {
        RectF bounds = new RectF(points[0], points[1], points[0], points[1]);
        for (int i = 2; i < points.length; i += 2) {
            bounds.union(points[i], points[i + 1]);
        }
        return bounds;
    }

    private void draw() {
        view.draw(new Canvas(Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)));
    }

    /** The brightest channel of any pixel in a rectangle. */
    private static int brightest(Bitmap bitmap, int left, int top, int right, int bottom) {
        int most = 0;
        for (int y = top; y < bottom; y++) {
            for (int x = left; x < right; x++) {
                int pixel = bitmap.getPixel(x, y);
                most = Math.max(most, Math.max(Color.red(pixel),
                        Math.max(Color.green(pixel), Color.blue(pixel))));
            }
        }
        return most;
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
}
