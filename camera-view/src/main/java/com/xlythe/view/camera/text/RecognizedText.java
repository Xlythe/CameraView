package com.xlythe.view.camera.text;

import android.graphics.Matrix;
import android.graphics.RectF;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The text recognised in a frame or a picture: blocks, such as a paragraph or a sign, made of
 * lines, made of words, in reading order.
 *
 * <p>Each piece has its text, its four corners and its confidence. The corners are in the
 * coordinates of whatever it was recognised from: the {@link com.xlythe.view.camera.CameraView}
 * for text from the camera, the picture's own pixels for text from a picture. Text on a slant has
 * corners on a slant, so draw it as the four points rather than as the bounding box.
 * {@link #transform} maps the lot into other coordinates, such as a zoomed picture's view.</p>
 *
 * <p>Recognise it with {@link com.xlythe.view.camera.CameraView#enterTextRecognizer} or
 * {@link TextRecognizer#recognize}, and let the user select and copy it with
 * {@link TextSelectionView}.</p>
 */
public final class RecognizedText {
    /** The blocks, in reading order. */
    private final List<Block> mBlocks;

    /** @hide */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public RecognizedText(@NonNull List<Block> blocks) {
        mBlocks = Collections.unmodifiableList(new ArrayList<>(blocks));
    }

    /** All of it, a block to a line, its lines as they were read. */
    @AnyThread
    @NonNull
    public String getText() {
        StringBuilder text = new StringBuilder();
        for (Block block : mBlocks) {
            if (text.length() > 0) {
                text.append('\n');
            }
            text.append(block.getText());
        }
        return text.toString();
    }

    /** The blocks, in reading order. Empty when there is no text. */
    @AnyThread
    @NonNull
    public List<Block> getBlocks() {
        return mBlocks;
    }

    /** Whether no text was found. */
    @AnyThread
    public boolean isEmpty() {
        return mBlocks.isEmpty();
    }

    /**
     * The same text with every corner mapped through a matrix: from a picture's pixels to the
     * view showing it, for instance.
     */
    @AnyThread
    @NonNull
    public RecognizedText transform(@NonNull Matrix matrix) {
        List<Block> blocks = new ArrayList<>(mBlocks.size());
        for (Block block : mBlocks) {
            blocks.add(block.transform(matrix));
        }
        return new RecognizedText(blocks);
    }

    @Override
    public boolean equals(@Nullable Object other) {
        return other instanceof RecognizedText && mBlocks.equals(((RecognizedText) other).mBlocks);
    }

    @Override
    public int hashCode() {
        return mBlocks.hashCode();
    }

    @NonNull
    @Override
    public String toString() {
        return "RecognizedText{" + mBlocks + "}";
    }

    /** What every piece of text has: its text, where it is, and how sure the model is. */
    abstract static class Piece {
        /** The text. */
        private final String mText;
        /** Top left, top right, bottom right then bottom left, each x then y, as read. */
        private final float[] mCorners;
        /** How sure the model is, from 0 to 1. */
        private final float mConfidence;
        /** The language as a BCP-47 tag, or null when the model does not say. */
        @Nullable private final String mLanguage;

        Piece(@NonNull String text, @NonNull float[] corners, float confidence,
                @Nullable String language) {
            if (corners.length != 8) {
                throw new IllegalArgumentException("Four corners are eight numbers");
            }
            mText = text;
            mCorners = corners.clone();
            mConfidence = confidence;
            mLanguage = language;
        }

        /** The text. */
        @AnyThread
        @NonNull
        public String getText() {
            return mText;
        }

        /**
         * The four corners as the text reads: top left, top right, bottom right, then bottom
         * left, each x then y. Turned with the text where it is on a slant.
         */
        @AnyThread
        @NonNull
        public float[] getCornerPoints() {
            return mCorners.clone();
        }

        /** The smallest upright rectangle that holds the four corners. */
        @AnyThread
        @NonNull
        public RectF getBoundingBox() {
            RectF bounds = new RectF(mCorners[0], mCorners[1], mCorners[0], mCorners[1]);
            for (int i = 2; i < 8; i += 2) {
                bounds.union(mCorners[i], mCorners[i + 1]);
            }
            return bounds;
        }

        /** How sure the model is that this is the text, from 0 to 1. */
        @AnyThread
        public float getConfidence() {
            return mConfidence;
        }

        /** The language, as a BCP-47 tag such as "en", or null when the model does not say. */
        @AnyThread
        @Nullable
        public String getLanguage() {
            return mLanguage;
        }

        /** The corners, mapped through a matrix. */
        @NonNull
        float[] mappedCorners(@NonNull Matrix matrix) {
            float[] corners = mCorners.clone();
            matrix.mapPoints(corners);
            return corners;
        }

        /** The corners without copying, for this package's own arithmetic. */
        @NonNull
        float[] corners() {
            return mCorners;
        }

        boolean samePiece(@NonNull Piece other) {
            return mText.equals(other.mText) && Arrays.equals(mCorners, other.mCorners)
                    && Float.compare(mConfidence, other.mConfidence) == 0
                    && (mLanguage == null ? other.mLanguage == null
                            : mLanguage.equals(other.mLanguage));
        }

        int pieceHash() {
            return Arrays.hashCode(new Object[] {mText, Arrays.hashCode(mCorners), mConfidence,
                    mLanguage});
        }
    }

    /** A paragraph, a sign or a column: lines that belong together. */
    public static final class Block extends Piece {
        /** The lines, top to bottom. */
        private final List<Line> mLines;

        /**
         * @param confidence the mean of the lines' confidences, since a model reports none for a
         *     block
         * @hide
         */
        @RestrictTo(RestrictTo.Scope.LIBRARY)
        public Block(@NonNull String text, @NonNull float[] corners, float confidence,
                @Nullable String language, @NonNull List<Line> lines) {
            super(text, corners, confidence, language);
            mLines = Collections.unmodifiableList(new ArrayList<>(lines));
        }

        /** The lines, in reading order. */
        @AnyThread
        @NonNull
        public List<Line> getLines() {
            return mLines;
        }

        @NonNull
        Block transform(@NonNull Matrix matrix) {
            List<Line> lines = new ArrayList<>(mLines.size());
            for (Line line : mLines) {
                lines.add(line.transform(matrix));
            }
            return new Block(getText(), mappedCorners(matrix), getConfidence(), getLanguage(),
                    lines);
        }

        @Override
        public boolean equals(@Nullable Object other) {
            return other instanceof Block && samePiece((Block) other)
                    && mLines.equals(((Block) other).mLines);
        }

        @Override
        public int hashCode() {
            return 31 * pieceHash() + mLines.hashCode();
        }

        @NonNull
        @Override
        public String toString() {
            return "Block{" + getText() + "}";
        }
    }

    /** One line of a block. */
    public static final class Line extends Piece {
        /** The words, in reading order. */
        private final List<Word> mWords;

        /** @hide */
        @RestrictTo(RestrictTo.Scope.LIBRARY)
        public Line(@NonNull String text, @NonNull float[] corners, float confidence,
                @Nullable String language, @NonNull List<Word> words) {
            super(text, corners, confidence, language);
            mWords = Collections.unmodifiableList(new ArrayList<>(words));
        }

        /** The words, in reading order. */
        @AnyThread
        @NonNull
        public List<Word> getWords() {
            return mWords;
        }

        /**
         * The line's text from the start of one of its words to the end of another, with
         * whatever the line has between them: a space between words, or nothing in a script
         * written without spaces.
         *
         * @param first the index of the first word
         * @param last the index of the last word, at least the first
         */
        @NonNull
        String textBetween(int first, int last) {
            String text = getText();
            int start = mWords.get(first).mStart;
            int end = mWords.get(last).mEnd;
            if (start >= 0 && end >= start && end <= text.length()) {
                return text.substring(start, end);
            }
            StringBuilder joined = new StringBuilder();
            for (int i = first; i <= last; i++) {
                if (joined.length() > 0) {
                    joined.append(' ');
                }
                joined.append(mWords.get(i).getText());
            }
            return joined.toString();
        }

        @NonNull
        Line transform(@NonNull Matrix matrix) {
            List<Word> words = new ArrayList<>(mWords.size());
            for (Word word : mWords) {
                words.add(word.transform(matrix));
            }
            return new Line(getText(), mappedCorners(matrix), getConfidence(), getLanguage(),
                    words);
        }

        @Override
        public boolean equals(@Nullable Object other) {
            return other instanceof Line && samePiece((Line) other)
                    && mWords.equals(((Line) other).mWords);
        }

        @Override
        public int hashCode() {
            return 31 * pieceHash() + mWords.hashCode();
        }

        @NonNull
        @Override
        public String toString() {
            return "Line{" + getText() + "}";
        }
    }

    /** One word of a line, or in a script written without spaces, a character or a few. */
    public static final class Word extends Piece {
        /** Where the word starts in its line's text, or -1 if it could not be found there. */
        private final int mStart;
        /** Where the word ends in its line's text, exclusive, or -1. */
        private final int mEnd;

        /**
         * @param start where the word starts in its line's text, or -1 if it is not found there
         * @param end where it ends, exclusive, or -1
         * @hide
         */
        @RestrictTo(RestrictTo.Scope.LIBRARY)
        public Word(@NonNull String text, @NonNull float[] corners, float confidence,
                @Nullable String language, int start, int end) {
            super(text, corners, confidence, language);
            mStart = start;
            mEnd = end;
        }

        @NonNull
        Word transform(@NonNull Matrix matrix) {
            return new Word(getText(), mappedCorners(matrix), getConfidence(), getLanguage(),
                    mStart, mEnd);
        }

        @Override
        public boolean equals(@Nullable Object other) {
            return other instanceof Word && samePiece((Word) other)
                    && mStart == ((Word) other).mStart && mEnd == ((Word) other).mEnd;
        }

        @Override
        public int hashCode() {
            return 31 * pieceHash() + mStart * 7 + mEnd;
        }

        @NonNull
        @Override
        public String toString() {
            return "Word{" + getText() + "}";
        }
    }
}
