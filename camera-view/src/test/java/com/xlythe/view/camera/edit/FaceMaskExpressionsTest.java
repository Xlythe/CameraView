package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;

import android.graphics.Bitmap;
import android.graphics.Color;

import com.xlythe.view.camera.gl.FaceMask;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/**
 * A picture's face mask with expressions: each face's texture is the mask's own faded into each
 * expression's as far as that face makes it, as the GPU mixes them live.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 37)
public class FaceMaskExpressionsTest {
    @Test
    public void aFaceMakingNoExpressionWearsTheMasksOwnTexture() {
        FaceMask mask = new FaceMask(solid(Color.RED));
        mask.setExpressionTexture(FaceMask.EXPRESSION_SMILE, solid(Color.BLUE));

        assertSame(mask.getTexture(),
                FaceMaskPainter.textureFor(mask, new float[FaceMask.EXPRESSION_COUNT]));
    }

    @Test
    public void halfASmileShowsTheSmileHalf() {
        FaceMask mask = new FaceMask(solid(Color.RED));
        mask.setExpressionTexture(FaceMask.EXPRESSION_SMILE, solid(Color.BLUE));

        Bitmap texture = FaceMaskPainter.textureFor(mask, new float[] {0f, 0.5f, 0f, 0f});

        assertNotSame(mask.getTexture(), texture);
        int mixed = texture.getPixel(4, 4);
        assertEquals(128, Color.red(mixed), 2);
        assertEquals(128, Color.blue(mixed), 2);
        assertEquals("still opaque", 255, Color.alpha(mixed), 1);
    }

    @Test
    public void anExpressionWithNoTextureChangesNothing() {
        FaceMask mask = new FaceMask(solid(Color.RED));

        assertSame(mask.getTexture(), FaceMaskPainter.textureFor(mask, new float[] {1, 1, 1, 1}));
    }

    @Test
    public void aTransparentPartFadesInAsTheExpressionDoes() {
        FaceMask mask = new FaceMask(solid(Color.TRANSPARENT));
        mask.setExpressionTexture(FaceMask.EXPRESSION_BLINK, solid(Color.WHITE));

        int shown = FaceMaskPainter.textureFor(mask, new float[] {0.25f, 0f, 0f, 0f})
                .getPixel(1, 1);

        assertEquals("coverage fades in with it", 64, Color.alpha(shown), 2);
    }

    @Test
    public void expressionsMixInTheirOrder() {
        FaceMask mask = new FaceMask(solid(Color.RED));
        mask.setExpressionTexture(FaceMask.EXPRESSION_BLINK, solid(Color.GREEN));
        mask.setExpressionTexture(FaceMask.EXPRESSION_MOUTH_OPEN, solid(Color.BLUE));

        int shown = FaceMaskPainter.textureFor(mask, new float[] {1f, 0f, 1f, 0f})
                .getPixel(2, 2);

        assertEquals("the last at full strength covers the rest", Color.BLUE, shown);
    }

    private static Bitmap solid(int color) {
        Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(color);
        return bitmap;
    }
}
