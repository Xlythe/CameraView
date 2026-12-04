package com.xlythe.view.camera.ui;

import static org.junit.Assert.assertEquals;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;

import androidx.test.core.app.ApplicationProvider;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/**
 * The one scrim: dark at the theme's share, cut round the subject in each of its ways, and drawn
 * nowhere beyond the bounds it's given. Pixels are read back from a 100 by 100 canvas whose left
 * 80 columns are the picture.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class ScrimTest {
    private final Context context = ApplicationProvider.getApplicationContext();
    private final Scrim scrim = new Scrim(context);
    private final RectF picture = new RectF(0, 0, 80, 100);

    @Test
    public void itsDarknessIsAShareOfTheThemesDimAmount() {
        float themed = Palette.themeFloat(context, android.R.attr.backgroundDimAmount, 0.6f);

        assertEquals(0.8f * themed, scrim.dim(), 1e-4f);
    }

    @Test
    public void behindSomethingLiftedItDimsTheWholeRectangle() {
        Bitmap drawn = blank();

        scrim.draw(new Canvas(drawn), new RectF(0, 0, 50, 100), 1f);

        assertEquals(Math.round(255 * scrim.dim()), Color.alpha(drawn.getPixel(10, 90)), 1);
        assertEquals("not past it", 0, Color.alpha(drawn.getPixel(70, 50)));
    }

    @Test
    public void aHoleAlongAnOutlineStaysClear() {
        Bitmap drawn = blank();
        float[] square = {20, 20, 60, 20, 60, 60, 20, 60};

        scrim.drawAround(new Canvas(drawn), picture, square, 4, 1f);

        assertClear(drawn, 40, 40);
        assertDimmed(drawn, 10, 90, 1f);
        assertClear("nothing beyond the bounds", drawn, 90, 50);
    }

    @Test
    public void overlappingHolesAreCutFromALayer() {
        Bitmap drawn = blank();
        Path holes = scrim.holes();
        Scrim.addPolygon(holes, new float[] {10, 10, 50, 10, 50, 50, 10, 50}, 4);
        Scrim.addPolygon(holes, new float[] {30, 30, 70, 30, 70, 70, 30, 70}, 4);

        scrim.drawAroundHoles(new Canvas(drawn), picture, 0.5f);

        assertClear("where they overlap", drawn, 40, 40);
        assertClear(drawn, 15, 15);
        assertDimmed(drawn, 75, 90, 0.5f);
    }

    @Test
    public void aMaskTurnedInsideOutIsTheScrimInOneDraw() {
        Bitmap drawn = blank();
        // A mask half the picture's size whose left half is the subject: inside out, the right
        // half is opaque.
        Bitmap inverse = Bitmap.createBitmap(40, 50, Bitmap.Config.ALPHA_8);
        new Canvas(inverse).drawRect(20, 0, 40, 50, new Paint());
        Matrix doubled = new Matrix();
        doubled.setScale(2, 2);

        scrim.drawInverse(new Canvas(drawn), inverse, doubled, 1f);

        assertClear(drawn, 20, 50);
        assertDimmed(drawn, 60, 50, 1f);
    }

    private static Bitmap blank() {
        return Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888);
    }

    private static void assertClear(Bitmap drawn, int x, int y) {
        assertClear("clear at " + x + ", " + y, drawn, x, y);
    }

    private static void assertClear(String message, Bitmap drawn, int x, int y) {
        assertEquals(message, 0, Color.alpha(drawn.getPixel(x, y)));
    }

    private void assertDimmed(Bitmap drawn, int x, int y, float opacity) {
        int pixel = drawn.getPixel(x, y);
        assertEquals("black", 0, pixel & 0xFFFFFF);
        assertEquals("at the scrim's darkness", Math.round(255 * opacity * scrim.dim()),
                Color.alpha(pixel), 2);
    }
}
