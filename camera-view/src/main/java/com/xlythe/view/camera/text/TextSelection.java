package com.xlythe.view.camera.text;

import android.graphics.RectF;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Which words of some recognised text are selected: a run of them in reading order, from a first
 * to a last, as a text view's selection is a run of characters. The arithmetic of
 * {@link TextSelectionView}, kept apart from drawing and touch so it can be checked on its own.
 */
final class TextSelection {
    /** One word, and where it is in the text's blocks and lines. */
    static final class Slot {
        /** The block's index. */
        final int block;
        /** The line's index in its block. */
        final int line;
        /** The word's index in its line. */
        final int word;
        /** The word itself. */
        final RecognizedText.Word piece;

        Slot(int block, int line, int word, @NonNull RecognizedText.Word piece) {
            this.block = block;
            this.line = line;
            this.word = word;
            this.piece = piece;
        }
    }

    /** The text selected from. */
    @NonNull private final RecognizedText mText;
    /** Every word, in reading order. */
    private final List<Slot> mSlots = new ArrayList<>();
    /** The first selected word's index, or -1 for no selection. */
    private int mStart = -1;
    /** The last selected word's index, or -1. */
    private int mEnd = -1;

    TextSelection(@NonNull RecognizedText text) {
        mText = text;
        List<RecognizedText.Block> blocks = text.getBlocks();
        for (int b = 0; b < blocks.size(); b++) {
            List<RecognizedText.Line> lines = blocks.get(b).getLines();
            for (int l = 0; l < lines.size(); l++) {
                List<RecognizedText.Word> words = lines.get(l).getWords();
                for (int w = 0; w < words.size(); w++) {
                    mSlots.add(new Slot(b, l, w, words.get(w)));
                }
            }
        }
    }

    /** The text selected from. */
    @NonNull
    RecognizedText getText() {
        return mText;
    }

    /** How many words there are. */
    int size() {
        return mSlots.size();
    }

    /** A word, by its index in reading order. */
    @NonNull
    Slot slot(int index) {
        return mSlots.get(index);
    }

    boolean hasSelection() {
        return mStart >= 0;
    }

    /** The first selected word's index, or -1. */
    int getStart() {
        return mStart;
    }

    /** The last selected word's index, or -1. */
    int getEnd() {
        return mEnd;
    }

    /** Selects the words from one index to another, in either order. */
    void select(int from, int to) {
        if (from < 0 || to < 0 || from >= mSlots.size() || to >= mSlots.size()) {
            throw new IndexOutOfBoundsException("No word " + from + " or " + to);
        }
        mStart = Math.min(from, to);
        mEnd = Math.max(from, to);
    }

    /** Selects every word, if there are any. */
    void selectAll() {
        if (!mSlots.isEmpty()) {
            select(0, mSlots.size() - 1);
        }
    }

    void clear() {
        mStart = -1;
        mEnd = -1;
    }

    /** Moves the start of the selection to a word, no further than its end. */
    void moveStart(int index) {
        if (hasSelection() && index >= 0) {
            mStart = Math.min(index, mEnd);
        }
    }

    /** Moves the end of the selection to a word, no further back than its start. */
    void moveEnd(int index) {
        if (hasSelection() && index >= 0) {
            mEnd = Math.min(Math.max(index, mStart), mSlots.size() - 1);
        }
    }

    /**
     * The word under a point: the one whose corners hold it, or failing that the nearest within
     * a distance, for a finger that lands just off a short word.
     *
     * @return the word's index, or -1 for none
     */
    int wordAt(float x, float y, float slop) {
        int nearest = -1;
        float nearestDistance = slop;
        for (int i = 0; i < mSlots.size(); i++) {
            float[] corners = mSlots.get(i).piece.corners();
            if (contains(corners, x, y)) {
                return i;
            }
            float distance = distance(corners, x, y);
            if (distance <= nearestDistance) {
                nearest = i;
                nearestDistance = distance;
            }
        }
        return nearest;
    }

    /** The word nearest a point, however far, or -1 when there are none: for a dragged handle. */
    int nearestWord(float x, float y) {
        return wordAt(x, y, Float.MAX_VALUE);
    }

    /**
     * The selected text, as it reads: words on a line with what the line has between them, and
     * a new line between lines.
     */
    @NonNull
    String getSelectedText() {
        if (!hasSelection()) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        int index = mStart;
        while (index <= mEnd) {
            Slot first = mSlots.get(index);
            int last = index;
            while (last + 1 <= mEnd && mSlots.get(last + 1).block == first.block
                    && mSlots.get(last + 1).line == first.line) {
                last++;
            }
            if (text.length() > 0) {
                text.append('\n');
            }
            RecognizedText.Line line =
                    mText.getBlocks().get(first.block).getLines().get(first.line);
            text.append(line.textBetween(first.word, mSlots.get(last).word));
            index = last + 1;
        }
        return text.toString();
    }

    /** The smallest upright rectangle holding every selected word, or null with none. */
    @Nullable
    RectF getSelectionBounds() {
        if (!hasSelection()) {
            return null;
        }
        RectF bounds = mSlots.get(mStart).piece.getBoundingBox();
        for (int i = mStart + 1; i <= mEnd; i++) {
            bounds.union(mSlots.get(i).piece.getBoundingBox());
        }
        return bounds;
    }

    /**
     * Whether a convex four-cornered shape holds a point, whichever way round its corners go:
     * a mirrored preview turns clockwise corners anticlockwise.
     */
    static boolean contains(@NonNull float[] corners, float x, float y) {
        boolean anyLeft = false;
        boolean anyRight = false;
        for (int i = 0; i < 4; i++) {
            float ax = corners[i * 2];
            float ay = corners[i * 2 + 1];
            float bx = corners[(i + 1) % 4 * 2];
            float by = corners[(i + 1) % 4 * 2 + 1];
            float cross = (bx - ax) * (y - ay) - (by - ay) * (x - ax);
            if (cross > 0) {
                anyLeft = true;
            } else if (cross < 0) {
                anyRight = true;
            }
        }
        return !(anyLeft && anyRight);
    }

    /** How far a point is from the nearest edge of a four-cornered shape. */
    static float distance(@NonNull float[] corners, float x, float y) {
        float nearest = Float.MAX_VALUE;
        for (int i = 0; i < 4; i++) {
            nearest = Math.min(nearest, segmentDistance(corners[i * 2], corners[i * 2 + 1],
                    corners[(i + 1) % 4 * 2], corners[(i + 1) % 4 * 2 + 1], x, y));
        }
        return nearest;
    }

    private static float segmentDistance(float ax, float ay, float bx, float by, float x,
            float y) {
        float dx = bx - ax;
        float dy = by - ay;
        float length = dx * dx + dy * dy;
        float t = length == 0 ? 0 : Math.max(0, Math.min(1, ((x - ax) * dx + (y - ay) * dy)
                / length));
        float px = ax + t * dx - x;
        float py = ay + t * dy - y;
        return (float) Math.sqrt(px * px + py * py);
    }
}
