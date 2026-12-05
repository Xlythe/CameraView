package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.graphics.Matrix;

import com.xlythe.view.camera.ui.Motion;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/** A page's outline pulling onto it and squaring up, in the language's timings. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 37)
public class DocumentFitTest {
    private static final float[] FRAME = {0, 0, 400, 0, 400, 200, 0, 200};
    private static final float[] PAGE = {72, 24, 320, 40, 344, 180, 48, 164};
    private static final float[] SQUARED = {100, 0, 300, 0, 300, 200, 100, 200};

    @Test
    public void theOutlinePullsOntoThePageThenSquaresUpWithIt() {
        DocumentFit fit = new DocumentFit(new Matrix(), FRAME, PAGE, SQUARED);
        float[] outline = new float[8];

        fit.outline(0, outline);
        assertArrayEquals("on the frame", FRAME, outline, 0.01f);

        fit.outline(DocumentFit.SQUARE_START_MILLIS, outline);
        assertArrayEquals("landed on the page", PAGE, outline, 0.05f * 400);
        assertEquals("not yet squaring", 0f, DocumentFit.squared(DocumentFit.SQUARE_START_MILLIS),
                0f);

        fit.outline(DocumentFit.END_MILLIS, outline);
        assertArrayEquals("squared up", SQUARED, outline, 0.01f);
        fit.outline(Motion.ENDED, outline);
        assertArrayEquals("and stays there", SQUARED, outline, 0.01f);
    }

    @Test
    public void thePageIsWarpedOntoTheOutline() {
        DocumentFit fit = new DocumentFit(new Matrix(), FRAME, PAGE, SQUARED);
        Matrix warp = new Matrix();
        assertTrue(fit.warp(SQUARED, warp));
        float[] page = PAGE.clone();
        warp.mapPoints(page);
        assertArrayEquals(SQUARED, page, 0.01f);
        assertFalse("a straight line has nowhere to go",
                fit.warp(new float[] {0, 0, 1, 1, 2, 2, 3, 3}, warp));
    }

    @Test
    public void eachFrameCornerGoesToTheNearestPageCorner() {
        // A page listed from its top right, as a turned picture lists it.
        float[] turned = {320, 40, 344, 180, 48, 164, 72, 24};
        float[] matched = DocumentFit.match(FRAME, turned);
        assertArrayEquals(new float[] {400, 0, 400, 200, 0, 200, 0, 0}, matched, 0f);
        // And one listed the other way round, as a mirrored one lists it.
        float[] mirrored = {320, 40, 72, 24, 48, 164, 344, 180};
        assertArrayEquals(new float[] {400, 0, 0, 0, 0, 200, 400, 200},
                DocumentFit.match(FRAME, mirrored), 0f);
    }
}
