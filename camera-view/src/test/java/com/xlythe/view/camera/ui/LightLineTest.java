package com.xlythe.view.camera.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Path;
import android.graphics.RectF;

import androidx.test.core.app.ApplicationProvider;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/**
 * A line of light, drawn on a software canvas, where the glow is stacked strokes: a light core
 * along the line, a glow beside it, and nothing where a point is hidden.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class LightLineTest {
    private final Context context = ApplicationProvider.getApplicationContext();

    @Test
    public void aLineIsALightCoreInAColouredGlow() {
        Palette palette = new Palette(context);
        palette.setHighlight(Color.BLUE);
        LightLine line = new LightLine(context, palette);
        Bitmap drawn = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888);
        fill(line, new float[] {10, 50, 50, 50, 90, 50}, 1f);

        line.draw(new Canvas(drawn), 3, false, 0f, 4f, 12f, 1f);

        int core = drawn.getPixel(50, 50);
        assertEquals("solid along the line", 255, Color.alpha(core));
        assertTrue("and light: " + Integer.toHexString(core), Color.red(core) > 80);
        int glow = drawn.getPixel(50, 56);
        assertTrue("a glow beside it: " + Integer.toHexString(glow),
                Color.alpha(glow) > 0 && Color.alpha(glow) < 255);
        assertTrue("in the palette's colour", Color.blue(glow) >= Color.red(glow));
        assertEquals("nothing far off", 0, Color.alpha(drawn.getPixel(50, 90)));
    }

    @Test
    public void aHiddenStretchIsNotDrawn() {
        LightLine line = new LightLine(context, new Palette(context));
        Bitmap drawn = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888);
        line.ensureCapacity(9);
        float[] points = line.points();
        for (int i = 0; i < 9; i++) {
            points[i * 2] = 10 + i * 10;
            points[i * 2 + 1] = 50;
            line.widths()[i] = 1f;
            line.alphas()[i] = i < 5 ? 1f : 0f;
        }

        line.draw(new Canvas(drawn), 9, false, 0f, 4f, 12f, 1f);

        assertTrue(Color.alpha(drawn.getPixel(30, 50)) > 0);
        assertEquals("not where it's hidden", 0, Color.alpha(drawn.getPixel(80, 50)));
    }

    @Test
    public void anyPathGlowsInItsOwnColour() {
        LightLine line = new LightLine(context, new Palette(context));
        Bitmap drawn = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888);
        Path circle = new Path();
        circle.addCircle(50, 50, 30, Path.Direction.CW);

        line.drawPathGlow(new Canvas(drawn), circle, new RectF(20, 20, 80, 80), 0xFFFFD54F,
                12f, 1f);

        int glow = drawn.getPixel(50, 22);
        assertTrue("a glow on the circle: " + Integer.toHexString(glow), Color.alpha(glow) > 0);
        assertTrue("amber, not the palette's", Color.red(glow) > Color.blue(glow));
        assertEquals("nothing in the middle", 0, Color.alpha(drawn.getPixel(50, 50)));
    }

    @Test
    public void severalRunsAreDrawnAsOneLightWithNothingBetweenThem() {
        LightLine line = new LightLine(context, new Palette(context));
        Bitmap drawn = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888);
        // Two short lines on one row, with a gap between them.
        fill(line, new float[] {10, 50, 20, 50, 30, 50, 70, 50, 80, 50, 90, 50}, 1f);

        line.drawRuns(new Canvas(drawn), new int[] {3, 6}, 2, 4f, 12f, 1f);

        assertEquals("the first is drawn", 255, Color.alpha(drawn.getPixel(20, 50)));
        assertEquals("and the second", 255, Color.alpha(drawn.getPixel(80, 50)));
        assertTrue("but not joined: " + Integer.toHexString(drawn.getPixel(50, 50)),
                Color.alpha(drawn.getPixel(50, 50)) < 128);
    }

    @Test
    public void roomGrowsForALongerLine() {
        LightLine line = new LightLine(context, new Palette(context));
        float[] before = line.points();

        line.ensureCapacity(10);
        assertSame("enough already", before, line.points());
        line.ensureCapacity(1000);

        assertTrue(line.points().length >= 2000);
        assertTrue(line.phases().length >= 1000);
    }

    /** Fills a line's points, each full width and the given opacity. */
    private static void fill(LightLine line, float[] xy, float alpha) {
        int count = xy.length / 2;
        line.ensureCapacity(count);
        System.arraycopy(xy, 0, line.points(), 0, xy.length);
        for (int i = 0; i < count; i++) {
            line.widths()[i] = 1f;
            line.alphas()[i] = alpha;
            line.heats()[i] = 0f;
            line.phases()[i] = 0f;
        }
    }
}
