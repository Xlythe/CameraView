package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Color;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/** Pages, cards and screenshot bars found in pictures made as a camera or phone would. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 37)
public class DocumentDetectorTest {
    @Test
    public void aPagePhotographedAtAnAngleIsFoundByItsCorners() {
        float[][] poses = {
            {0.18f, 0.12f, 0.80f, 0.20f, 0.86f, 0.90f, 0.12f, 0.82f},
            {0.30f, 0.05f, 0.70f, 0.05f, 0.95f, 0.95f, 0.05f, 0.95f},
            {0.10f, 0.30f, 0.75f, 0.10f, 0.90f, 0.70f, 0.25f, 0.92f},
        };
        for (float[] corners : poses) {
            Bitmap photo = DocumentPictures.photographed(DocumentPictures.page(420, 594), 1200,
                    900, corners);
            float[] found = DocumentDetector.findCorners(photo);
            assertNotNull(found);
            for (int i = 0; i < 8; i++) {
                assertEquals("corner value " + i, corners[i], found[i], 0.015f);
            }
        }
    }

    @Test
    public void aDarkCardOnALightTableIsFoundToo() {
        Bitmap card = Bitmap.createBitmap(428, 270, Bitmap.Config.ARGB_8888);
        card.eraseColor(0xFF1B3A6B);
        float[] corners = {0.25f, 0.30f, 0.72f, 0.26f, 0.76f, 0.62f, 0.22f, 0.68f};
        Bitmap photo = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888);
        photo.eraseColor(0xFFE8E4DC);
        Bitmap onTable = DocumentPictures.photographed(card, 800, 600, corners);
        // Lighten the table round the card, which photographed() makes dark.
        int[] pixels = new int[800 * 600];
        onTable.getPixels(pixels, 0, 800, 0, 0, 800, 600);
        for (int i = 0; i < pixels.length; i++) {
            if (Color.blue(pixels[i]) < 0x70 && Color.red(pixels[i]) > Color.blue(pixels[i])) {
                pixels[i] = 0xFFE8E4DC;
            }
        }
        photo.setPixels(pixels, 0, 800, 0, 0, 800, 600);
        float[] found = DocumentDetector.findCorners(photo);
        assertNotNull(found);
        for (int i = 0; i < 8; i++) {
            assertEquals("corner value " + i, corners[i], found[i], 0.02f);
        }
    }

    @Test
    public void aPhotoWithNoPageHasNone() {
        assertNull(DocumentDetector.findCorners(DocumentPictures.landscape(640, 480)));
        Bitmap even = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888);
        even.eraseColor(Color.GRAY);
        assertNull(DocumentDetector.findCorners(even));
        // A page filling the picture leaves nothing to square up.
        assertNull(DocumentDetector.findCorners(DocumentPictures.page(420, 594)));
    }

    @Test
    public void aScreenshotsBarsAreFound() {
        Bitmap shot = DocumentPictures.screenshot(540, 1200, 63, 84);
        float[] bars = DocumentDetector.findBars(shot);
        assertNotNull(bars);
        assertEquals(63 / 1200f, bars[0], 0.006f);
        assertEquals(1 - 84 / 1200f, bars[1], 0.006f);
    }

    @Test
    public void aSkyIsNotABar() {
        assertNull(DocumentDetector.findBars(DocumentPictures.landscape(640, 480)));
        assertNull(DocumentDetector.findBars(DocumentPictures.photographed(
                DocumentPictures.page(420, 594), 1200, 900,
                new float[] {0.2f, 0.1f, 0.8f, 0.1f, 0.8f, 0.9f, 0.2f, 0.9f})));
    }

    @Test
    public void otsuSplitsTwoShades() {
        int[] luma = new int[200];
        for (int i = 0; i < luma.length; i++) {
            luma[i] = i < 120 ? 40 + i % 10 : 200 + i % 10;
        }
        int threshold = DocumentDetector.otsu(luma);
        assertTrue("between the shades: " + threshold, threshold >= 49 && threshold < 200);
    }
}
