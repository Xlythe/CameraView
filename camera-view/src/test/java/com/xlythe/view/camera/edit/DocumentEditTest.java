package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.RectF;
import android.net.Uri;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Pages photographed at an angle squared up and cleaned up by {@link PictureEditor}, decoded and
 * encoded for real.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 37)
public class DocumentEditTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
    }

    @Test
    public void aPageAtAnAngleIsSquaredUpToItsOwnProportions() throws IOException {
        float[] corners = DocumentPictures.project(210, 297, 620, 0.55, 0.25, 0.12, 1100, 1200,
                900);
        Bitmap photo = DocumentPictures.photographed(DocumentPictures.page(420, 594), 1200, 900,
                corners);
        File edited = edit(photo, new PictureEdits.Builder().setPerspective(corners).build());
        Bitmap page = BitmapFactory.decodeFile(edited.getPath());
        assertNotNull(page);
        assertEquals("A4", 210f / 297f, page.getWidth() / (float) page.getHeight(), 0.01f);
        // The marks are back at their corners, and the table is gone.
        assertNear(DocumentPictures.MARK_TOP_LEFT, page.getPixel(page.getWidth() / 10,
                page.getWidth() / 10));
        assertNear(DocumentPictures.MARK_BOTTOM_RIGHT,
                page.getPixel(page.getWidth() * 9 / 10, page.getHeight() - page.getWidth() / 10));
        assertNear(Color.WHITE, page.getPixel(page.getWidth() / 2, 3));
        assertNear(Color.WHITE, page.getPixel(page.getWidth() - 3, page.getHeight() / 2));
    }

    @Test
    public void squaringUpComesBeforeTheTurnAndTheCrop() throws IOException {
        float[] corners = DocumentPictures.project(210, 297, 620, 0.4, -0.2, 0.05, 1100, 1200,
                900);
        Bitmap photo = DocumentPictures.photographed(DocumentPictures.page(420, 594), 1200, 900,
                corners);
        File edited = edit(photo, new PictureEdits.Builder().setPerspective(corners)
                .setRotationDegrees(90).setCrop(new RectF(0.5f, 0, 1, 0.5f))
                .build());
        Bitmap seen = BitmapFactory.decodeFile(edited.getPath());
        assertNotNull(seen);
        // Turned clockwise, the page's top left is at the top right, which the crop keeps.
        assertNear(DocumentPictures.MARK_TOP_LEFT,
                seen.getPixel(seen.getWidth() - seen.getHeight() / 5, seen.getHeight() / 5));
    }

    @Test
    public void aShadowedPageIsCleanedUp() throws IOException {
        Bitmap shadowed = DocumentPictures.shadowed(DocumentPictures.page(420, 594));
        assertTrue("shadowed at its right", Color.red(shadowed.getPixel(410, 300)) < 140);
        File edited = edit(shadowed, new PictureEdits.Builder().setDocumentCleanup(true).build());
        Bitmap clean = BitmapFactory.decodeFile(edited.getPath());
        assertNotNull(clean);
        // Paper is white across the shadow and neutral despite the cast; text stays dark.
        assertNear(Color.WHITE, clean.getPixel(10, 300));
        assertNear(Color.WHITE, clean.getPixel(410, 300));
        int text = darkestInRow(clean, 0.2f * 594 + 3);
        assertTrue("text is dark: " + Integer.toHexString(text), Color.red(text) < 60
                && Color.green(text) < 60 && Color.blue(text) < 60);
    }

    @Test
    public void cleaningUpDarkensInkAndWhitensPaper() {
        assertEquals(0, DocumentCleanup.tone(0.1f));
        assertEquals(255, DocumentCleanup.tone(0.95f));
        int middle = DocumentCleanup.tone(0.55f);
        assertTrue(middle > 60 && middle < 200);
    }

    private File edit(Bitmap source, PictureEdits edits) throws IOException {
        File file = folder.newFile("source.png");
        try (OutputStream out = new FileOutputStream(file)) {
            assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, out));
        }
        File output = new File(folder.getRoot(), "edited.png");
        PictureEditor editor = new PictureEditor(context, Uri.fromFile(file), output, edits);
        editor.edit(output);
        return output;
    }

    private static int darkestInRow(Bitmap bitmap, float y) {
        int darkest = Color.WHITE;
        for (int x = 0; x < bitmap.getWidth(); x++) {
            int c = bitmap.getPixel(x, Math.round(y));
            if (Color.red(c) + Color.green(c) + Color.blue(c)
                    < Color.red(darkest) + Color.green(darkest) + Color.blue(darkest)) {
                darkest = c;
            }
        }
        return darkest;
    }

    private static void assertNear(int expected, int actual) {
        String message = String.format("expected #%08X, was #%08X", expected, actual);
        assertEquals(message, Color.red(expected), Color.red(actual), 40);
        assertEquals(message, Color.green(expected), Color.green(actual), 40);
        assertEquals(message, Color.blue(expected), Color.blue(actual), 40);
    }
}
