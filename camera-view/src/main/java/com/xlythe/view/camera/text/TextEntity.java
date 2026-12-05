package com.xlythe.view.camera.text;

import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * Something with a meaning found in recognised text: a phone number, an email or postal address,
 * a web address, or a date and time. {@link TextEntities#extract} finds them, and
 * {@link TextIntents} turns them into intents the app can offer.
 */
public final class TextEntity {
    /** A phone number. */
    public static final int TYPE_PHONE = 0;
    /** An email address. */
    public static final int TYPE_EMAIL = 1;
    /** A postal address. */
    public static final int TYPE_ADDRESS = 2;
    /** A web address. */
    public static final int TYPE_URL = 3;
    /** A date, a time, or both; {@link #getTimeMillis} says when. */
    public static final int TYPE_DATE_TIME = 4;

    /** The kinds of entity there are. */
    @IntDef({TYPE_PHONE, TYPE_EMAIL, TYPE_ADDRESS, TYPE_URL, TYPE_DATE_TIME})
    @Retention(RetentionPolicy.SOURCE)
    public @interface Type {}

    /** What kind of entity this is. */
    @Type private final int mType;
    /** The entity as it was written. */
    private final String mText;
    /** Where it starts in the text it was found in, as a character offset. */
    private final int mStart;
    /** Where it ends in that text, exclusive. */
    private final int mEnd;
    /** When a date and time is, in milliseconds since the epoch, or 0 for other kinds. */
    private final long mTimeMillis;

    /**
     * @param start where it starts in the text it was found in
     * @param end where it ends, exclusive
     * @param timeMillis when a date and time is, in milliseconds since the epoch; 0 otherwise
     */
    public TextEntity(@Type int type, @NonNull String text, int start, int end, long timeMillis) {
        mType = type;
        mText = text;
        mStart = start;
        mEnd = end;
        mTimeMillis = timeMillis;
    }

    /** What kind of entity this is. */
    @Type
    public int getType() {
        return mType;
    }

    /** The entity as it was written, such as "+1 650 555 0100". */
    @NonNull
    public String getText() {
        return mText;
    }

    /** Where the entity starts in the text it was found in. */
    public int getStart() {
        return mStart;
    }

    /** Where the entity ends in the text it was found in, exclusive. */
    public int getEnd() {
        return mEnd;
    }

    /**
     * When a {@link #TYPE_DATE_TIME} is, in milliseconds since the epoch, read in the device's
     * time zone; 0 for any other kind, and for a date whose time wasn't read, as for one the
     * system's classifier found in a {@link TextSelectionView}.
     */
    public long getTimeMillis() {
        return mTimeMillis;
    }

    @Override
    public boolean equals(@Nullable Object other) {
        if (!(other instanceof TextEntity)) {
            return false;
        }
        TextEntity that = (TextEntity) other;
        return mType == that.mType && mStart == that.mStart && mEnd == that.mEnd
                && mTimeMillis == that.mTimeMillis && mText.equals(that.mText);
    }

    @Override
    public int hashCode() {
        return ((mType * 31 + mText.hashCode()) * 31 + mStart) * 31 + mEnd;
    }

    @NonNull
    @Override
    public String toString() {
        return "TextEntity{" + mType + " '" + mText + "' " + mStart + ".." + mEnd + "}";
    }
}
