package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.opengl.Matrix;

import com.xlythe.view.camera.gl.FaceMeshFixtures;
import com.xlythe.view.camera.gl.FaceProp;
import com.xlythe.view.camera.gl.TrackedFaces;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.util.Collections;

/**
 * A prop on a picture, as the live renderer draws it: in front of the face it covers the face,
 * and behind it the face hides it, while what sticks out past the face still shows.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 37)
public class FacePropPainterTest {
    /** The picture's side, in pixels. */
    private static final int SIZE = 200;

    /** The picture's colour before anything is drawn. */
    private static final int GREY = Color.rgb(128, 128, 128);

    @Test
    public void aPropInFrontOfTheFaceCoversIt() {
        Bitmap picture = paint(square(0.5f, Color.RED));

        assertColour(Color.RED, picture.getPixel(SIZE / 2, SIZE / 2));
        assertColour(Color.RED, picture.getPixel(40, SIZE / 2));
    }

    @Test
    public void theFaceHidesAPropBehindItButNotWhatSticksOut() {
        Bitmap picture = paint(square(-0.5f, Color.BLUE));

        assertColour("the face is in front of the middle", GREY,
                picture.getPixel(SIZE / 2, SIZE / 2));
        assertColour("the prop shows past the face's edge", Color.BLUE,
                picture.getPixel(50, SIZE / 2));
        assertColour("and nothing is drawn past the prop", GREY, picture.getPixel(10, 10));
    }

    @Test
    public void aFaceWithoutAPoseWearsNothing() {
        Bitmap picture = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888);
        picture.eraseColor(GREY);
        TrackedFaces unposed = FaceMeshFixtures.tracked(FaceMeshFixtures.face(1f), SIZE, SIZE,
                false, 0L);

        FaceMaskPainter.paintProp(new Canvas(picture), square(0.5f, Color.RED), unposed, SIZE,
                SIZE, null);

        assertColour(GREY, picture.getPixel(SIZE / 2, SIZE / 2));
    }

    /** The picture with the prop worn by a face five centimetres from the camera. */
    private static Bitmap paint(FaceProp prop) {
        Bitmap picture = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888);
        picture.eraseColor(GREY);
        float[] pose = new float[16];
        Matrix.setIdentityM(pose, 0);
        Matrix.translateM(pose, 0, 0f, 0f, -5f);
        TrackedFaces faces = new TrackedFaces(FaceMeshFixtures.topology(),
                Collections.singletonList(FaceMeshFixtures.face(1f)), null,
                Collections.singletonList(pose), SIZE, SIZE, false, 0L);
        FaceMaskPainter.paintProp(new Canvas(picture), prop, faces, SIZE, SIZE, null);
        return picture;
    }

    /** A square four centimetres a side, this far in front of the face's plane, in a colour. */
    private static FaceProp square(float z, int colour) {
        Bitmap texture = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);
        texture.eraseColor(colour);
        return new FaceProp(new float[] {-2, 2, z, 2, 2, z, 2, -2, z, -2, -2, z},
                new float[] {0, 0, 1, 0, 1, 1, 0, 1}, new short[] {0, 1, 2, 0, 2, 3}, texture);
    }

    private static void assertColour(int expected, int actual) {
        assertColour("", expected, actual);
    }

    private static void assertColour(String message, int expected, int actual) {
        String what = message + " expected #" + Integer.toHexString(expected) + " but was #"
                + Integer.toHexString(actual);
        assertEquals(what, Color.red(expected), Color.red(actual), 6);
        assertEquals(what, Color.green(expected), Color.green(actual), 6);
        assertEquals(what, Color.blue(expected), Color.blue(actual), 6);
    }
}
