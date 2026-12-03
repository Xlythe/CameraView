package com.xlythe.view.camera.caption;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * One line of live captions: what is being said, and what it means in another language.
 *
 * <p>A line is reported several times while it is spoken: as soon as there are words, again as
 * more are heard, again when its translation arrives, and once it has settled. Each report of a
 * line has the same {@link #getIndex}, so a caller shows the line by its index, replacing what it
 * showed for that index rather than adding to it. A translation can arrive for a line after the
 * next line has begun.</p>
 */
@AnyThread
public final class LiveCaption {
    /** Which line this is, counting from 0 when captioning starts. */
    private final int mIndex;
    /** What was said, in the language it was said in. */
    @NonNull private final String mText;
    /** What it means in the translation language, or null if there is none yet. */
    @Nullable private final String mTranslation;
    /** Whether the recognizer has settled on the text. */
    private final boolean mFinal;
    /** When the line began, in milliseconds since captioning started. */
    private final long mStartMs;
    /** When it ended, or how far it has got, in milliseconds since captioning started. */
    private final long mEndMs;

    LiveCaption(int index, @NonNull String text, @Nullable String translation, boolean settled,
            long startMs, long endMs) {
        mIndex = index;
        mText = text;
        mTranslation = translation;
        mFinal = settled;
        mStartMs = startMs;
        mEndMs = endMs;
    }

    /** Which line this is. Every report of the same line has the same index. */
    public int getIndex() {
        return mIndex;
    }

    /** What was said, in the language it was said in. */
    @NonNull
    public String getText() {
        return mText;
    }

    /**
     * What it means in the translation language, or null if no translation was asked for, it
     * hasn't arrived yet, or this line couldn't be translated.
     */
    @Nullable
    public String getTranslation() {
        return mTranslation;
    }

    /**
     * Whether the text has stopped changing. Until it has, the same line is reported again as
     * more of it is heard. A final line can still be reported once more, with its translation.
     */
    public boolean isFinal() {
        return mFinal;
    }

    /** When the line began, in milliseconds since captioning started. */
    public long getStartMs() {
        return mStartMs;
    }

    /** When it ended, or how far it has got while not final, in milliseconds. */
    public long getEndMs() {
        return mEndMs;
    }

    /** The same line with its translation. */
    @NonNull
    LiveCaption withTranslation(@NonNull String translation) {
        return new LiveCaption(mIndex, mText, translation, mFinal, mStartMs, mEndMs);
    }

    @NonNull
    @Override
    public String toString() {
        return "LiveCaption{" + mIndex + (mFinal ? " final " : " partial ") + mStartMs + "-"
                + mEndMs + " " + mText + (mTranslation == null ? "" : " -> " + mTranslation)
                + "}";
    }
}
