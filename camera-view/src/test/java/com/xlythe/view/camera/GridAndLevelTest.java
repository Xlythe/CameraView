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
import android.view.ContextThemeWrapper;
import android.view.View;
import android.widget.FrameLayout;

import com.xlythe.view.camera.ui.Haptics;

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
import java.util.Arrays;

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
        // It fades out first, with the language's fade.
        ShadowLooper.idleMainLooper(250, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertEquals(View.GONE, grid.getVisibility());
    }

    /** The grid fades in and out, rather than blinking on and off. */
    @Test
    public void theGridFadesInAndOut() {
        PreviewGrid grid = new PreviewGrid(context);
        grid.setVisibility(View.GONE);

        grid.setShown(true);
        assertEquals(View.VISIBLE, grid.getVisibility());
        assertEquals("transparent as it starts", 0f, grid.getAlpha(), 0.01f);
        ShadowLooper.idleMainLooper(250, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertEquals("then opaque", 1f, grid.getAlpha(), 0.01f);

        grid.setShown(false);
        assertEquals("still there as it fades", View.VISIBLE, grid.getVisibility());
        ShadowLooper.idleMainLooper(250, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertEquals(View.GONE, grid.getVisibility());
    }

    /** The level fades in and out with the language's fade, and at once with animations off. */
    @Test
    public void theLevelFadesInAndOut() {
        LevelIndicator level = new LevelIndicator(context);
        level.setVisibility(View.GONE);

        level.setShown(true);
        assertEquals(View.VISIBLE, level.getVisibility());
        assertEquals("transparent as it starts", 0f, level.getAlpha(), 0.01f);
        ShadowLooper.idleMainLooper(250, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertEquals("then opaque", 1f, level.getAlpha(), 0.01f);

        level.setShown(false);
        assertEquals("still there as it fades", View.VISIBLE, level.getVisibility());
        ShadowLooper.idleMainLooper(100, java.util.concurrent.TimeUnit.MILLISECONDS);
        level.setShown(true);
        ShadowLooper.idleMainLooper(250, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertEquals("shown again mid-fade, it stays", View.VISIBLE, level.getVisibility());
        assertEquals(1f, level.getAlpha(), 0.01f);

        setAnimatorDurationScale(0);
        try {
            level.setShown(false);
            ShadowLooper.idleMainLooper();
            assertEquals("gone at once with animations off", View.GONE, level.getVisibility());
        } finally {
            setAnimatorDurationScale(1);
        }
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
        // It fades out first, with the language's fade.
        assertEquals(View.VISIBLE, level.getVisibility());
        ShadowLooper.idleMainLooper(250, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertEquals(View.GONE, level.getVisibility());

        CameraView themed = new CameraView(context, Robolectric.buildAttributeSet()
                .addAttribute(R.attr.levelEnabled, "true")
                .addAttribute(R.attr.levelColor, "#ff00ff00")
                .addAttribute(R.attr.levelActivatedColor, "#ff0000ff")
                .addAttribute(R.attr.levelGuideColor, "#ffff00ff")
                .build());
        assertTrue(themed.isLevelEnabled());
        assertEquals(Color.GREEN, child(themed, LevelIndicator.class).getColor());
        assertEquals(Color.BLUE, child(themed, LevelIndicator.class).getLevelColor());
        assertEquals(Color.MAGENTA, child(themed, LevelIndicator.class).getGuideColor());
    }

    /**
     * Held upright in portrait and level from the first reading, it shows already lit, fading in,
     * without a tick: nothing arrived.
     */
    @Test
    public void uprightAndLevelItShowsLit() {
        LevelIndicator level = new LevelIndicator(context);
        level.update(0, 1, 0, 0);
        assertTrue(level.isLevelShown());
        assertFalse(level.isTopDown());
        assertTrue(level.isLevel());
        assertTrue(level.isPitchLevel());
        assertEquals(0, level.getHorizonDegrees(), 0.01f);
        assertEquals(0, level.getReferenceDegrees(), 0.01f);
        assertEquals(1, level.getRollLit(), 0.001f);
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
        assertEquals(0, level.getRollLit(), 0.001f);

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
     * Arriving at level, the line settles onto the marks, the level lights, and the phone ticks
     * once. Wobbling within the margin neither goes out nor ticks again; leaving puts it out
     * without a tick; arriving again ticks again.
     */
    @Test
    public void arrivingAtLevelLightsUpAndTicksOnce() {
        LevelIndicator level = new LevelIndicator(context);
        float[] up = up(5, 0);
        level.update(up[0], up[1], up[2], 0);
        frames(500);
        assertEquals(-1, shadowOf(level).lastHapticFeedbackPerformed());

        up = up(0.4f, 0);
        level.update(up[0], up[1], up[2], 0);
        assertTrue(level.isLevel());
        assertEquals(Haptics.foundFeedback(),
                shadowOf(level).lastHapticFeedbackPerformed());
        // Two frames by hand, 1/60 s and then 50 ms: about a third of the way at that rate.
        level.onFrame(1_000_000_000L);
        level.onFrame(1_050_000_000L);
        assertTrue("lighting, part way: " + level.getRollLit(),
                level.getRollLit() > 0.2f && level.getRollLit() < 0.9f);
        frames(500);
        assertEquals(1, level.getRollLit(), 0.001f);
        assertEquals("it settles onto the marks", 0, level.getDrawnRollDegrees(), 0.01f);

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
        assertEquals(0, level.getRollLit(), 0.001f);
        assertEquals(-3, level.getDrawnRollDegrees(), 0.01f);
        assertEquals("no tick for wobbling or leaving", -1,
                shadowOf(level).lastHapticFeedbackPerformed());

        up = up(-0.2f, 0);
        level.update(up[0], up[1], up[2], 0);
        assertEquals(Haptics.foundFeedback(),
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

    /**
     * Rolled past 10 degrees it fades with the roll, eased at both ends, and is gone by 20: no
     * cut at a threshold.
     */
    @Test
    public void rollingFarItFadesOut() {
        assertEquals(1, LevelIndicator.rollFade(10), 0);
        assertEquals(0.5f, LevelIndicator.rollFade(-15), 0.001f);
        assertEquals(0, LevelIndicator.rollFade(20), 0);
        assertTrue(LevelIndicator.rollFade(11) > 0.97f && LevelIndicator.rollFade(19) < 0.03f);
        float last = 1;
        for (float roll = 10; roll <= 20; roll += 0.5f) {
            float fade = LevelIndicator.rollFade(roll);
            assertTrue("fading at " + roll, fade <= last && last - fade < 0.08f);
            last = fade;
        }

        LevelIndicator level = new LevelIndicator(context);
        float[] up = up(15, 0);
        level.update(up[0], up[1], up[2], 0);
        frames(500);
        assertTrue(level.isLevelShown());
        assertEquals(0.5f, level.getUprightAlpha(), 0.01f);
        up = up(30, 0);
        level.update(up[0], up[1], up[2], 0);
        frames(500);
        assertEquals(0, level.getUprightAlpha(), 0);
    }

    /**
     * Leaning more than 10 degrees from upright - the camera pointing up or down - it hides;
     * once shown, it holds on a little longer, so it does not flicker at the edge.
     */
    @Test
    public void leaningItHidesWithAMargin() {
        LevelIndicator level = new LevelIndicator(context);
        float[] up = up(0, 11);
        level.update(up[0], up[1], up[2], 0);
        assertFalse(level.isLevelShown());

        up = up(0, -9);
        level.update(up[0], up[1], up[2], 0);
        assertTrue(level.isLevelShown());
        up = up(0, -11);
        level.update(up[0], up[1], up[2], 0);
        assertTrue("it holds on within the margin", level.isLevelShown());
        up = up(0, -13);
        level.update(up[0], up[1], up[2], 0);
        assertFalse(level.isLevelShown());
        assertFalse("halfway down is neither", level.isTopDown());
    }

    /**
     * The dash nearest the pitch lights, counted from the middle, above it as the camera points
     * down: 10 degrees to the outermost, which stands for anything further.
     */
    @Test
    public void theNearestDashLightsAcrossTheRange() {
        float[][] steps = {{2, -1}, {4.5f, -1}, {6, -2}, {9, -3}, {11, -3}, {-2, 1}, {-6, 2},
                {-9.5f, 3}, {1.2f, -1}, {-1.2f, 1}};
        for (float[] step : steps) {
            LevelIndicator level = new LevelIndicator(context);
            // Into the upright level first, so 11 degrees holds on within the margin.
            float[] up = up(3, Math.signum(step[0]) * 9);
            level.update(up[0], up[1], up[2], 0);
            up = up(3, step[0]);
            level.update(up[0], up[1], up[2], 0);
            assertEquals("at " + step[0] + " degrees", (int) step[1], level.getLitDash());
            frames(500);
            for (int dash = -3; dash <= 3; dash++) {
                assertEquals("dash " + dash + " at " + step[0] + " degrees",
                        dash == step[1] ? 1 : 0, level.getDashLit(dash), 0.001f);
            }
        }
    }

    /**
     * A dash lit holds on until the pitch is a little past halfway to the next, so a hand between
     * two doesn't make them flicker.
     */
    @Test
    public void theLitDashHasAMargin() {
        LevelIndicator level = new LevelIndicator(context);
        // Halfway between the first and second dashes is 5 degrees.
        float[][] steps = {{4.9f, -1}, {5.3f, -1}, {5.6f, -2}, {4.7f, -2}, {4.4f, -1}};
        for (float[] step : steps) {
            float[] up = up(0, step[0]);
            level.update(up[0], up[1], up[2], 0);
            assertEquals("at " + step[0] + " degrees", (int) step[1], level.getLitDash());
        }
    }

    /**
     * Within a degree of pointing level, held to 1.5, the middle dash lights in the level colour
     * and no guide dash does, without a tick: only the roll ticks.
     */
    @Test
    public void pointingLevelLightsTheMiddleNotTheGuide() {
        LevelIndicator level = new LevelIndicator(context);
        float[] up = up(3, 4);
        level.update(up[0], up[1], up[2], 0);
        assertEquals(-1, level.getLitDash());
        float[][] steps = {{0.6f, 0}, {1.3f, 0}, {1.6f, -1}, {1.2f, -1}, {-0.8f, 0}};
        for (float[] step : steps) {
            up = up(3, step[0]);
            level.update(up[0], up[1], up[2], 0);
            assertEquals("at " + step[0] + " degrees", (int) step[1], level.getLitDash());
            assertEquals(step[1] == 0, level.isPitchLevel());
        }
        frames(500);
        assertEquals(1, level.getDashLit(0), 0.001f);
        for (int dash : new int[] {-3, -2, -1, 1, 2, 3}) {
            assertEquals("dash " + dash, 0, level.getDashLit(dash), 0.001f);
        }
        assertEquals("no tick for pointing level", -1,
                shadowOf(level).lastHapticFeedbackPerformed());
    }

    /**
     * Pitch lights whatever the roll: off level, level, and half faded with the roll alike.
     */
    @Test
    public void pitchLightsWhateverTheRoll() {
        for (float roll : new float[] {0.3f, 3, 15}) {
            LevelIndicator level = new LevelIndicator(context);
            float[] up = up(roll, 0.4f);
            level.update(up[0], up[1], up[2], 0);
            frames(500);
            assertEquals("pointing level at roll " + roll, 0, level.getLitDash());
            assertEquals(1, level.getDashLit(0), 0.001f);
            up = up(roll, -6);
            level.update(up[0], up[1], up[2], 0);
            frames(500);
            assertEquals("pointing up at roll " + roll, 2, level.getLitDash());
            assertEquals(1, level.getDashLit(2), 0.001f);
            assertEquals(0, level.getDashLit(0), 0.001f);
        }
    }

    /**
     * Pointed at a table, the top-down level shows, the dot where straight down is: with the
     * phone's top raised 10 degrees, 10 degrees down the screen. Flat, it lights and ticks.
     * Within 20 degrees of flat it shows, holding on to 22 once shown.
     */
    @Test
    public void pointingDownItShowsTheDot() {
        LevelIndicator level = new LevelIndicator(context);
        float[] up = up(0, 69);
        level.update(up[0], up[1], up[2], 0);
        assertFalse("21 degrees from flat is too far", level.isTopDown());

        up = up(0, 80);
        level.update(up[0], up[1], up[2], 0);
        assertTrue(level.isTopDown());
        assertFalse(level.isLevelShown());
        assertFalse(level.isLevel());
        assertEquals(0, level.getDotAcrossDegrees(), 0.01f);
        assertEquals(10, level.getDotDownDegrees(), 0.01f);
        assertEquals(0, level.getFlatLit(), 0.001f);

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
        assertEquals(Haptics.foundFeedback(),
                shadowOf(level).lastHapticFeedbackPerformed());
        frames(500);
        assertEquals(1, level.getFlatLit(), 0.001f);
        assertEquals(0, level.getDotDownDegrees(), 0.01f);
    }

    /**
     * Pointed at the ceiling, the top-down level shows too, the dot where straight up is; and in
     * a turned activity the dot still goes the way the scene does.
     */
    @Test
    public void theDotFollowsTheSceneEitherWayUp() {
        LevelIndicator level = new LevelIndicator(context);
        // Facing the ceiling with the phone's top raised 10 degrees: up is behind the screen.
        double tilt = Math.toRadians(10);
        level.update(0, (float) Math.sin(tilt), (float) -Math.cos(tilt), 0);
        assertTrue(level.isTopDown());
        assertEquals(0, level.getDotAcrossDegrees(), 0.01f);
        assertEquals("straight up is up the screen", -10, level.getDotDownDegrees(), 0.01f);

        // Facing the floor in landscape, the activity turned with it, and the edge that is now
        // the top of the screen - the device's right - raised.
        LevelIndicator turned = new LevelIndicator(context);
        turned.update((float) Math.sin(tilt), 0, (float) Math.cos(tilt), 90);
        assertEquals(0, turned.getDotAcrossDegrees(), 0.01f);
        assertEquals(10, turned.getDotDownDegrees(), 0.01f);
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
        assertEquals("the upright level holds while it fades", 1, level.getRollLit(), 0.001f);
    }

    /** With the system's animator duration scale at 0, it shows only where it ends up. */
    @Test
    public void withoutAnimationItJumpsToTheEnd() {
        setAnimatorDurationScale(0);
        try {
            LevelIndicator level = new LevelIndicator(context);
            float[] up = up(5, 3);
            level.update(up[0], up[1], up[2], 0);
            assertEquals(1, level.getUprightAlpha(), 0f);
            up = up(0.5f, 3);
            level.update(up[0], up[1], up[2], 0);
            assertEquals(1, level.getRollLit(), 0f);
            assertEquals(0, level.getDrawnRollDegrees(), 0f);
            assertEquals("the dash nearest 3 degrees down", 1, level.getDashLit(-1), 0f);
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
     * Turning from portrait to landscape it measures against the new edge without swinging the
     * line round through level: it has faded with the roll by then.
     */
    @Test
    public void turningIntoLandscapeDoesNotSwingTheLine() {
        LevelIndicator level = new LevelIndicator(context);
        float[] up = up(44, 0);
        level.update(up[0], up[1], up[2], 0);
        frames(500);
        assertEquals(-44, level.getDrawnRollDegrees(), 0.01f);
        up = up(46, 0);
        level.update(up[0], up[1], up[2], 0);
        assertEquals(-90, level.getReferenceDegrees(), 0.01f);
        assertEquals(44, level.getDrawnRollDegrees(), 0.01f);
        assertEquals(0, level.getUprightAlpha(), 0);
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
     * Drawn level and pointing level, the horizon line lies on the fixed marks in the level
     * colour, with the middle dash over it, inside the ring. Rolled, the line turns away from the
     * marks in the ordinary colour, but the middle dash stays lit: it doesn't wait for the roll.
     * The ring is open where the marks run through it.
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void levelTheLineLiesOnTheMarksLit() {
        LevelIndicator level = new LevelIndicator(context);
        level.setColors(Color.GREEN, Color.BLUE);
        // Odd, so the middle is a pixel's middle: at mdpi the ring has a 34 px radius, the
        // marks run 29 to 48 px out, and the ladder's dashes are 5.7 px apart.
        level.layout(0, 0, 401, 401);
        level.update(0, 1, 0, 0);
        Bitmap bitmap = drawn(level);
        assertTinted("the middle", Color.BLUE, bitmap.getPixel(200, 200));
        assertTinted("the right mark", Color.BLUE, bitmap.getPixel(238, 200));
        assertTinted("the left mark", Color.BLUE, bitmap.getPixel(162, 200));
        assertTinted("the second dash up", Color.GREEN, bitmap.getPixel(200, 189));
        assertTinted("the ring's top", Color.GREEN, bitmap.getPixel(200, 166));
        assertTinted("the ring below the opening", Color.GREEN, bitmap.getPixel(232, 211));
        assertNotLine("the opening", bitmap.getPixel(234, 203));

        float[] up = up(10, 0);
        level.update(up[0], up[1], up[2], 0);
        bitmap = drawn(level);
        assertTinted("the middle dash", Color.BLUE, bitmap.getPixel(200, 200));
        assertTinted("the right mark", Color.GREEN, bitmap.getPixel(238, 200));
        // The horizon line runs ten degrees anticlockwise, away from the marks.
        assertTinted("the line", Color.GREEN, bitmap.getPixel(240,
                Math.round(200 - 39.5f * (float) Math.tan(Math.toRadians(10)))));
    }

    /**
     * Drawn rolled and pointing down, the dash nearest the pitch is in the guide colour and the
     * middle shows only the line; pointing level, the middle dash is in the level colour and no
     * dash in the guide colour.
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void theNearestDashIsDrawnInTheGuideColour() {
        LevelIndicator level = new LevelIndicator(context);
        level.setColors(Color.RED, Color.BLUE);
        level.setGuideColor(Color.GREEN);
        level.layout(0, 0, 401, 401);
        float[] up = up(3, 20 / 3f);
        level.update(up[0], up[1], up[2], 0);
        Bitmap bitmap = drawn(level);
        assertTinted("the second dash up", Color.GREEN, bitmap.getPixel(200, 189));
        assertTinted("the first dash up", Color.RED, bitmap.getPixel(200, 194));
        assertTinted("the line in the middle", Color.RED, bitmap.getPixel(200, 200));

        up = up(3, 0.3f);
        level.update(up[0], up[1], up[2], 0);
        bitmap = drawn(level);
        assertTinted("the middle dash", Color.BLUE, bitmap.getPixel(200, 200));
        for (int y : new int[] {183, 189, 194, 206, 211, 217}) {
            assertTinted("the dash at " + y, Color.RED, bitmap.getPixel(200, y));
        }
    }

    /**
     * Drawn flat, the dot fills the target in the level colour, and the ring lights. Off flat,
     * the target is empty and the dot sits where straight down is.
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void flatTheDotFillsTheTarget() {
        LevelIndicator level = new LevelIndicator(context);
        level.setColors(Color.GREEN, Color.BLUE);
        level.layout(0, 0, 401, 401);
        level.update(0, 0, 1, 0);
        Bitmap bitmap = drawn(level);
        assertTinted("the dot", Color.BLUE, bitmap.getPixel(200, 200));
        assertTinted("the target", Color.BLUE, bitmap.getPixel(200, 193));
        assertTinted("the ring", Color.BLUE, bitmap.getPixel(200, 166));

        // The top raised 10 degrees: the dot is 33 px (10 degrees) down at mdpi.
        float[] up = up(0, 80);
        level.update(up[0], up[1], up[2], 0);
        bitmap = drawn(level);
        assertNotLine("the target's middle", bitmap.getPixel(200, 200));
        assertTinted("the target", Color.GREEN, bitmap.getPixel(200, 193));
        assertTinted("the dot", Color.GREEN, bitmap.getPixel(200, 233));
        assertTinted("the dot's edge", Color.GREEN, bitmap.getPixel(202, 233));
    }

    /**
     * Unless the layout says, it is white until aligned, then amber whatever the theme's accent,
     * with a lime guide; the layout's colours still win.
     */
    @Test
    public void itIsWhiteThenAmberWhateverTheTheme() {
        for (int theme : new int[] {android.R.style.Theme_Material,
                android.R.style.Theme_Material_Light, android.R.style.Theme_DeviceDefault}) {
            Context themed = new ContextThemeWrapper(context, theme);
            LevelIndicator level = new LevelIndicator(themed);
            assertEquals(Color.WHITE, level.getColor());
            assertEquals("theme " + theme, 0xFFF7CD47, level.getLevelColor());
            assertEquals(0xFFBCFD5A, level.getGuideColor());

            CameraView camera = new CameraView(themed, Robolectric.buildAttributeSet()
                    .addAttribute(R.attr.levelActivatedColor, "#ff0000ff")
                    .addAttribute(R.attr.levelGuideColor, "#ffff00ff")
                    .build());
            assertEquals(Color.BLUE, child(camera, LevelIndicator.class).getLevelColor());
            assertEquals(Color.MAGENTA, child(camera, LevelIndicator.class).getGuideColor());
        }
    }

    /** Under the line is a soft dark shadow, fading pixel by pixel rather than in a step. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void theShadowIsSoftAndDark() {
        LevelIndicator level = new LevelIndicator(context);
        level.layout(0, 0, 401, 401);
        level.update(0, 1, 0, 0);
        Bitmap bitmap = drawn(level);
        // The lit line is 1.5 px wide along the middle row at mdpi; below it, clear of the
        // ladder and the ring, the shadow.
        int[] alphas = new int[3];
        for (int i = 0; i < alphas.length; i++) {
            int shadow = bitmap.getPixel(220, 202 + i);
            assertTrue("dark at " + (202 + i) + ": " + Integer.toHexString(shadow),
                    Color.red(shadow) < 30 && Color.green(shadow) < 30 && Color.blue(shadow) < 30);
            alphas[i] = Color.alpha(shadow);
        }
        assertTrue(Arrays.toString(alphas), alphas[0] > 30 && alphas[0] > alphas[1]
                && alphas[1] > alphas[2] && alphas[2] < 25);
    }

    /** Lets the springs settle and draws the level into a new bitmap. */
    private static Bitmap drawn(LevelIndicator level) {
        frames(1000);
        Bitmap bitmap = Bitmap.createBitmap(level.getWidth(), level.getHeight(),
                Bitmap.Config.ARGB_8888);
        level.draw(new Canvas(bitmap));
        return bitmap;
    }

    /**
     * That a pixel is drawn in a colour - pure red, green or blue - if blended with the shadow
     * or partly covered: that channel stands well clear of the other two.
     */
    private static void assertTinted(String what, int color, int pixel) {
        int[] channels = {Color.red(pixel), Color.green(pixel), Color.blue(pixel)};
        int want = color == Color.BLUE ? 2 : color == Color.RED ? 0 : 1;
        int other = Math.max(channels[(want + 1) % 3], channels[(want + 2) % 3]);
        assertTrue(what + ": " + Integer.toHexString(pixel),
                Color.alpha(pixel) > 40 && channels[want] - other > 100);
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
