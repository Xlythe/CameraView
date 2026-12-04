package com.xlythe.view.camera.text;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.view.TextureView;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.test.core.app.ApplicationProvider;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.util.Arrays;
import java.util.Collections;

/**
 * Text drawn back into the blocks it was read from: the colours read from the picture around and
 * inside each block, the box each is drawn into, and the size its text is fitted to.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class TranslatedTextTest {
    /** A sign's blue. */
    private static final int SIGN = 0xFF2050A0;
    /** Its lettering. */
    private static final int LETTERS = Color.WHITE;

    /**
     * A blue sign 200 by 100 with white lettering, as strokes three pixels wide, across a block
     * from (40, 30) to (160, 60), in one line.
     */
    private static Bitmap sign() {
        Bitmap picture = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888);
        picture.eraseColor(SIGN);
        for (int x = 42; x < 158; x += 8) {
            for (int stroke = 0; stroke < 3; stroke++) {
                for (int y = 32; y < 58; y++) {
                    picture.setPixel(x + stroke, y, LETTERS);
                }
            }
        }
        return picture;
    }

    private static float[] box(float left, float top, float right, float bottom) {
        return new float[] {left, top, right, top, right, bottom, left, bottom};
    }

    private static RecognizedText.Block block(String text, float[] corners) {
        RecognizedText.Line line = new RecognizedText.Line(text, corners, 0.9f, "de",
                Collections.<RecognizedText.Word>emptyList());
        return new RecognizedText.Block(text, corners, 0.9f, "de",
                Collections.singletonList(line));
    }

    @Test
    public void aBlockIsFilledWithTheColourAroundItAndWrittenInItsInk() {
        RecognizedText.Block exit = block("Ausgang", box(40, 30, 160, 60));
        RecognizedText text = new RecognizedText(Collections.singletonList(exit));

        TranslatedText translated = new TranslatedText.Builder(text, sign())
                .setText(exit, "Exit").build();

        assertArrayEquals(new int[] {SIGN}, translated.backgrounds());
        assertArrayEquals(new int[] {LETTERS}, translated.inks());
        assertEquals("Exit", translated.getText());
    }

    /**
     * From a camera preview, the colours are read where the view shows them: through its own
     * transform, here a mirror, which the texture's own bitmap leaves out.
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void aPreviewIsReadAsItIsShown() {
        Bitmap texture = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888);
        texture.eraseColor(Color.RED);
        for (int x = 100; x < 200; x++) {
            for (int y = 0; y < 100; y++) {
                texture.setPixel(x, y, SIGN);
            }
        }
        Matrix mirror = new Matrix();
        mirror.setScale(-1, 1, 100, 0);
        TextureView preview = new TextureView(ApplicationProvider.getApplicationContext()) {
            @Override
            public Bitmap getBitmap(int width, int height) {
                return Bitmap.createScaledBitmap(texture, width, height, false);
            }

            @Override
            public Matrix getTransform(Matrix transform) {
                return new Matrix(mirror);
            }
        };
        preview.layout(0, 0, 200, 100);
        // On the left of the view, where the mirror shows the texture's blue right half.
        RecognizedText.Block block = block("links", box(20, 30, 60, 60));
        RecognizedText text = new RecognizedText(Collections.singletonList(block));

        TranslatedText translated = new TranslatedText.Builder(text, preview)
                .setText(block, "left").build();

        assertArrayEquals(new int[] {SIGN}, translated.backgrounds());
    }

    /**
     * A sign whose panel ends just past its text, with a grey wall beyond, as an emulator's
     * camera showed one: the block is filled with the panel's blue, not the wall's grey.
     */
    @Test
    public void aPanelEndingJustPastTheTextIsStillTheBackground() {
        Bitmap picture = Bitmap.createBitmap(200, 160, Bitmap.Config.ARGB_8888);
        picture.eraseColor(0xFFEBEBEB);
        for (int y = 40; y < 120; y++) {
            for (int x = 0; x < 200; x++) {
                picture.setPixel(x, y, SIGN);
            }
        }
        for (int x = 42; x < 158; x += 8) {
            for (int stroke = 0; stroke < 3; stroke++) {
                for (int y = 52; y < 108; y++) {
                    picture.setPixel(x + stroke, y, LETTERS);
                }
            }
        }
        // Two lines, filling the panel but for a margin less than the ring reaches.
        RecognizedText.Block block = block("Ausgang", box(40, 50, 160, 110));
        RecognizedText.Block twoLines = new RecognizedText.Block(block.getText(),
                block.getCornerPoints(), 0.9f, "de",
                Arrays.asList(block.getLines().get(0), block.getLines().get(0)));
        RecognizedText text = new RecognizedText(Collections.singletonList(twoLines));

        TranslatedText translated = new TranslatedText.Builder(text, picture)
                .setText(twoLines, "Salida").build();

        assertArrayEquals(new int[] {SIGN}, translated.backgrounds());
        assertArrayEquals(new int[] {LETTERS}, translated.inks());
    }

    /**
     * The blue sign with lettering from x = {@code from} to {@code to}, rows 32 to 57: strokes a
     * pixel wide, three apart, as close as a word's letters and as sparse as their ink.
     */
    private static Bitmap lettered(int from, int to) {
        Bitmap picture = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888);
        picture.eraseColor(SIGN);
        letter(picture, from, to);
        return picture;
    }

    private static void letter(Bitmap picture, int from, int to) {
        for (int x = from; x < to; x += 4) {
            for (int y = 32; y < 58; y++) {
                picture.setPixel(x, y, LETTERS);
            }
        }
    }

    private static void assertCover(float left, float top, float right, float bottom,
            RectF cover) {
        assertEquals("left of " + cover, left, cover.left, 0.01f);
        assertEquals("top of " + cover, top, cover.top, 0.01f);
        assertEquals("right of " + cover, right, cover.right, 0.01f);
        assertEquals("bottom of " + cover, bottom, cover.bottom, 0.01f);
    }

    /** A box that sits on its text is filled as far as its padding, and no further. */
    @Test
    public void aBoxOnItsTextIsCoveredToItsPadding() {
        RecognizedText.Block block = block("Ausgang", box(40, 30, 160, 60));
        RecognizedText text = new RecognizedText(Collections.singletonList(block));

        TranslatedText translated = new TranslatedText.Builder(text, lettered(42, 158))
                .setText(block, "Exit").build();

        float pad = TranslatedText.PAD_FRACTION * 30;
        assertCover(-pad, -pad, 120 + pad, 30 + pad, translated.covers()[0]);
    }

    /**
     * A box that starts twenty pixels into its text, as a recogniser's can start a letter late,
     * is filled over the letters it misses too, so none of them shows.
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void aBoxStartingALetterLateStillCoversThatLetter() {
        Bitmap picture = lettered(42, 158);
        RecognizedText.Block late = block("Ausgang", box(62, 30, 160, 60));
        RecognizedText text = new RecognizedText(Collections.singletonList(late));

        TranslatedText translated = new TranslatedText.Builder(text, picture)
                .setText(late, "").build();

        RectF cover = translated.covers()[0];
        assertTrue("reaches the first letter, 20 before the box: " + cover,
                cover.left <= -20f);
        Bitmap drawn = picture.copy(Bitmap.Config.ARGB_8888, true);
        translated.draw(new Canvas(drawn));
        assertEquals("lettering left showing", 0, count(drawn, LETTERS));
    }

    /** The next word along, a word's space from the box, is no part of it. */
    @Test
    public void inkAWordsSpaceAwayIsLeftAlone() {
        Bitmap picture = lettered(42, 100);
        letter(picture, 112, 158);
        RecognizedText.Block second = block("zwei", box(112, 30, 160, 60));
        RecognizedText text = new RecognizedText(Collections.singletonList(second));

        TranslatedText translated = new TranslatedText.Builder(text, picture)
                .setText(second, "two").build();

        float pad = TranslatedText.PAD_FRACTION * 30;
        assertEquals(-pad, translated.covers()[0].left, 0.01f);
    }

    /**
     * A panel of another colour just below the box, as a sign's next panel can be, is no part
     * of its text: the fill reaches no further down than its padding.
     */
    @Test
    public void aPanelJustBelowTheBoxIsLeftAlone() {
        Bitmap picture = lettered(42, 158);
        for (int y = 63; y < 100; y++) {
            for (int x = 0; x < 200; x++) {
                picture.setPixel(x, y, 0xFFFAC81E);
            }
        }
        RecognizedText.Block block = block("Ausgang", box(40, 30, 160, 60));
        RecognizedText text = new RecognizedText(Collections.singletonList(block));

        TranslatedText translated = new TranslatedText.Builder(text, picture)
                .setText(block, "Exit").build();

        float pad = TranslatedText.PAD_FRACTION * 30;
        assertEquals(30 + pad, translated.covers()[0].bottom, 0.01f);
    }

    /** The fill is the original's, whether its translation is shorter or longer. */
    @Test
    public void theFillIsTheOriginalsWhateverTheTranslationsLength() {
        RecognizedText.Block block = block("Ausgang", box(62, 30, 160, 60));
        RecognizedText text = new RecognizedText(Collections.singletonList(block));
        Bitmap picture = lettered(42, 158);

        RectF shorter = new TranslatedText.Builder(text, picture).setText(block, "A").build()
                .covers()[0];
        RectF longer = new TranslatedText.Builder(text, picture)
                .setText(block, "A translation far longer than the original").build()
                .covers()[0];

        assertEquals(shorter, longer);
    }

    /** How many of a picture's pixels are a colour. */
    private static int count(Bitmap picture, int color) {
        int count = 0;
        for (int y = 0; y < picture.getHeight(); y++) {
            for (int x = 0; x < picture.getWidth(); x++) {
                if (picture.getPixel(x, y) == color) {
                    count++;
                }
            }
        }
        return count;
    }

    @Test
    public void inkTooFaintToReadIsDrawnInBlackOrWhite() {
        Bitmap plain = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888);
        plain.eraseColor(0xFFE0E0E0);
        RecognizedText.Block block = block("blass", box(40, 30, 160, 60));
        RecognizedText text = new RecognizedText(Collections.singletonList(block));

        TranslatedText translated = new TranslatedText.Builder(text, plain)
                .setText(block, "faint").build();

        assertArrayEquals(new int[] {0xFFE0E0E0}, translated.backgrounds());
        assertArrayEquals("black on a light background", new int[] {Color.BLACK},
                translated.inks());
    }

    @Test
    public void aBlockReachingPastThePictureReadsWhatIsOnIt() {
        RecognizedText.Block edge = block("Rand", box(-20, -10, 120, 40));
        RecognizedText text = new RecognizedText(Collections.singletonList(edge));
        Bitmap picture = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888);
        picture.eraseColor(SIGN);

        TranslatedText translated = new TranslatedText.Builder(text, picture)
                .setText(edge, "Edge").build();

        assertArrayEquals(new int[] {SIGN}, translated.backgrounds());
    }

    @Test
    public void onlyTheBlocksGivenTextAreDrawn() {
        RecognizedText.Block first = block("Eins", box(10, 10, 60, 30));
        RecognizedText.Block second = block("Zwei", box(10, 50, 60, 70));
        RecognizedText text = new RecognizedText(Arrays.asList(first, second));

        TranslatedText none = new TranslatedText.Builder(text, sign()).build();
        TranslatedText one = new TranslatedText.Builder(text, sign())
                .setText(second, "Two").build();

        assertTrue(none.isEmpty());
        assertFalse(one.isEmpty());
        assertEquals("Two", one.getText());
        assertEquals(1, one.backgrounds().length);
    }

    @Test
    public void aBlockFromOtherTextIsRefused() {
        RecognizedText text = new RecognizedText(
                Collections.singletonList(block("Eins", box(10, 10, 60, 30))));
        RecognizedText.Block elsewhere = block("Fremd", box(100, 10, 160, 30));

        assertThrows(IllegalArgumentException.class,
                () -> new TranslatedText.Builder(text, sign()).setText(elsewhere, "Stranger"));
    }

    @Test
    public void transformingMovesTheTextAndKeepsItsColours() {
        RecognizedText.Block exit = block("Ausgang", box(40, 30, 160, 60));
        RecognizedText text = new RecognizedText(Collections.singletonList(exit));
        TranslatedText translated = new TranslatedText.Builder(text, sign())
                .setText(exit, "Exit").build();
        Matrix zoom = new Matrix();
        zoom.setScale(3f, 3f);

        TranslatedText zoomed = translated.transform(zoom);

        assertArrayEquals(translated.backgrounds(), zoomed.backgrounds());
        assertArrayEquals(translated.inks(), zoomed.inks());
        assertEquals("Exit", zoomed.getText());
        // Drawn without the text being laid out again.
        Bitmap screen = Bitmap.createBitmap(600, 300, Bitmap.Config.ARGB_8888);
        zoomed.draw(new Canvas(screen));
    }

    /** The box follows a block that reads downwards, mirrored, as on a front camera's preview. */
    @Test
    public void theBoxTurnsAndMirrorsWithTheBlock() {
        // Top left at (100, 0), reading downwards, with its lines stacked to the right: turned a
        // quarter clockwise and mirrored.
        float[] corners = {100, 0, 100, 80, 120, 80, 120, 0};
        Matrix boxToText = TranslatedText.boxToCorners(80, 20, corners);
        assertNotNull(boxToText);

        float[] points = {0, 0, 80, 0, 80, 20, 0, 20};
        boxToText.mapPoints(points);
        for (int i = 0; i < points.length; i++) {
            assertEquals(corners[i], points[i], 1e-3f);
        }
    }

    @Test
    public void aBlockWithNoAreaHasNoBox() {
        float[] line = {0, 0, 30, 0, 30, 0, 0, 0};
        assertNull(TranslatedText.boxToCorners(30, 1, line));
    }

    @Test
    public void textIsSizedAsLargeAsFits() {
        float size = TranslatedText.largestFittingSize(40f, candidate -> candidate <= 13.7f);
        assertTrue("fits: " + size, size <= 13.7f);
        assertTrue("within 2%: " + size, size >= 13.7f - 0.02f * 40f);

        assertEquals("never larger than a line", 40f,
                TranslatedText.largestFittingSize(40f, candidate -> true), 0f);
        assertTrue("text that fits at no size is drawn tiny",
                TranslatedText.largestFittingSize(40f, candidate -> false) < 1f);
    }

    @Test
    public void theViewReadsOutTheAppsText() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        TranslatedTextView view = new TranslatedTextView(activity);
        activity.setContentView(view, new ViewGroup.LayoutParams(200, 100));
        RecognizedText.Block exit = block("Ausgang", box(40, 30, 160, 60));
        RecognizedText text = new RecognizedText(Collections.singletonList(exit));
        TranslatedText translated = new TranslatedText.Builder(text, sign())
                .setText(exit, "Exit").build();

        view.setText(translated);
        AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain();
        view.onInitializeAccessibilityNodeInfo(info);

        assertEquals("Exit", String.valueOf(info.getText()));
        assertEquals(translated, view.getText());
        view.draw(new Canvas(Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888)));
    }
}
