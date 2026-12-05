package com.xlythe.view.camera;

import android.graphics.PointF;

import androidx.annotation.FloatRange;
import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.text.RecognizedText;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.Arrays;

/**
 * Something useful the camera noticed while a shot is framed, for the app to offer an action
 * on: a code to open, a document to scan, or text to copy, a business card to add as a contact
 * or a Wi-Fi network to join.
 *
 * <p>Turn detections on with {@link CameraView#setDetections}, and hear what's in view through a
 * {@link CameraView.SuggestionListener}. A suggestion is a snapshot: as the thing moves or the
 * camera does, the listener hears a new one with the same {@link #getId()}.</p>
 */
public final class Suggestion {
    /** What was noticed, and the detections {@link CameraView#setDetections} turns on. */
    @IntDef(flag = true, value = {BARCODE, DOCUMENT, TEXT})
    @Retention(RetentionPolicy.SOURCE)
    public @interface Kind {}

    /** A QR code or a barcode of any format. {@link #getBarcode()} says what it holds. */
    public static final int BARCODE = 1;

    /** A page, a receipt or a card. {@link #getDocumentType()} says which. */
    public static final int DOCUMENT = 1 << 1;

    /**
     * Text on a page, a card, a receipt or a sticker, or any text in view when nothing else is
     * looked for. {@link #getText()} says what it reads.
     */
    public static final int TEXT = 1 << 2;

    /** What a document is, by its shape. */
    @IntDef({DOCUMENT_NONE, DOCUMENT_PAGE, DOCUMENT_RECEIPT, DOCUMENT_CARD})
    @Retention(RetentionPolicy.SOURCE)
    public @interface DocumentType {}

    /** Not a document. */
    public static final int DOCUMENT_NONE = 0;

    /** A sheet of paper, or anything squarer than a card. */
    public static final int DOCUMENT_PAGE = 1;

    /** A till receipt: long and narrow. */
    public static final int DOCUMENT_RECEIPT = 2;

    /** A business card or an ID card. */
    public static final int DOCUMENT_CARD = 3;

    /** Tells this thing apart from others, and stays the same while it stays in view. */
    private final long mId;

    /** What was noticed. */
    @Kind
    private final int mKind;

    /** What a code holds, or null for anything else. */
    @Nullable
    private final Barcode mBarcode;

    /** What a document is, or the one text is on, or {@link #DOCUMENT_NONE}. */
    @DocumentType
    private final int mDocumentType;

    /** What text reads, with its corners on the view, or null for anything else. */
    @Nullable
    private final RecognizedText mText;

    /** The Wi-Fi network text names, or null. */
    @Nullable
    private final WifiNetwork mWifiNetwork;

    /** Its four corners on the view, each x then y, clockwise from the top left. */
    @NonNull
    private final float[] mCorners;

    /** How sure the camera is, from 0 to 1. */
    private final float mConfidence;

    Suggestion(long id, @Kind int kind, @Nullable Barcode barcode,
            @DocumentType int documentType, @NonNull float[] corners, float confidence) {
        this(id, kind, barcode, documentType, null, null, corners, confidence);
    }

    Suggestion(long id, @Kind int kind, @Nullable Barcode barcode,
            @DocumentType int documentType, @Nullable RecognizedText text,
            @Nullable WifiNetwork wifiNetwork, @NonNull float[] corners, float confidence) {
        mId = id;
        mKind = kind;
        mBarcode = barcode;
        mDocumentType = documentType;
        mText = text;
        mWifiNetwork = wifiNetwork;
        mCorners = corners.clone();
        mConfidence = confidence;
    }

    /**
     * Tells this thing apart from others in view. Each later suggestion for the same code,
     * document or text has the same id, until it has been out of view long enough to be
     * forgotten.
     */
    public long getId() {
        return mId;
    }

    /** What was noticed: {@link #BARCODE}, {@link #DOCUMENT} or {@link #TEXT}. */
    @Kind
    public int getKind() {
        return mKind;
    }

    /**
     * What a code holds, parsed where it has a known form: a link, a Wi-Fi network, a contact,
     * and so on. Null for anything but a {@link #BARCODE}.
     */
    @Nullable
    public Barcode getBarcode() {
        return mBarcode;
    }

    /**
     * What a {@link #DOCUMENT} is, by its shape: {@link #DOCUMENT_PAGE},
     * {@link #DOCUMENT_RECEIPT} or {@link #DOCUMENT_CARD}. For {@link #TEXT}, the document it is
     * read off, so a card's text is a business card's; {@link #DOCUMENT_NONE} for text on no
     * document, and for anything else.
     */
    @DocumentType
    public int getDocumentType() {
        return mDocumentType;
    }

    /**
     * What {@link #TEXT} reads, in blocks, lines and words, each with its corners in the view's
     * pixels, as {@link CameraView#enterTextRecognizer} gives them. Text is read less often than
     * a page is found, so between reads it moves with the page it is on. Null for anything but
     * {@link #TEXT}.
     *
     * <p>{@link com.xlythe.view.camera.text.TextEntities} finds its phone numbers and
     * addresses, and {@link com.xlythe.view.camera.text.TextIntents#newContact} turns a business
     * card's into a new contact.</p>
     */
    @Nullable
    public RecognizedText getText() {
        return mText;
    }

    /**
     * The Wi-Fi network {@link #TEXT} names, as a router's sticker prints it: a network's name
     * labelled "SSID", "Network" or the like, and its password labelled "Password" or "Key" where
     * it has one. Null for text that names none, and for anything but {@link #TEXT}.
     */
    @Nullable
    public WifiNetwork getWifiNetwork() {
        return mWifiNetwork;
    }

    /**
     * Its four corners in the view's pixels, clockwise as the screen draws them from the one
     * nearest its top left. A new array each call.
     */
    @NonNull
    public PointF[] getCorners() {
        PointF[] corners = new PointF[4];
        for (int i = 0; i < 4; i++) {
            corners[i] = new PointF(mCorners[i * 2], mCorners[i * 2 + 1]);
        }
        return corners;
    }

    /**
     * How sure the camera is, from 0 to 1: how cleanly it stands out, and how steadily it has
     * been seen in the last few frames looked at. A code read is read exactly, so its
     * confidence is how steadily it's seen. Text's is how sure the model is of what it read.
     */
    @FloatRange(from = 0, to = 1)
    public float getConfidence() {
        return mConfidence;
    }

    /** The corners as the suggestion holds them, each x then y. */
    @NonNull
    float[] corners() {
        return mCorners;
    }

    @Override
    public boolean equals(@Nullable Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Suggestion)) {
            return false;
        }
        Suggestion that = (Suggestion) other;
        return mId == that.mId && mKind == that.mKind && mDocumentType == that.mDocumentType
                && Float.compare(mConfidence, that.mConfidence) == 0
                && Arrays.equals(mCorners, that.mCorners)
                && sameCode(mBarcode, that.mBarcode)
                && (mText == null ? that.mText == null : mText.equals(that.mText))
                && (mWifiNetwork == null ? that.mWifiNetwork == null
                        : mWifiNetwork.equals(that.mWifiNetwork));
    }

    @Override
    public int hashCode() {
        int hash = (int) (mId ^ (mId >>> 32));
        hash = 31 * hash + mKind;
        hash = 31 * hash + mDocumentType;
        hash = 31 * hash + Float.floatToIntBits(mConfidence);
        hash = 31 * hash + Arrays.hashCode(mCorners);
        String raw = mBarcode == null ? null : mBarcode.getRawValue();
        hash = 31 * hash + (raw == null ? 0 : raw.hashCode());
        hash = 31 * hash + (mText == null ? 0 : mText.getText().hashCode());
        return 31 * hash + (mWifiNetwork == null ? 0 : mWifiNetwork.hashCode());
    }

    @NonNull
    @Override
    public String toString() {
        return "Suggestion{id=" + mId + ", kind=" + mKind
                + (mBarcode != null ? ", barcode=" + mBarcode.getRawValue() : "")
                + (mKind != BARCODE ? ", document=" + mDocumentType : "")
                + (mText != null ? ", text=" + mText.getText().length() + " characters" : "")
                + (mWifiNetwork != null ? ", wifi=" + mWifiNetwork : "")
                + ", corners=" + Arrays.toString(mCorners)
                + ", confidence=" + mConfidence + "}";
    }

    /** Whether two codes, either of which may be absent, say the same thing. */
    private static boolean sameCode(@Nullable Barcode a, @Nullable Barcode b) {
        if (a == null || b == null) {
            return a == b;
        }
        return a.getFormat() == b.getFormat() && equal(a.getRawValue(), b.getRawValue());
    }

    private static boolean equal(@Nullable String a, @Nullable String b) {
        return a == null ? b == null : a.equals(b);
    }
}
