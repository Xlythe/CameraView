package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.text.TextRecognizer;
import com.xlythe.view.camera.text.RecognizedText;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * ML Kit's Latin model, bundled into this test, reading camera frames written every way a camera
 * writes them: each word read sits on its own ink, to within a few pixels at each end.
 *
 * <p>The frames are a page of printed words, turned as a sensor would write them, so where each
 * word's ink is is known to the pixel. Read as they are written, ML Kit starts the words of a
 * frame turned a quarter or a half up to a letter late; the library turns each frame first.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class TextReaderDeviceTest {
    /** The tag this logs under. */
    private static final String TAG = "TextReaderTest";
    /** How long ML Kit is given to read a frame, its first run included. */
    private static final long READ_SECONDS = 60;
    /** The frame's width and height as a sensor writes it, as Camera2 analyses it. */
    private static final int WIDTH = 1280;
    private static final int HEIGHT = 960;
    /**
     * How far, on average, a word's ends may sit from its ink, in pixels, out of words about 50
     * high. ML Kit reading upright text is within 3; a word started a letter late is 20 or more
     * out.
     */
    private static final float MEAN_TOLERANCE = 6f;

    /** The model. */
    private TextRecognizer mClient;

    @Before
    public void openTheModel() {
        Assume.assumeTrue("text recognition needs API 21", Build.VERSION.SDK_INT >= 21);
        mClient = MlKitText.client(com.xlythe.view.camera.text.TextRecognizer.SCRIPT_LATIN);
    }

    @After
    public void closeTheModel() {
        if (mClient != null) {
            mClient.close();
        }
    }

    @Test
    public void wordsInAnUprightFrameSitOnTheirInk() throws Exception {
        assertWordsSitOnTheirInk(0);
    }

    @Test
    public void wordsInAFrameWrittenAQuarterTurnedSitOnTheirInk() throws Exception {
        assertWordsSitOnTheirInk(90);
    }

    @Test
    public void wordsInAFrameWrittenUpsideDownSitOnTheirInk() throws Exception {
        assertWordsSitOnTheirInk(180);
    }

    @Test
    public void wordsInAFrameWrittenThreeQuartersTurnedSitOnTheirInk() throws Exception {
        assertWordsSitOnTheirInk(270);
    }

    /**
     * A phone held against the display, as in an app kept upright while the phone is turned:
     * the text runs up the upright frame, and is still boxed on its ink.
     */
    @Test
    public void wordsRunningUpTheUprightFrameSitOnTheirInk() throws Exception {
        Page page = new Page(HEIGHT, WIDTH);
        // The page turned a quarter anticlockwise in the upright frame, so its text runs up.
        Bitmap upright = turn(page.bitmap, 270);
        // That frame as a sensor turned a quarter writes it.
        Bitmap written = turn(upright, 270);

        TextReader.Read read = read(new TextReader(mClient), written, 90);
        Matrix toPage = com.xlythe.view.camera.text.TextRecognizer.uprightToView(read.width,
                read.height, read.turn, false, upright.getWidth(), upright.getHeight());
        // Back onto the page, where the text runs across and its ink is known.
        toPage.postConcat(turnMatrix(upright.getWidth(), upright.getHeight(), 90));

        assertEquals("the frame is read turned to lay its text across", 90, read.turn);
        assertSitOnTheirInk("text running up", MlKitText.map(read.text, toPage), page.words);
    }

    /** Reads a page written by a sensor turned as given, and compares its words with their ink. */
    private void assertWordsSitOnTheirInk(int rotation) throws Exception {
        boolean sideways = rotation % 180 != 0;
        Page page = new Page(sideways ? HEIGHT : WIDTH, sideways ? WIDTH : HEIGHT);
        Bitmap written = turn(page.bitmap, (360 - rotation) % 360);

        TextReader.Read read = read(new TextReader(mClient), written, rotation);
        Matrix toUpright = com.xlythe.view.camera.text.TextRecognizer.uprightToView(read.width,
                read.height, read.turn, false, page.bitmap.getWidth(), page.bitmap.getHeight());

        assertSitOnTheirInk("written turned " + rotation, MlKitText.map(read.text, toUpright),
                page.words);
    }

    private static TextReader.Read read(TextReader reader, Bitmap written, int rotation)
            throws Exception {
        return Tasks.await(reader.read(nv21(written), written.getWidth(), written.getHeight(),
                rotation), READ_SECONDS, TimeUnit.SECONDS);
    }

    private static void assertSitOnTheirInk(String what, RecognizedText text,
            List<Truth> truths) {
        List<RecognizedText.Word> words = new ArrayList<>();
        for (RecognizedText.Block block : text.getBlocks()) {
            for (RecognizedText.Line line : block.getLines()) {
                words.addAll(line.getWords());
            }
        }
        int matched = 0;
        float start = 0;
        float end = 0;
        StringBuilder detail = new StringBuilder();
        for (Truth truth : truths) {
            for (RecognizedText.Word word : words) {
                if (word.getText().equalsIgnoreCase(truth.text)) {
                    RectF box = word.getBoundingBox();
                    matched++;
                    start += box.left - truth.ink.left;
                    end += box.right - truth.ink.right;
                    detail.append(String.format(Locale.US, " %s %+.0f/%+.0f", truth.text,
                            box.left - truth.ink.left, box.right - truth.ink.right));
                    break;
                }
            }
        }
        start /= Math.max(1, matched);
        end /= Math.max(1, matched);
        String summary = String.format(Locale.US,
                "%s: %d of %d words read, starting %+.1f and ending %+.1f px from their ink:%s",
                what, matched, truths.size(), start, end, detail);
        Log.i(TAG, summary);
        assertTrue(summary, matched >= truths.size() - 2);
        assertTrue(summary, Math.abs(start) <= MEAN_TOLERANCE);
        assertTrue(summary, Math.abs(end) <= MEAN_TOLERANCE);
    }

    /** A printed word and where its ink is. */
    private static final class Truth {
        /** The word. */
        final String text;
        /** Its ink's bounds, in the page's pixels. */
        final RectF ink;

        Truth(String text, RectF ink) {
            this.text = text;
            this.ink = ink;
        }
    }

    /** Lines of black words on white, with each word's ink found to the pixel. */
    private static final class Page {
        /** The page. */
        final Bitmap bitmap;
        /** Its words. */
        final List<Truth> words = new ArrayList<>();

        Page(int width, int height) {
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(Color.WHITE);
            String[][] lines = {{"Flat", "white", "3.80"}, {"Cinnamon", "roll"},
                    {"Call", "today"}, {"Platform", "2"}, {"EXIT"}};
            float[] sizes = {64, 72, 80, 64, 110};
            float scale = Math.min(width, height) / 960f;
            float y = height * 0.12f;
            for (int i = 0; i < lines.length; i++) {
                Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
                paint.setColor(Color.BLACK);
                paint.setTextSize(sizes[i] * scale);
                paint.setTypeface(Typeface.create(Typeface.SANS_SERIF,
                        i == lines.length - 1 ? Typeface.BOLD : Typeface.NORMAL));
                y += paint.getTextSize() * 1.25f;
                float x = Math.round(width * 0.1f);
                for (String word : lines[i]) {
                    canvas.drawText(word, x, Math.round(y), paint);
                    words.add(new Truth(word, ink(word, paint, x, Math.round(y))));
                    x += Math.round(paint.measureText(word + " "));
                }
                y += paint.getTextSize() * 0.35f;
            }
        }

        /** Where a word drawn at whole pixels puts its ink: pixels at least half covered. */
        @NonNull
        private static RectF ink(String word, Paint paint, float x, float y) {
            int size = Math.round(paint.getTextSize());
            int w = Math.round(paint.measureText(word)) + 2 * size;
            int h = 3 * size;
            Bitmap alone = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            new Canvas(alone).drawText(word, size, 2 * size, paint);
            int left = w;
            int right = -1;
            int top = h;
            int bottom = -1;
            for (int yy = 0; yy < h; yy++) {
                for (int xx = 0; xx < w; xx++) {
                    if (Color.alpha(alone.getPixel(xx, yy)) >= 128) {
                        left = Math.min(left, xx);
                        right = Math.max(right, xx);
                        top = Math.min(top, yy);
                        bottom = Math.max(bottom, yy);
                    }
                }
            }
            alone.recycle();
            return new RectF(x - size + left, y - 2 * size + top, x - size + right + 1,
                    y - 2 * size + bottom + 1);
        }
    }

    /** A bitmap turned clockwise by quarter turns, pixel for pixel. */
    private static Bitmap turn(Bitmap bitmap, int degrees) {
        Matrix matrix = new Matrix();
        matrix.setRotate(degrees);
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix,
                false);
    }

    /** Maps points in a width by height picture to where they land once it is turned. */
    private static Matrix turnMatrix(int width, int height, int degrees) {
        Matrix matrix = new Matrix();
        matrix.setRotate(degrees);
        RectF bounds = new RectF(0, 0, width, height);
        matrix.mapRect(bounds);
        matrix.postTranslate(-bounds.left, -bounds.top);
        return matrix;
    }

    /** A grey picture as NV21: its luma, and chroma at the middle. */
    private static byte[] nv21(Bitmap bitmap) {
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        int[] pixels = new int[w * h];
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h);
        byte[] out = new byte[w * h * 3 / 2];
        for (int i = 0; i < w * h; i++) {
            int c = pixels[i];
            out[i] = (byte) Math.round(0.299f * Color.red(c) + 0.587f * Color.green(c)
                    + 0.114f * Color.blue(c));
        }
        for (int i = w * h; i < out.length; i++) {
            out[i] = (byte) 128;
        }
        return out;
    }
}
