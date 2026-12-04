package com.xlythe.view.camera.text;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Build;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.view.TextureView;

import androidx.annotation.AnyThread;
import androidx.annotation.ColorInt;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Text drawn back into the blocks it was recognised in, in place of what they say: a
 * translation, Google Lens style.
 *
 * <p>Every word drawn is the app's: a translation from ML Kit's on-device translator or any other
 * service, one string per block. Each block's box is filled with the colour around it, read from
 * the picture the text was recognised in. The app's text is drawn over it in the colour of the
 * original ink, sized to fit the box, and turned, slanted and mirrored with it. A block given no
 * text is left as it is.</p>
 *
 * <p>The corners are in the recognised text's coordinates. {@link TranslatedTextView} draws it over
 * the camera view or over a picture, and {@code MediaView#setTranslatedText} over a picture the
 * user zooms. To burn it into an edited picture, draw it into a bitmap the size of the upright
 * picture and give that to {@code PictureEdits.Builder#setOverlay}.</p>
 */
public final class TranslatedText {
    /** The share of a line's height the fill reaches past the box, over ascenders and descenders. */
    @VisibleForTesting
    static final float PAD_FRACTION = 0.15f;

    /** How far past the padded box the surrounding colour is read, as a share of a line. */
    private static final float SURROUND_FRACTION = 0.3f;

    /** Points read along each side of the box for the surrounding colour. */
    private static final int SURROUND_SAMPLES_PER_SIDE = 12;

    /** Columns of points read inside the box for the ink. */
    private static final int INK_COLUMNS = 24;

    /** Rows of points read inside each line of the box for the ink. */
    private static final int INK_ROWS_PER_LINE = 6;

    /** The share of the inside points, those least like the background, taken as ink. */
    private static final float INK_SHARE = 0.15f;

    /**
     * How far apart in luminance, out of 255, the ink and the background must be to read. Closer,
     * and the text is drawn in black or white, whichever stands out.
     */
    private static final int MIN_CONTRAST = 80;

    /** Text sizes are fitted to within this share of the best. */
    private static final float FIT_PRECISION = 0.02f;

    /**
     * How far past the box's sides, as a share of a line, its ink is looked for. A recogniser's
     * box can start a letter late, and a letter is narrower than its line is high.
     */
    @VisibleForTesting
    static final float INK_REACH_ACROSS = 1f;

    /** How far above and below the box, as a share of a line, its ink is looked for. */
    @VisibleForTesting
    static final float INK_REACH_DOWN = 0.5f;

    /**
     * The widest gap in the ink, as a share of a line, that still belongs to the block's text:
     * wider than the space between letters, narrower than the space between words.
     */
    @VisibleForTesting
    static final float INK_GAP = 0.12f;

    /** How far the fill reaches past the ink, as a share of a line, over its soft edge. */
    private static final float INK_MARGIN = 0.05f;

    /**
     * The least a point must differ from the background, summed over its channels, to count as
     * ink, however faint the ink read is.
     */
    private static final int MIN_INK_DIFFERENCE = 60;

    /** The blocks given text, in reading order. */
    private final List<Replacement> mReplacements;

    private TranslatedText(@NonNull List<Replacement> replacements) {
        mReplacements = Collections.unmodifiableList(replacements);
    }

    /** Whether no block was given text, so nothing is drawn. */
    @AnyThread
    public boolean isEmpty() {
        return mReplacements.isEmpty();
    }

    /** Every block's text, a block to a line, in reading order. */
    @AnyThread
    @NonNull
    public String getText() {
        StringBuilder text = new StringBuilder();
        for (Replacement replacement : mReplacements) {
            if (text.length() > 0) {
                text.append('\n');
            }
            text.append(replacement.mText);
        }
        return text.toString();
    }

    /**
     * The same text with every corner mapped through a matrix: from a picture's pixels to the
     * view showing it, for instance. The colours and the layout stay as they are.
     */
    @AnyThread
    @NonNull
    public TranslatedText transform(@NonNull Matrix matrix) {
        List<Replacement> replacements = new ArrayList<>(mReplacements.size());
        for (Replacement replacement : mReplacements) {
            replacements.add(replacement.transform(matrix));
        }
        return new TranslatedText(replacements);
    }

    /** Draws every block given text onto a canvas in the text's coordinates. */
    @AnyThread
    public void draw(@NonNull Canvas canvas) {
        for (Replacement replacement : mReplacements) {
            replacement.draw(canvas);
        }
    }

    /** Adds every block given text to a path, as the shape its corners make. */
    @AnyThread
    void addShapes(@NonNull Path path) {
        for (Replacement replacement : mReplacements) {
            float[] corners = replacement.mCorners;
            path.moveTo(corners[0], corners[1]);
            for (int i = 1; i < 4; i++) {
                path.lineTo(corners[i * 2], corners[i * 2 + 1]);
            }
            path.close();
        }
    }

    /** The background each block is filled with, in reading order, for tests. */
    @VisibleForTesting
    @NonNull
    int[] backgrounds() {
        int[] colors = new int[mReplacements.size()];
        for (int i = 0; i < colors.length; i++) {
            colors[i] = mReplacements.get(i).mBackground;
        }
        return colors;
    }

    /** The colour each block's text is drawn in, in reading order, for tests. */
    @VisibleForTesting
    @NonNull
    int[] inks() {
        int[] colors = new int[mReplacements.size()];
        for (int i = 0; i < colors.length; i++) {
            colors[i] = mReplacements.get(i).mInk;
        }
        return colors;
    }

    /** What each block's fill covers, in its box's units, in reading order, for tests. */
    @VisibleForTesting
    @NonNull
    RectF[] covers() {
        RectF[] covers = new RectF[mReplacements.size()];
        for (int i = 0; i < covers.length; i++) {
            covers[i] = new RectF(mReplacements.get(i).mCover);
        }
        return covers;
    }

    /** Gathers the app's text for each block, and reads the colours from the picture. */
    public static final class Builder {
        /** The text recognised, whose blocks are given new text. */
        private final RecognizedText mRecognized;
        /** The picture it was recognised in, in its coordinates. */
        private final Bitmap mPicture;
        /** Each block's new text, in the order given. */
        private final Map<RecognizedText.Block, CharSequence> mTexts = new LinkedHashMap<>();

        /**
         * @param recognized the text whose blocks are given new text
         * @param picture the picture it was read from, in the same coordinates, such as the
         *     bitmap given to {@link TextRecognizer#recognize}
         */
        @AnyThread
        public Builder(@NonNull RecognizedText recognized, @NonNull Bitmap picture) {
            mRecognized = recognized;
            mPicture = picture;
        }

        /**
         * Reads the colours from what a camera preview shows now, for text from
         * {@link com.xlythe.view.camera.CameraView#enterTextRecognizer}: pass
         * {@code cameraView.asTextureView()}.
         *
         * @param recognized the text whose blocks are given new text, in the preview's
         *     coordinates
         * @param preview the view the camera is previewed on
         */
        @MainThread
        public Builder(@NonNull RecognizedText recognized, @NonNull TextureView preview) {
            this(recognized, shown(preview));
        }

        /**
         * What a texture view shows: its texture drawn through the view's own transform, which
         * turns and crops a camera preview to fill the view, and which {@code getBitmap()}
         * leaves out. Clear where the texture isn't ready.
         */
        @MainThread
        @NonNull
        private static Bitmap shown(@NonNull TextureView preview) {
            int width = Math.max(1, preview.getWidth());
            int height = Math.max(1, preview.getHeight());
            Bitmap shown = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Bitmap content = preview.getBitmap(width, height);
            if (content != null) {
                Canvas canvas = new Canvas(shown);
                canvas.concat(preview.getTransform(null));
                canvas.drawBitmap(content, 0, 0, new Paint(Paint.FILTER_BITMAP_FLAG));
                content.recycle();
            }
            return shown;
        }

        /**
         * Draws text in place of a block, or nothing in place of it for empty text.
         *
         * @param block one of the recognised text's blocks
         * @throws IllegalArgumentException if the block is not one of them
         */
        @AnyThread
        @NonNull
        public Builder setText(@NonNull RecognizedText.Block block, @NonNull CharSequence text) {
            if (!mRecognized.getBlocks().contains(block)) {
                throw new IllegalArgumentException("Not one of the recognised blocks: " + block);
            }
            mTexts.put(block, text);
            return this;
        }

        /**
         * Reads each block's colours from the picture, and lays its text out. Off the main thread
         * for a lot of text, since it reads pixels and measures text.
         */
        @AnyThread
        @NonNull
        public TranslatedText build() {
            List<Replacement> replacements = new ArrayList<>();
            for (RecognizedText.Block block : mRecognized.getBlocks()) {
                CharSequence text = mTexts.get(block);
                if (text == null) {
                    continue;
                }
                Replacement replacement = Replacement.of(block, text, mPicture);
                if (replacement != null) {
                    replacements.add(replacement);
                }
            }
            return new TranslatedText(replacements);
        }
    }

    /** One block and what is drawn in place of it. */
    private static final class Replacement {
        /** Where the block is: top left, top right, bottom right, bottom left, x then y. */
        private final float[] mCorners;
        /** The box's width, in the units its text is laid out in. */
        private final float mBoxWidth;
        /** The box's height, in the same units. */
        private final float mBoxHeight;
        /** How many lines the block was read as, which sizes the padding and the text. */
        private final int mLines;
        /** The app's text. */
        private final CharSequence mText;
        /** The colour around the block. */
        @ColorInt private final int mBackground;
        /** The colour of the block's ink. */
        @ColorInt private final int mInk;
        /** The text laid out to fit the box, shared by every transform of it. */
        @Nullable private final StaticLayout mLayout;
        /** Fills the box with the background. */
        private final Paint mFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        /**
         * What the fill covers, in the box's units: the padded box, and the block's own ink
         * wherever it reaches past that.
         */
        private final RectF mCover;
        /** Where the text is laid out across, in the box's units: the box, or its ink's span. */
        private final float mTextLeft;

        private Replacement(@NonNull float[] corners, float boxWidth, float boxHeight, int lines,
                @NonNull CharSequence text, @ColorInt int background, @ColorInt int ink,
                @Nullable StaticLayout layout, @NonNull RectF cover, float textLeft) {
            mCorners = corners;
            mBoxWidth = boxWidth;
            mBoxHeight = boxHeight;
            mLines = lines;
            mText = text;
            mBackground = background;
            mInk = ink;
            mLayout = layout;
            mFill.setColor(background);
            mCover = cover;
            mTextLeft = textLeft;
        }

        /** The block's replacement, or null for a block too small to hold anything. */
        @Nullable
        static Replacement of(@NonNull RecognizedText.Block block, @NonNull CharSequence text,
                @NonNull Bitmap picture) {
            float[] corners = block.getCornerPoints();
            float width = (distance(corners, 0, 1) + distance(corners, 3, 2)) / 2f;
            float height = (distance(corners, 0, 3) + distance(corners, 1, 2)) / 2f;
            Matrix boxToText = boxToCorners(width, height, corners);
            if (width < 1f || height < 1f || boxToText == null) {
                return null;
            }
            int lines = Math.max(1, block.getLines().size());
            int background = surroundingColor(picture, boxToText, width, height, lines);
            int ink = inkColor(picture, boxToText, width, height, lines, background);
            // The original text is covered wherever its ink is, even where the box misses it, so
            // none of it shows beside the new text, however short that is.
            RectF inkBounds = inkBounds(picture, boxToText, width, height, lines, background,
                    ink);
            float line = height / lines;
            float pad = PAD_FRACTION * line;
            float margin = INK_MARGIN * line;
            RectF cover = new RectF(-pad, -pad, width + pad, height + pad);
            cover.union(inkBounds.left - margin, inkBounds.top - margin,
                    inkBounds.right + margin, inkBounds.bottom + margin);
            // The new text starts where the old did.
            float textWidth = inkBounds.right - inkBounds.left;
            StaticLayout layout = text.length() == 0 ? null
                    : fit(text, ink, textWidth, height, line);
            return new Replacement(corners, width, height, lines, text, background, ink, layout,
                    cover, inkBounds.left);
        }

        @NonNull
        Replacement transform(@NonNull Matrix matrix) {
            float[] corners = mCorners.clone();
            matrix.mapPoints(corners);
            return new Replacement(corners, mBoxWidth, mBoxHeight, mLines, mText, mBackground,
                    mInk, mLayout, mCover, mTextLeft);
        }

        void draw(@NonNull Canvas canvas) {
            Matrix boxToCanvas = boxToCorners(mBoxWidth, mBoxHeight, mCorners);
            if (boxToCanvas == null) {
                return;
            }
            int saved = canvas.save();
            canvas.concat(boxToCanvas);
            canvas.drawRect(mCover, mFill);
            StaticLayout layout = mLayout;
            if (layout != null) {
                canvas.translate(mTextLeft, (mBoxHeight - layout.getHeight()) / 2f);
                layout.draw(canvas);
            }
            canvas.restoreToCount(saved);
        }
    }

    /** The distance between two of four corners, given by index. */
    private static float distance(@NonNull float[] corners, int from, int to) {
        return (float) Math.hypot(corners[to * 2] - corners[from * 2],
                corners[to * 2 + 1] - corners[from * 2 + 1]);
    }

    /**
     * Maps an upright box of a size onto a block's corners, turned, slanted and mirrored as they
     * are: its top left onto the top left corner, its top edge along the top, and its left edge
     * down the left. Text read from a picture sits in a parallelogram near enough for that.
     *
     * @return the matrix, or null where the corners are too degenerate to map onto
     */
    @VisibleForTesting
    @Nullable
    static Matrix boxToCorners(float width, float height, @NonNull float[] corners) {
        if (width <= 0f || height <= 0f) {
            return null;
        }
        float acrossX = (corners[2] - corners[0]) / width;
        float acrossY = (corners[3] - corners[1]) / width;
        float downX = (corners[6] - corners[0]) / height;
        float downY = (corners[7] - corners[1]) / height;
        if (Math.abs(acrossX * downY - downX * acrossY) < 1e-6f) {
            return null;
        }
        Matrix matrix = new Matrix();
        matrix.setValues(new float[] {
                acrossX, downX, corners[0],
                acrossY, downY, corners[1],
                0f, 0f, 1f});
        return matrix;
    }

    /**
     * The colour behind a box's text: the middle value of each channel over a ring just outside
     * the box, where nothing of the text reaches, and over the box itself, where the text's
     * strokes are the fewer points. The box counts as well because a sign's panel can end
     * within the ring's reach, with a wall beyond it. Points off the picture are skipped; with
     * none on it, white.
     */
    @VisibleForTesting
    @ColorInt
    static int surroundingColor(@NonNull Bitmap picture, @NonNull Matrix boxToText,
            float width, float height, int lines) {
        float reach = (PAD_FRACTION + SURROUND_FRACTION) * height / lines;
        List<Integer> samples = new ArrayList<>();
        for (int i = 0; i <= SURROUND_SAMPLES_PER_SIDE; i++) {
            float along = i / (float) SURROUND_SAMPLES_PER_SIDE;
            float x = -reach + along * (width + 2 * reach);
            float y = -reach + along * (height + 2 * reach);
            addSample(samples, picture, boxToText, x, -reach);
            addSample(samples, picture, boxToText, x, height + reach);
            addSample(samples, picture, boxToText, -reach, y);
            addSample(samples, picture, boxToText, width + reach, y);
        }
        int rows = INK_ROWS_PER_LINE * lines;
        for (int row = 0; row < rows; row++) {
            for (int column = 0; column < INK_COLUMNS; column++) {
                addSample(samples, picture, boxToText, (column + 0.5f) * width / INK_COLUMNS,
                        (row + 0.5f) * height / rows);
            }
        }
        if (samples.isEmpty()) {
            return Color.WHITE;
        }
        return Color.rgb(median(samples, 16), median(samples, 8), median(samples, 0));
    }

    /**
     * The colour of the text in a box: the mean of the points inside it least like the
     * background, which are its strokes. Where those are too close to the background to read,
     * black or white, whichever stands out from it more.
     */
    @VisibleForTesting
    @ColorInt
    static int inkColor(@NonNull Bitmap picture, @NonNull Matrix boxToText, float width,
            float height, int lines, @ColorInt int background) {
        List<Integer> samples = new ArrayList<>();
        int rows = INK_ROWS_PER_LINE * lines;
        for (int row = 0; row < rows; row++) {
            for (int column = 0; column < INK_COLUMNS; column++) {
                addSample(samples, picture, boxToText, (column + 0.5f) * width / INK_COLUMNS,
                        (row + 0.5f) * height / rows);
            }
        }
        int ink = contrasting(background);
        if (!samples.isEmpty()) {
            Integer[] sorted = samples.toArray(new Integer[0]);
            Arrays.sort(sorted, (a, b) -> Integer.compare(difference(b, background),
                    difference(a, background)));
            int count = Math.max(1, Math.round(sorted.length * INK_SHARE));
            long red = 0;
            long green = 0;
            long blue = 0;
            for (int i = 0; i < count; i++) {
                red += Color.red(sorted[i]);
                green += Color.green(sorted[i]);
                blue += Color.blue(sorted[i]);
            }
            int mean = Color.rgb((int) (red / count), (int) (green / count),
                    (int) (blue / count));
            if (Math.abs(luminance(mean) - luminance(background)) >= MIN_CONTRAST) {
                ink = mean;
            }
        }
        return ink;
    }

    /**
     * Where a block's ink is, in the box's units: the box itself, grown to take in ink of the
     * block's that reaches past it. Each side is followed out from the box's edge while ink
     * keeps coming within a {@link #INK_GAP} of the last, up to {@link #INK_REACH_ACROSS} of a
     * line past the sides and {@link #INK_REACH_DOWN} above and below. A box that sits on its
     * text comes back as it is; one that starts a letter late takes in that letter.
     *
     * @param ink the ink's colour; points nearer it than the background, by half the way
     *     between them, are ink
     */
    @VisibleForTesting
    @NonNull
    static RectF inkBounds(@NonNull Bitmap picture, @NonNull Matrix boxToText, float width,
            float height, int lines, @ColorInt int background, @ColorInt int ink) {
        float line = height / lines;
        int threshold = Math.max(MIN_INK_DIFFERENCE, difference(ink, background) / 2);
        float gap = INK_GAP * line;
        // Columns are read down the box's own height, so the lines above and below it count
        // for nothing; rows across whatever width the columns found.
        float left = -outward(picture, boxToText, threshold, background, gap,
                INK_REACH_ACROSS * line, 0f, -1f, 0f, height, true);
        float right = width + outward(picture, boxToText, threshold, background, gap,
                INK_REACH_ACROSS * line, width, 1f, 0f, height, true);
        float top = -outward(picture, boxToText, threshold, background, gap,
                INK_REACH_DOWN * line, 0f, -1f, left, right, false);
        float bottom = height + outward(picture, boxToText, threshold, background, gap,
                INK_REACH_DOWN * line, height, 1f, left, right, false);
        return new RectF(left, top, right, bottom);
    }

    /**
     * How far past one edge of a box its ink reaches: lines of points parallel to the edge are
     * read outward, one box unit apart, until more than a gap of them hold no ink, and the
     * furthest that held ink is the answer, or 0 for none.
     *
     * @param edge where the edge is, across for a side and down for the top or bottom
     * @param direction 1 to read away from the box's origin, -1 towards it
     * @param from where each line of points starts, along the edge
     * @param to where each ends
     * @param side whether the edge is a side, so the lines run down, or else across
     */
    private static float outward(@NonNull Bitmap picture, @NonNull Matrix boxToText,
            int threshold, @ColorInt int background, float gap, float reach, float edge,
            float direction, float from, float to, boolean side) {
        float furthest = 0f;
        int samples = Math.max(2, (int) Math.ceil(to - from));
        float[] point = new float[2];
        // A gap is the run of lines between two that hold ink.
        for (float out = 0.5f; out <= reach && out - furthest - 1f <= gap; out += 1f) {
            float at = edge + direction * out;
            for (int i = 0; i < samples; i++) {
                float along = from + (i + 0.5f) * (to - from) / samples;
                point[0] = side ? at : along;
                point[1] = side ? along : at;
                boxToText.mapPoints(point);
                int px = (int) Math.floor(point[0]);
                int py = (int) Math.floor(point[1]);
                if (px >= 0 && py >= 0 && px < picture.getWidth() && py < picture.getHeight()
                        && difference(picture.getPixel(px, py), background) >= threshold) {
                    furthest = out;
                    break;
                }
            }
        }
        return furthest;
    }

    /** Lays text out as large as fits the box, and no larger than one of its lines. */
    @NonNull
    private static StaticLayout fit(@NonNull CharSequence text, @ColorInt int ink, float width,
            float height, float lineHeight) {
        TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(ink);
        int layoutWidth = Math.max(1, (int) Math.floor(width));
        float size = largestFittingSize(lineHeight, candidate ->
                layout(text, paint, candidate, layoutWidth).getHeight() <= height);
        return layout(text, paint, size, layoutWidth);
    }

    /** Whether text at a size fits, for {@link #largestFittingSize}. */
    @VisibleForTesting
    interface Fits {
        boolean at(float size);
    }

    /**
     * The largest size that fits, at most the most given, found to within
     * {@link #FIT_PRECISION} of it. Text that fits at no size is drawn at the smallest tried.
     */
    @VisibleForTesting
    static float largestFittingSize(float most, @NonNull Fits fits) {
        if (fits.at(most)) {
            return most;
        }
        float low = 0f;
        float high = most;
        while (high - low > FIT_PRECISION * most) {
            float middle = (low + high) / 2f;
            if (fits.at(middle)) {
                low = middle;
            } else {
                high = middle;
            }
        }
        return Math.max(low, FIT_PRECISION * most);
    }

    @NonNull
    @SuppressWarnings("deprecation")
    private static StaticLayout layout(@NonNull CharSequence text, @NonNull TextPaint paint,
            float size, int width) {
        paint.setTextSize(Math.max(0.1f, size));
        return Build.VERSION.SDK_INT >= 23
                ? StaticLayout.Builder.obtain(text, 0, text.length(), new TextPaint(paint), width)
                        .setIncludePad(false).build()
                : new StaticLayout(text, new TextPaint(paint), width,
                        Layout.Alignment.ALIGN_NORMAL, 1f, 0f, false);
    }

    /** Reads the picture at a point of the box, if the point is on it. */
    private static void addSample(@NonNull List<Integer> samples, @NonNull Bitmap picture,
            @NonNull Matrix boxToText, float x, float y) {
        float[] point = {x, y};
        boxToText.mapPoints(point);
        int px = (int) Math.floor(point[0]);
        int py = (int) Math.floor(point[1]);
        if (px < 0 || py < 0 || px >= picture.getWidth() || py >= picture.getHeight()) {
            return;
        }
        samples.add(picture.getPixel(px, py));
    }

    /** The middle value of one channel, picked out by its shift. */
    private static int median(@NonNull List<Integer> colors, int shift) {
        int[] values = new int[colors.size()];
        for (int i = 0; i < values.length; i++) {
            values[i] = (colors.get(i) >> shift) & 0xFF;
        }
        Arrays.sort(values);
        return values[values.length / 2];
    }

    /** How far apart two colours are, channel by channel. */
    private static int difference(@ColorInt int a, @ColorInt int b) {
        return Math.abs(Color.red(a) - Color.red(b)) + Math.abs(Color.green(a) - Color.green(b))
                + Math.abs(Color.blue(a) - Color.blue(b));
    }

    /** Luminance out of 255. */
    private static int luminance(@ColorInt int color) {
        return (299 * Color.red(color) + 587 * Color.green(color) + 114 * Color.blue(color))
                / 1000;
    }

    /** Black or white, whichever stands out from a colour more. */
    @ColorInt
    private static int contrasting(@ColorInt int color) {
        return luminance(color) >= 128 ? Color.BLACK : Color.WHITE;
    }
}
