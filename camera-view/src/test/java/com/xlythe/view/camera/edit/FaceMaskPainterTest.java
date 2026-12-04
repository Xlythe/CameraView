package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;

import com.xlythe.view.camera.gl.FaceMask;
import com.xlythe.view.camera.gl.FaceMeshFixtures;
import com.xlythe.view.camera.gl.TrackedFaces;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;

/**
 * A face mask on a picture is the mesh the live mask draws, in the picture's upright pixels:
 * each visible triangle textured from the mask, combined as its blend mode says, under the
 * picture's colour filter. Finding the faces needs MediaPipe and the model, and an edit without
 * them fails rather than leaving the mask off.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class FaceMaskPainterTest {
    private static final float TOLERANCE = 1e-3f;

    private final Bitmap texture = Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888);
    private final FaceMask mask = new FaceMask(texture);

    @Test
    public void eachVisibleTriangleIsDrawnInTheUprightPicturesPixels() {
        Canvas canvas = mock(Canvas.class);
        TrackedFaces faces = FaceMeshFixtures.tracked(FaceMeshFixtures.face(1f), 300, 400,
                false, 0L);

        FaceMaskPainter.paint(canvas, mask, faces, 300, 400, null);

        ArgumentCaptor<float[]> positions = ArgumentCaptor.forClass(float[].class);
        ArgumentCaptor<float[]> textureCoordinates = ArgumentCaptor.forClass(float[].class);
        ArgumentCaptor<short[]> indices = ArgumentCaptor.forClass(short[].class);
        ArgumentCaptor<Paint> paint = ArgumentCaptor.forClass(Paint.class);
        verify(canvas).drawVertices(eq(Canvas.VertexMode.TRIANGLES), eq(8),
                positions.capture(), eq(0), textureCoordinates.capture(), eq(0), any(), eq(0),
                indices.capture(), eq(0), eq(6), paint.capture());
        assertArrayEquals("the square's corners, a quarter in from each edge",
                new float[] {75, 100, 225, 100, 225, 300, 75, 300}, positions.getValue(),
                TOLERANCE);
        assertArrayEquals("read from the texture in its own pixels",
                new float[] {25, 50, 75, 50, 75, 150, 25, 150}, textureCoordinates.getValue(),
                TOLERANCE);
        assertArrayEquals(new short[] {0, 1, 2, 0, 3, 2},
                Arrays.copyOf(indices.getValue(), 6));
        assertTrue("textured", paint.getValue().getShader() instanceof BitmapShader);
        assertNull("drawn over the face", paint.getValue().getXfermode());
    }

    @Test
    public void thePicturesColourFilterAppliesToTheMask() {
        Canvas canvas = mock(Canvas.class);
        ColorMatrixColorFilter filter = new ColorMatrixColorFilter(new float[20]);

        FaceMaskPainter.paint(canvas, mask, FaceMeshFixtures.tracked(FaceMeshFixtures.face(1f),
                300, 400, false, 0L), 300, 400, filter);

        assertSame(filter, drawnPaint(canvas).getColorFilter());
    }

    @Test
    public void multiplyingKeepsTheFaceWhereTheTextureIsClear() {
        mask.setBlendMode(FaceMask.BLEND_MULTIPLY);
        Canvas canvas = mock(Canvas.class);

        FaceMaskPainter.paint(canvas, mask, FaceMeshFixtures.tracked(FaceMeshFixtures.face(1f),
                300, 400, false, 0L), 300, 400, null);

        assertEquals(nativeInt(PorterDuff.Mode.MULTIPLY), mode(drawnPaint(canvas)));
        assertFalse("the caller's texture is left alone", texture.isRecycled());
    }

    @Test
    public void screeningLightens() {
        mask.setBlendMode(FaceMask.BLEND_SCREEN);
        Canvas canvas = mock(Canvas.class);

        FaceMaskPainter.paint(canvas, mask, FaceMeshFixtures.tracked(FaceMeshFixtures.face(1f),
                300, 400, false, 0L), 300, 400, null);

        assertEquals(nativeInt(PorterDuff.Mode.SCREEN), mode(drawnPaint(canvas)));
    }

    @Test
    public void aPictureWithNoFaceOrOnlyFacesTurnedAwayIsLeftAlone() {
        Canvas canvas = mock(Canvas.class);

        FaceMaskPainter.paint(canvas, mask, FaceMeshFixtures.none(0L), 300, 400, null);
        FaceMaskPainter.paint(canvas, mask, FaceMeshFixtures.tracked(
                FaceMeshFixtures.faceFromBehind(), 300, 400, false, 0L), 300, 400, null);

        verify(canvas, never()).drawVertices(any(), anyInt(), any(), anyInt(), any(), anyInt(),
                any(), anyInt(), any(), anyInt(), anyInt(), any());
    }

    @Test
    public void theFacesAreLookedForInAPictureNoLargerThanTheyNeed() {
        Bitmap decoded = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888);
        Matrix turn = new Matrix();
        turn.setRotate(90);
        turn.postTranslate(3000, 0);

        Bitmap detection = FaceMaskPainter.detectionBitmap(decoded, turn, 3000, 4000);

        assertEquals(960, detection.getWidth());
        assertEquals(FaceMaskPainter.MAX_DETECTION_SIDE, detection.getHeight());
        assertNotEquals("a new bitmap, the decoded one left as it is", decoded, detection);
    }

    @Test
    public void withoutTheModelFindingFacesFails() {
        mask.setModel(new File(RuntimeEnvironment.getApplication().getCacheDir(), "none.task"));

        try {
            FaceMaskPainter.findFaces(RuntimeEnvironment.getApplication(), mask,
                    Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888));
            throw new AssertionError("an edit with a mask and no model must fail");
        } catch (IOException expected) {
            // The editor reports this as a failure.
        }
    }

    @Test
    public void aFaceMaskIsAnEditOfThePixels() {
        PictureEdits edits = new PictureEdits.Builder().setFaceMask(mask).build();

        assertSame(mask, edits.getFaceMask());
        assertFalse("the file's orientation cannot say it", edits.changesOnlyOrientation());
        assertSame(mask, new PictureEdits.Builder(edits).build().getFaceMask());
        assertNotEquals(new PictureEdits.Builder().build(), edits);
        assertEquals(new PictureEdits.Builder().setFaceMask(mask).build(), edits);
    }

    private static Paint drawnPaint(Canvas canvas) {
        ArgumentCaptor<Paint> paint = ArgumentCaptor.forClass(Paint.class);
        verify(canvas).drawVertices(any(), anyInt(), any(), anyInt(), any(), anyInt(), any(),
                anyInt(), any(), anyInt(), anyInt(), paint.capture());
        return paint.getValue();
    }

    /** A mode's number, which the SDK hides. */
    private static int nativeInt(PorterDuff.Mode mode) {
        return ReflectionHelpers.<Integer>getField(mode, "nativeInt");
    }

    /** The Porter-Duff mode a paint draws with, as the framework keeps it. */
    private static int mode(Paint paint) {
        PorterDuffXfermode xfermode = (PorterDuffXfermode) paint.getXfermode();
        return ReflectionHelpers.<Integer>getField(xfermode, "porterDuffMode");
    }
}
