package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Path;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.os.Looper;
import android.os.Parcelable;
import android.util.SparseArray;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.widget.FrameLayout;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.SensorEventBuilder;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowSensor;
import org.robolectric.shadows.ShadowSensorManager;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;

/** The grid and the level CameraView draws over its preview, both off until asked for. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class GridAndLevelTest {
    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
    }

    // ---------- The grid ----------

    /** Off by default; turned on, it shows, and it survives a configuration change. */
    @Test
    public void theGridIsOffUntilAskedForAndSurvivesARestore() {
        CameraView camera = new CameraView(context);
        camera.setId(1);
        PreviewGrid grid = child(camera, PreviewGrid.class);
        assertFalse(camera.isGridEnabled());
        assertEquals(View.GONE, grid.getVisibility());

        camera.setGridEnabled(true);
        assertTrue(camera.isGridEnabled());
        assertEquals(View.VISIBLE, grid.getVisibility());

        CameraView restored = saveAndRestore(camera);
        assertTrue(restored.isGridEnabled());
        assertEquals(View.VISIBLE, child(restored, PreviewGrid.class).getVisibility());
        camera.setGridEnabled(false);
        assertEquals(View.GONE, grid.getVisibility());
    }

    /** The lines divide the part of the view the preview shows in, not the whole view. */
    @Test
    public void theGridDividesThePreviewIntoThirds() {
        PreviewGrid grid = new PreviewGrid(context);
        grid.layout(0, 0, 900, 1800);
        float[] lines = grid.getLines();
        assertEquals(300, lines[0], 0.01f);
        assertEquals(600, lines[1], 0.01f);
        assertEquals(600, lines[2], 0.01f);
        assertEquals(1200, lines[3], 0.01f);

        grid.setArea(0, 300, 900, 1500);
        lines = grid.getLines();
        assertEquals(300, lines[0], 0.01f);
        assertEquals(700, lines[2], 0.01f);
        assertEquals(1100, lines[3], 0.01f);
    }

    /** CameraView gives the grid the preview's own bounds as it lays out. */
    @Test
    public void cameraViewHandsOverThePreviewArea() {
        CameraView camera = new CameraView(context);
        camera.setPadding(0, 100, 0, 100);
        camera.setGridEnabled(true);
        camera.measure(View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1800, View.MeasureSpec.EXACTLY));
        camera.layout(0, 0, 900, 1800);
        float[] lines = child(camera, PreviewGrid.class).getLines();
        // The preview, inside the padding, is 1600 tall, starting 100 down; the grid view is
        // inside the padding too, so in its own coordinates the preview starts at its top.
        assertEquals(1600 / 3f, lines[2], 0.5f);
        assertEquals(3200 / 3f, lines[3], 0.5f);
    }

    /** The lines are the theme's colorControlNormal over a shadow, unless the layout says. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void theGridIsDrawnInTheThemeColourOrTheLayouts() {
        PreviewGrid grid = new PreviewGrid(context);
        assertEquals(PreviewGrid.themeColor(context, android.R.attr.colorControlNormal,
                PreviewGrid.FALLBACK_COLOR), grid.getLineColor());

        CameraView camera = new CameraView(context, Robolectric.buildAttributeSet()
                .addAttribute(R.attr.gridEnabled, "true")
                .addAttribute(R.attr.gridColor, "#ffff0000")
                .addAttribute(R.attr.gridLineWidth, "4px")
                .build());
        assertTrue(camera.isGridEnabled());
        PreviewGrid themed = child(camera, PreviewGrid.class);
        assertEquals(Color.RED, themed.getLineColor());
        assertEquals(4f, themed.getLineWidth(), 0.01f);

        themed.layout(0, 0, 90, 90);
        Bitmap bitmap = Bitmap.createBitmap(90, 90, Bitmap.Config.ARGB_8888);
        themed.draw(new Canvas(bitmap));
        assertEquals(Color.RED, bitmap.getPixel(30, 10));
        assertEquals(Color.RED, bitmap.getPixel(10, 60));
        assertEquals(0, bitmap.getPixel(15, 15));
    }

    // ---------- The level ----------

    /** Off by default; turned on, it shows, and it survives a configuration change. */
    @Test
    public void theLevelIsOffUntilAskedForAndSurvivesARestore() {
        CameraView camera = new CameraView(context);
        camera.setId(1);
        LevelIndicator level = child(camera, LevelIndicator.class);
        assertFalse(camera.isLevelEnabled());
        assertEquals(View.GONE, level.getVisibility());

        camera.setLevelEnabled(true);
        assertEquals(View.VISIBLE, level.getVisibility());
        assertTrue(saveAndRestore(camera).isLevelEnabled());
        camera.setLevelEnabled(false);
        assertEquals(View.GONE, level.getVisibility());

        CameraView themed = new CameraView(context, Robolectric.buildAttributeSet()
                .addAttribute(R.attr.levelEnabled, "true")
                .addAttribute(R.attr.levelColor, "#ff00ff00")
                .addAttribute(R.attr.levelActivatedColor, "#ff0000ff")
                .build());
        assertTrue(themed.isLevelEnabled());
        assertEquals(Color.GREEN, child(themed, LevelIndicator.class).getColor());
        assertEquals(Color.BLUE, child(themed, LevelIndicator.class).getLevelColor());
    }

    /**
     * Held upright in portrait and level from the first reading, it shows already joined up and
     * lit, fading in, without a tick: nothing arrived.
     */
    @Test
    public void uprightAndLevelItShowsJoinedUp() {
        LevelIndicator level = new LevelIndicator(context);
        level.update(0, 1, 0, 0);
        assertTrue(level.isLevelShown());
        assertFalse(level.isTopDown());
        assertTrue(level.isLevel());
        assertEquals(0, level.getHorizonDegrees(), 0.01f);
        assertEquals(0, level.getReferenceDegrees(), 0.01f);
        assertEquals(1, level.getUprightJoin(), 0.001f);
        assertEquals("it fades in", 0, level.getUprightAlpha(), 0.001f);
        frames(500);
        assertEquals(1, level.getUprightAlpha(), 0.001f);
        assertEquals(-1, shadowOf(level).lastHapticFeedbackPerformed());
    }

    /**
     * Rolled a few degrees clockwise, the horizon runs a few degrees anticlockwise across the
     * screen; under a degree it counts as level.
     */
    @Test
    public void rolledItFollowsTheHorizon() {
        LevelIndicator level = new LevelIndicator(context);
        float[] up = up(5, 0);
        level.update(up[0], up[1], up[2], 0);
        assertTrue(level.isLevelShown());
        assertFalse(level.isLevel());
        assertEquals(-5, level.getHorizonDegrees(), 0.01f);
        assertEquals(-5, level.getDrawnRollDegrees(), 0.01f);
        assertEquals(0, level.getUprightJoin(), 0.001f);

        up = up(-0.5f, 0);
        level.update(up[0], up[1], up[2], 0);
        assertTrue(level.isLevel());
        assertEquals(0.5f, level.getHorizonDegrees(), 0.01f);
    }

    /**
     * Between readings the drawn line eases towards the horizon over several frames, with no
     * overshoot, rather than stepping to each reading.
     */
    @Test
    public void theLineEasesTowardsTheHorizon() {
        LevelIndicator level = new LevelIndicator(context);
        float[] up = up(-8, 0);
        level.update(up[0], up[1], up[2], 0);
        frames(500);
        assertEquals(8, level.getDrawnRollDegrees(), 0.01f);

        up = up(-3, 0);
        level.update(up[0], up[1], up[2], 0);
        assertEquals("it doesn't jump", 8, level.getDrawnRollDegrees(), 0.01f);
        // Ten frames by hand, 16 ms apart.
        float last = 8;
        for (int i = 0; i < 10; i++) {
            level.onFrame(1_000_000_000L + i * 16_000_000L);
            float now = level.getDrawnRollDegrees();
            assertTrue("it moves one way, at " + now, now < last && now > 3);
            last = now;
        }
        assertTrue("most of the way after 160 ms, at " + last, last < 4.5f && last > 3.1f);
        frames(500);
        assertEquals(3, level.getDrawnRollDegrees(), 0.01f);
    }

    /**
     * Arriving at level, the line straightens and grows into the marks and the phone ticks once.
     * Wobbling within the margin neither comes apart nor ticks again; leaving undoes the join
     * without a tick; arriving again ticks again.
     */
    @Test
    public void arrivingAtLevelJoinsUpAndTicksOnce() {
        LevelIndicator level = new LevelIndicator(context);
        float[] up = up(5, 0);
        level.update(up[0], up[1], up[2], 0);
        frames(500);
        assertEquals(-1, shadowOf(level).lastHapticFeedbackPerformed());

        up = up(0.4f, 0);
        level.update(up[0], up[1], up[2], 0);
        assertTrue(level.isLevel());
        assertEquals(HapticFeedbackConstants.CLOCK_TICK,
                shadowOf(level).lastHapticFeedbackPerformed());
        // Two frames by hand, 1/60 s and then 50 ms: about a third of the way at that rate.
        level.onFrame(1_000_000_000L);
        level.onFrame(1_050_000_000L);
        assertTrue("joining, part way: " + level.getUprightJoin(),
                level.getUprightJoin() > 0.2f && level.getUprightJoin() < 0.9f);
        frames(500);
        assertEquals(1, level.getUprightJoin(), 0.001f);
        assertEquals("it straightens", 0, level.getDrawnRollDegrees(), 0.01f);

        // Robolectric keeps only the last tick, so it is cleared to see whether another comes.
        ReflectionHelpers.setField(shadowOf(level), "hapticFeedbackPerformed", -1);
        for (float roll : new float[] {1.2f, -1.4f, 0.8f, -1.3f}) {
            up = up(roll, 0);
            level.update(up[0], up[1], up[2], 0);
            assertTrue("level within the margin at " + roll, level.isLevel());
        }
        up = up(3, 0);
        level.update(up[0], up[1], up[2], 0);
        assertFalse(level.isLevel());
        frames(500);
        assertEquals(0, level.getUprightJoin(), 0.001f);
        assertEquals(-3, level.getDrawnRollDegrees(), 0.01f);
        assertEquals("no tick for wobbling or leaving", -1,
                shadowOf(level).lastHapticFeedbackPerformed());

        up = up(-0.2f, 0);
        level.update(up[0], up[1], up[2], 0);
        assertEquals(HapticFeedbackConstants.CLOCK_TICK,
                shadowOf(level).lastHapticFeedbackPerformed());
    }

    /**
     * It lights within a degree, and once lit holds on to 1.5 degrees, so a hand at the
     * threshold doesn't make it flicker.
     */
    @Test
    public void levelHasAMargin() {
        LevelIndicator level = new LevelIndicator(context);
        float[][] steps = {{2, 0}, {0.9f, 1}, {1.4f, 1}, {1.6f, 0}, {1.2f, 0}, {0.9f, 1}};
        for (float[] step : steps) {
            float[] up = up(step[0], 0);
            level.update(up[0], up[1], up[2], 0);
            assertEquals("at " + step[0] + " degrees", step[1] == 1, level.isLevel());
        }
    }

    /** Rolled too far from portrait or landscape, it hides. */
    @Test
    public void rolledFarItHides() {
        LevelIndicator level = new LevelIndicator(context);
        float[] up = up(35, 0);
        level.update(up[0], up[1], up[2], 0);
        assertFalse(level.isLevelShown());
        assertFalse(level.isTopDown());
    }

    /**
     * Leaning more than 10 degrees from upright it hides; once shown, it holds on a little
     * longer, so it does not flicker at the edge.
     */
    @Test
    public void leaningItHidesWithAMargin() {
        LevelIndicator level = new LevelIndicator(context);
        float[] up = up(0, 11);
        level.update(up[0], up[1], up[2], 0);
        assertFalse(level.isLevelShown());

        up = up(0, 9);
        level.update(up[0], up[1], up[2], 0);
        assertTrue(level.isLevelShown());
        up = up(0, 11);
        level.update(up[0], up[1], up[2], 0);
        assertTrue("it holds on within the margin", level.isLevelShown());
        up = up(0, 13);
        level.update(up[0], up[1], up[2], 0);
        assertFalse(level.isLevelShown());
        assertFalse("halfway down is neither", level.isTopDown());
    }

    /**
     * Pointed at a table, the crosshairs show, the moving one where straight down is: with the
     * phone's top raised 10 degrees, 10 degrees down the screen. Flat, it joins up, lights and
     * ticks. Within 20 degrees of flat it shows, holding on to 22 once shown.
     */
    @Test
    public void pointingDownItShowsTheCrosshairs() {
        LevelIndicator level = new LevelIndicator(context);
        float[] up = up(0, 69);
        level.update(up[0], up[1], up[2], 0);
        assertFalse("21 degrees from flat is too far", level.isTopDown());

        up = up(0, 80);
        level.update(up[0], up[1], up[2], 0);
        assertTrue(level.isTopDown());
        assertFalse(level.isLevelShown());
        assertFalse(level.isLevel());
        assertEquals(0, level.getCrossAcrossDegrees(), 0.01f);
        assertEquals(10, level.getCrossDownDegrees(), 0.01f);
        assertEquals(0, level.getFlatJoin(), 0.001f);

        up = up(0, 69);
        level.update(up[0], up[1], up[2], 0);
        assertTrue("it holds on within the margin", level.isTopDown());
        up = up(0, 67);
        level.update(up[0], up[1], up[2], 0);
        assertFalse(level.isTopDown());

        up = up(0, 85);
        level.update(up[0], up[1], up[2], 0);
        level.update(0, 0, 1, 0);
        assertTrue(level.isTopDown());
        assertTrue(level.isLevel());
        assertEquals(HapticFeedbackConstants.CLOCK_TICK,
                shadowOf(level).lastHapticFeedbackPerformed());
        frames(500);
        assertEquals(1, level.getFlatJoin(), 0.001f);
        assertEquals(0, level.getCrossDownDegrees(), 0.01f);
    }

    /**
     * Pointed at the ceiling, the crosshairs show too, the moving one where straight up is; and
     * in a turned activity the moving one still goes the way the scene does.
     */
    @Test
    public void theCrosshairsFollowTheSceneEitherWayUp() {
        LevelIndicator level = new LevelIndicator(context);
        // Facing the ceiling with the phone's top raised 10 degrees: up is behind the screen.
        double tilt = Math.toRadians(10);
        level.update(0, (float) Math.sin(tilt), (float) -Math.cos(tilt), 0);
        assertTrue(level.isTopDown());
        assertEquals(0, level.getCrossAcrossDegrees(), 0.01f);
        assertEquals("straight up is up the screen", -10, level.getCrossDownDegrees(), 0.01f);

        // Facing the floor in landscape, the activity turned with it, and the edge that is now
        // the top of the screen - the device's right - raised.
        LevelIndicator turned = new LevelIndicator(context);
        turned.update((float) Math.sin(tilt), 0, (float) Math.cos(tilt), 90);
        assertEquals(0, turned.getCrossAcrossDegrees(), 0.01f);
        assertEquals(10, turned.getCrossDownDegrees(), 0.01f);
    }

    /** Going from upright to pointing down, one fades out as the other fades in. */
    @Test
    public void itFadesBetweenModes() {
        LevelIndicator level = new LevelIndicator(context);
        level.update(0, 1, 0, 0);
        frames(500);
        assertEquals(1, level.getUprightAlpha(), 0.001f);

        level.update(0, 0, 1, 0);
        level.onFrame(1_000_000_000L);
        level.onFrame(1_040_000_000L);
        float upright = level.getUprightAlpha();
        float topDown = level.getTopDownAlpha();
        assertTrue("both part way: " + upright + ", " + topDown,
                upright > 0.05f && upright < 0.95f && topDown > 0.05f && topDown < 0.95f);
        frames(500);
        assertEquals(0, level.getUprightAlpha(), 0.001f);
        assertEquals(1, level.getTopDownAlpha(), 0.001f);
        assertEquals("the line holds while it fades", 1, level.getUprightJoin(), 0.001f);
    }

    /** With the system's animator duration scale at 0, it shows only where it ends up. */
    @Test
    public void withoutAnimationItJumpsToTheEnd() {
        setAnimatorDurationScale(0);
        try {
            LevelIndicator level = new LevelIndicator(context);
            float[] up = up(5, 0);
            level.update(up[0], up[1], up[2], 0);
            assertEquals(1, level.getUprightAlpha(), 0f);
            up = up(0.5f, 0);
            level.update(up[0], up[1], up[2], 0);
            assertEquals(1, level.getUprightJoin(), 0f);
            assertEquals(0, level.getDrawnRollDegrees(), 0f);
            level.update(0, 0, 1, 0);
            assertEquals(0, level.getUprightAlpha(), 0f);
            assertEquals(1, level.getTopDownAlpha(), 0f);
        } finally {
            setAnimatorDurationScale(1);
        }
    }

    /**
     * In landscape it measures against the screen's long edge: against the view's vertical when
     * the activity stays in portrait, and against its horizontal when the activity turns too.
     */
    @Test
    public void inLandscapeItMeasuresAgainstTheLongEdge() {
        LevelIndicator level = new LevelIndicator(context);
        // Turned anticlockwise onto its side: up is along the device's x axis.
        level.update(1, 0, 0, 0);
        assertTrue(level.isLevelShown());
        assertTrue(level.isLevel());
        assertEquals(90, level.getReferenceDegrees(), 0.01f);

        level.update(1, 0, 0, 90);
        assertTrue(level.isLevel());
        assertEquals(0, level.getHorizonDegrees(), 0.01f);
        assertEquals(0, level.getReferenceDegrees(), 0.01f);

        // Upside down in portrait, as a phone held by its far end.
        level.update(0, -1, 0, 0);
        assertTrue(level.isLevelShown());
        assertEquals(180, Math.abs(level.getReferenceDegrees()), 0.01f);
    }

    /**
     * It reads the rotation vector while attached, shown and in a visible window, and stops
     * reading when any of those ends.
     */
    @Test
    public void itReadsTheSensorOnlyWhileItCanBeSeen() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        // The activity's own sensor service, which is the one the view asks.
        SensorManager sensors = (SensorManager) activity.getSystemService(Context.SENSOR_SERVICE);
        ShadowSensorManager shadow = shadowOf(sensors);
        Sensor rotation = ShadowSensor.newInstance(Sensor.TYPE_ROTATION_VECTOR);
        shadow.addSensor(rotation);
        LevelIndicator level = new LevelIndicator(activity);
        assertFalse(level.isListening());

        FrameLayout root = new FrameLayout(activity);
        activity.setContentView(root);
        root.addView(level);
        settle(level);
        assertTrue(why(level), level.isListening());
        assertTrue(shadow.hasListener(level, rotation));

        // Upright in portrait: a quarter turn about the device's x axis.
        float half = (float) Math.sqrt(0.5);
        level.onSensorChanged(SensorEventBuilder.newBuilder().setSensor(rotation)
                .setValues(new float[] {half, 0, 0, half, 0}).build());
        assertTrue(level.isLevelShown());
        assertTrue(level.isLevel());
        frames(500);
        assertEquals(1, level.getUprightAlpha(), 0.001f);

        level.setVisibility(View.GONE);
        assertFalse(level.isListening());
        assertFalse(shadow.hasListener(level));
        assertFalse("a stale reading is not shown again", level.isLevelShown());
        assertEquals(0, level.getUprightAlpha(), 0f);
        level.setVisibility(View.VISIBLE);
        assertTrue(level.isListening());
        // The app going into the background hides its window.
        level.dispatchWindowVisibilityChanged(View.GONE);
        assertFalse(level.isListening());
        level.dispatchWindowVisibilityChanged(View.VISIBLE);
        assertTrue(level.isListening());
        root.removeView(level);
        assertFalse(level.isListening());
    }

    /** Without a rotation vector it falls back to gravity, smoothing what it reads. */
    @Test
    public void itFallsBackToGravity() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        SensorManager sensors = (SensorManager) activity.getSystemService(Context.SENSOR_SERVICE);
        Sensor gravity = ShadowSensor.newInstance(Sensor.TYPE_GRAVITY);
        shadowOf(sensors).addSensor(gravity);
        LevelIndicator level = new LevelIndicator(activity);
        activity.setContentView(level);
        settle(level);
        assertTrue(why(level), shadowOf(sensors).hasListener(level, gravity));

        level.onSensorChanged(SensorEventBuilder.newBuilder().setSensor(gravity)
                .setValues(new float[] {0, 9.81f, 0}).build());
        assertTrue(level.isLevel());
        // One tilted reading moves it only part of the way.
        float[] up = up(8, 0);
        level.onSensorChanged(SensorEventBuilder.newBuilder().setSensor(gravity)
                .setValues(new float[] {up[0] * 9.81f, up[1] * 9.81f, up[2] * 9.81f}).build());
        assertTrue(level.getHorizonDegrees() < -1 && level.getHorizonDegrees() > -8);
    }

    /**
     * Drawn level, the line and the marks are one line in the level colour, gap included. Off
     * level, they are three in the ordinary colour, with the gaps open.
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void levelTheLineAndMarksAreDrawnAsOne() {
        LevelIndicator level = new LevelIndicator(context);
        level.setColors(Color.GREEN, Color.BLUE);
        level.layout(0, 0, 400, 400);
        // At mdpi the turning line reaches 60 px either side of the middle, the gaps run to 68
        // and the marks to 100.
        level.update(0, 1, 0, 0);
        Bitmap bitmap = drawn(level);
        assertBlue(bitmap.getPixel(200, 200));
        assertBlue(bitmap.getPixel(264, 200));
        assertBlue(bitmap.getPixel(136, 200));
        assertBlue(bitmap.getPixel(116, 200));
        assertBlue(bitmap.getPixel(284, 200));

        float[] up = up(10, 0);
        level.update(up[0], up[1], up[2], 0);
        bitmap = drawn(level);
        assertGreen(bitmap.getPixel(200, 200));
        assertGreen(bitmap.getPixel(116, 200));
        assertGreen(bitmap.getPixel(284, 200));
        assertNotLine("the gap is open", bitmap.getPixel(264, 200));
        // The turning line runs along the horizon, ten degrees anticlockwise.
        assertGreen(bitmap.getPixel(250, Math.round(200 - 50 * (float) Math.tan(
                Math.toRadians(10)))));
    }

    /**
     * Drawn flat, the crosshairs are one cross in the level colour, centre filled. Off flat, the
     * fixed one's centre is open and the moving one sits where straight down is.
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void flatTheCrosshairsAreDrawnAsOne() {
        LevelIndicator level = new LevelIndicator(context);
        level.setColors(Color.GREEN, Color.BLUE);
        level.layout(0, 0, 400, 400);
        level.update(0, 0, 1, 0);
        Bitmap bitmap = drawn(level);
        assertBlue(bitmap.getPixel(200, 200));
        assertBlue(bitmap.getPixel(210, 200));
        assertBlue(bitmap.getPixel(230, 200));
        assertBlue(bitmap.getPixel(200, 170));

        // The top raised 10 degrees: the moving cross is 50 px (10 degrees) down at mdpi.
        float[] up = up(0, 80);
        level.update(up[0], up[1], up[2], 0);
        bitmap = drawn(level);
        assertNotLine("the centre is open", bitmap.getPixel(200, 200));
        assertGreen(bitmap.getPixel(230, 200));
        assertGreen(bitmap.getPixel(200, 250));
        assertGreen(bitmap.getPixel(208, 250));
    }

    /**
     * Unless the layout says, it is white until level, then the theme's colorControlActivated
     * made opaque: a translucent accent would turn muddy over a scene.
     */
    @Test
    public void itIsWhiteUntilLevelThenTheOpaqueAccent() {
        LevelIndicator level = new LevelIndicator(context);
        assertEquals(Color.WHITE, level.getColor());
        int accent = PreviewGrid.themeColor(context, android.R.attr.colorControlActivated,
                PreviewGrid.themeColor(context, android.R.attr.colorAccent,
                        LevelIndicator.FALLBACK_LEVEL_COLOR));
        assertEquals(0xFF000000 | accent, level.getLevelColor());
    }

    /** Under the line is a soft dark shadow, fading pixel by pixel rather than in a step. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void theShadowIsSoftAndDark() {
        LevelIndicator level = new LevelIndicator(context);
        level.layout(0, 0, 400, 400);
        level.update(0, 1, 0, 0);
        Bitmap bitmap = drawn(level);
        // The lit line is 2.5 px wide along the middle row at mdpi; below it, the shadow.
        int last = 256;
        for (int y = 202; y <= 205; y++) {
            int shadow = bitmap.getPixel(200, y);
            assertTrue("dark at " + y + ": " + Integer.toHexString(shadow),
                    Color.red(shadow) < 30 && Color.green(shadow) < 30 && Color.blue(shadow) < 30);
            assertTrue("fading at " + y + ": " + Color.alpha(shadow) + " after " + last,
                    Color.alpha(shadow) < last && Color.alpha(shadow) > 0);
            last = Color.alpha(shadow);
        }
        assertTrue("dark enough to read: " + Color.alpha(bitmap.getPixel(200, 202)),
                Color.alpha(bitmap.getPixel(200, 202)) > 60);
    }

    /**
     * Where the canvas can't blur, the rings stack into an even fade: darkest at the line,
     * thinning out with no jump between neighbouring pixels.
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void theShadowsRingsFadeEvenly() {
        StrokeShadow shadow = new StrokeShadow(10, 14, 0.75f);
        Path path = new Path();
        path.moveTo(20, 50);
        path.lineTo(180, 50);
        Bitmap bitmap = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888);
        shadow.drawRings(new Canvas(bitmap), path, 4, 1);
        int last = Color.alpha(bitmap.getPixel(100, 50));
        assertTrue("about 3/4 dark at the line: " + last, last > 170 && last < 210);
        // The rings reach 2 + 10 + 14 px from the middle.
        for (int y = 53; y <= 76; y++) {
            int alpha = Color.alpha(bitmap.getPixel(100, y));
            assertTrue("fading at " + y + ": " + alpha + " after " + last, alpha <= last);
            assertTrue("a step at " + y + ": " + alpha + " after " + last, last - alpha < 32);
            last = alpha;
        }
        assertEquals("gone beyond its reach", 0, Color.alpha(bitmap.getPixel(100, 80)));
    }

    /** Lets the springs settle and draws the level into a new bitmap. */
    private static Bitmap drawn(LevelIndicator level) {
        frames(1000);
        Bitmap bitmap = Bitmap.createBitmap(level.getWidth(), level.getHeight(),
                Bitmap.Config.ARGB_8888);
        level.draw(new Canvas(bitmap));
        return bitmap;
    }

    private static void assertBlue(int pixel) {
        assertTrue(Integer.toHexString(pixel), Color.blue(pixel) > 200 && Color.green(pixel) < 60
                && Color.alpha(pixel) > 200);
    }

    private static void assertGreen(int pixel) {
        assertTrue(Integer.toHexString(pixel), Color.green(pixel) > 200 && Color.blue(pixel) < 60
                && Color.alpha(pixel) > 200);
    }

    /** Neither colour of line: empty, or only the halo's grey. */
    private static void assertNotLine(String what, int pixel) {
        assertTrue(what + ": " + Integer.toHexString(pixel),
                Color.green(pixel) < 60 && Color.blue(pixel) < 60);
    }

    /** Runs the main looper's frames for some milliseconds, which steps the level's springs. */
    private static void frames(long millis) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis));
    }

    /** Sets the system's animator duration scale, as developer options do. */
    private static void setAnimatorDurationScale(float scale) {
        ReflectionHelpers.callStaticMethod(ValueAnimator.class, "setDurationScale",
                ReflectionHelpers.ClassParameter.from(float.class, scale));
    }

    /**
     * Up, in the device's axes, for a phone in portrait rolled clockwise and leant back by some
     * degrees.
     */
    private static float[] up(float rollDegrees, float leanDegrees) {
        double roll = Math.toRadians(rollDegrees);
        double lean = Math.toRadians(leanDegrees);
        float inPlane = (float) Math.cos(lean);
        return new float[] {(float) (-Math.sin(roll) * inPlane),
                (float) (Math.cos(roll) * inPlane), (float) Math.sin(lean)};
    }

    /**
     * Lets the window lay out what was added to it, and says it is visible: Robolectric's window
     * never tells its views it is.
     */
    private static void settle(View view) {
        ShadowLooper.idleMainLooper();
        view.dispatchWindowVisibilityChanged(View.VISIBLE);
    }

    /** What decides whether the level reads its sensor, for a failure to explain itself. */
    private static String why(View view) {
        return "attached " + (view.getWindowToken() != null) + ", shown " + view.isShown();
    }

    private static <T extends View> T child(CameraView camera, Class<T> type) {
        for (int i = 0; i < camera.getChildCount(); i++) {
            if (type.isInstance(camera.getChildAt(i))) {
                return type.cast(camera.getChildAt(i));
            }
        }
        throw new AssertionError("CameraView has no " + type.getSimpleName());
    }

    private CameraView saveAndRestore(CameraView source) {
        SparseArray<Parcelable> state = new SparseArray<>();
        source.saveHierarchyState(state);
        CameraView restored = new CameraView(context);
        restored.setId(source.getId());
        restored.restoreHierarchyState(state);
        return restored;
    }
}
