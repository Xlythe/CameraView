package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.os.Parcelable;
import android.util.SparseArray;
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

    /** Held upright in portrait and level, it shows, snapped and lit. */
    @Test
    public void uprightAndLevelItShowsLit() {
        LevelIndicator level = new LevelIndicator(context);
        level.update(0, 1, 0, 0);
        assertTrue(level.isLevelShown());
        assertTrue(level.isLevel());
        assertEquals(0, level.getHorizonDegrees(), 0.01f);
        assertEquals(0, level.getReferenceDegrees(), 0.01f);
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

        up = up(-0.5f, 0);
        level.update(up[0], up[1], up[2], 0);
        assertTrue(level.isLevel());
        assertEquals(0.5f, level.getHorizonDegrees(), 0.01f);
    }

    /** Rolled too far from portrait or landscape, it hides. */
    @Test
    public void rolledFarItHides() {
        LevelIndicator level = new LevelIndicator(context);
        float[] up = up(35, 0);
        level.update(up[0], up[1], up[2], 0);
        assertFalse(level.isLevelShown());
    }

    /**
     * Leaning more than 10 degrees from upright, or pointing down at a table, it hides; once
     * shown, it holds on a little longer, so it does not flicker at the edge.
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

        // Flat on a table, pointing down.
        level.update(0, 0, 1, 0);
        assertFalse(level.isLevelShown());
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

        level.setVisibility(View.GONE);
        assertFalse(level.isListening());
        assertFalse(shadow.hasListener(level));
        assertFalse("a stale reading is not shown again", level.isLevelShown());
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

    /** Drawn level, it is in the level colour; tilted, in the ordinary one. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void itIsDrawnLitOnlyWhenLevel() {
        LevelIndicator level = new LevelIndicator(context);
        level.setColors(Color.GREEN, Color.BLUE);
        level.layout(0, 0, 400, 400);
        level.update(0, 1, 0, 0);
        level.animate().cancel();
        level.setAlpha(1f);
        Bitmap bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888);
        level.draw(new Canvas(bitmap));
        // The line is thinner than a pixel at this density, so it is blended into its row.
        int lit = bitmap.getPixel(200, 200);
        assertTrue(Integer.toHexString(lit), Color.blue(lit) > 160 && Color.green(lit) < 60);

        float[] up = up(10, 0);
        level.update(up[0], up[1], up[2], 0);
        bitmap.eraseColor(0);
        level.draw(new Canvas(bitmap));
        int tilted = bitmap.getPixel(200, 200);
        assertTrue(Integer.toHexString(tilted),
                Color.green(tilted) > 160 && Color.blue(tilted) < 60);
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
