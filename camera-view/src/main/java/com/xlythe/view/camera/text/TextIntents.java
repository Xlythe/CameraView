package com.xlythe.view.camera.text;

import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.provider.CalendarContract;
import android.provider.ContactsContract;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Ready-made intents for what {@link TextEntities} finds: a business card becomes a new contact,
 * filled in; a phone number a call, an address a map, a date an event. The app decides which to
 * offer and how; nothing here starts an activity.
 */
public final class TextIntents {
    /**
     * The longest side of a card's picture in a contact, in pixels: the contact keeps a small
     * photo, and an intent's extras have to fit in a binder transaction.
     */
    @VisibleForTesting
    static final int CONTACT_PHOTO_SIZE = 720;

    /** The extras a new contact's form takes phone numbers in, first to last. */
    private static final String[] PHONE_EXTRAS = {
            ContactsContract.Intents.Insert.PHONE,
            ContactsContract.Intents.Insert.SECONDARY_PHONE,
            ContactsContract.Intents.Insert.TERTIARY_PHONE,
    };

    /** The extras a new contact's form takes email addresses in, first to last. */
    private static final String[] EMAIL_EXTRAS = {
            ContactsContract.Intents.Insert.EMAIL,
            ContactsContract.Intents.Insert.SECONDARY_EMAIL,
            ContactsContract.Intents.Insert.TERTIARY_EMAIL,
    };

    private TextIntents() {}

    /**
     * Opens the contacts app on a new contact made from a business card, for the user to check
     * and save.
     *
     * <ul>
     *   <li>Up to three phone numbers and three email addresses, and the first postal address.</li>
     *   <li>The name: the line in the largest letters that is a name's shape, two to four words of
     *   letters, and none of the entities.</li>
     *   <li>Everything else on the card, such as the title and the company, in the notes, a line
     *   each, since cards lay those out every way.</li>
     *   <li>The card's picture as the contact's photo, when one is given.</li>
     * </ul>
     *
     * @param card the card's text, as {@link TextRecognizer} read it
     * @param entities what {@link TextEntities#extract} found in {@code card.getText()}
     * @param picture the card, upright, or null for no photo
     */
    @NonNull
    public static Intent newContact(@NonNull RecognizedText card,
            @NonNull List<TextEntity> entities, @Nullable Bitmap picture) {
        Intent intent = new Intent(ContactsContract.Intents.Insert.ACTION)
                .setType(ContactsContract.RawContacts.CONTENT_TYPE);
        int phones = 0;
        int emails = 0;
        boolean address = false;
        for (TextEntity entity : entities) {
            switch (entity.getType()) {
                case TextEntity.TYPE_PHONE:
                    if (phones < PHONE_EXTRAS.length) {
                        intent.putExtra(PHONE_EXTRAS[phones++], entity.getText());
                    }
                    break;
                case TextEntity.TYPE_EMAIL:
                    if (emails < EMAIL_EXTRAS.length) {
                        intent.putExtra(EMAIL_EXTRAS[emails++], entity.getText());
                    }
                    break;
                case TextEntity.TYPE_ADDRESS:
                    if (!address) {
                        intent.putExtra(ContactsContract.Intents.Insert.POSTAL, entity.getText());
                        address = true;
                    }
                    break;
                default:
                    break;
            }
        }
        RecognizedText.Line name = nameLine(card, entities);
        if (name != null) {
            intent.putExtra(ContactsContract.Intents.Insert.NAME, name.getText());
        }
        StringBuilder notes = new StringBuilder();
        for (RecognizedText.Block block : card.getBlocks()) {
            for (RecognizedText.Line line : block.getLines()) {
                if (line != name && !isAllEntities(line.getText(), entities)) {
                    if (notes.length() > 0) {
                        notes.append('\n');
                    }
                    notes.append(line.getText());
                }
            }
        }
        if (notes.length() > 0) {
            intent.putExtra(ContactsContract.Intents.Insert.NOTES, notes.toString());
        }
        if (picture != null) {
            ArrayList<ContentValues> data = new ArrayList<>();
            ContentValues photo = new ContentValues();
            photo.put(ContactsContract.Data.MIMETYPE,
                    ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE);
            photo.put(ContactsContract.CommonDataKinds.Photo.PHOTO, jpeg(picture));
            data.add(photo);
            intent.putParcelableArrayListExtra(ContactsContract.Intents.Insert.DATA, data);
        }
        return intent;
    }

    /**
     * What an entity opens: a call for a phone number, a new email for an address, the page for
     * a web address, a map for a postal address, and a new calendar event for a date and time.
     */
    @NonNull
    public static Intent forEntity(@NonNull TextEntity entity) {
        switch (entity.getType()) {
            case TextEntity.TYPE_PHONE:
                return new Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", entity.getText(), null));
            case TextEntity.TYPE_EMAIL:
                return new Intent(Intent.ACTION_SENDTO,
                        Uri.fromParts("mailto", entity.getText(), null));
            case TextEntity.TYPE_URL:
                return new Intent(Intent.ACTION_VIEW, webAddress(entity.getText()));
            case TextEntity.TYPE_ADDRESS:
                return new Intent(Intent.ACTION_VIEW, new Uri.Builder().scheme("geo")
                        .encodedOpaquePart("0,0?q=" + Uri.encode(entity.getText())).build());
            case TextEntity.TYPE_DATE_TIME:
            default:
                return newEvent(entity, null);
        }
    }

    /**
     * Opens the calendar on a new event at a date and time, for the user to check and save.
     *
     * @param title the event's title, such as the line the date was on, or null to leave it
     *     for the user
     */
    @NonNull
    public static Intent newEvent(@NonNull TextEntity dateTime, @Nullable String title) {
        Intent intent = new Intent(Intent.ACTION_INSERT)
                .setData(CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, dateTime.getTimeMillis());
        if (title != null) {
            intent.putExtra(CalendarContract.Events.TITLE, title);
        }
        return intent;
    }

    /** Shares text, such as a letter's, with whichever app the user picks: a note, a message. */
    @NonNull
    public static Intent share(@NonNull String text) {
        return Intent.createChooser(new Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, text), null);
    }

    /**
     * The line most likely to be the card's name: of the lines shaped like a name, the one in
     * the largest letters, which is how cards set the name apart.
     */
    @VisibleForTesting
    @Nullable
    static RecognizedText.Line nameLine(@NonNull RecognizedText card,
            @NonNull List<TextEntity> entities) {
        RecognizedText.Line best = null;
        float bestHeight = 0;
        for (RecognizedText.Block block : card.getBlocks()) {
            for (RecognizedText.Line line : block.getLines()) {
                if (!isNameShaped(line.getText()) || overlapsEntity(line.getText(), entities)) {
                    continue;
                }
                float height = lineHeight(line.getCornerPoints());
                if (height > bestHeight) {
                    best = line;
                    bestHeight = height;
                }
            }
        }
        return best;
    }

    /** Whether text is two to four words of letters, as a name is. */
    @VisibleForTesting
    static boolean isNameShaped(@NonNull String text) {
        String[] words = text.trim().split("\\s+");
        if (words.length < 2 || words.length > 4) {
            return false;
        }
        for (String word : words) {
            boolean letter = false;
            for (int i = 0; i < word.length(); i++) {
                char c = word.charAt(i);
                if (Character.isLetter(c)) {
                    letter = true;
                } else if (c != '.' && c != '-' && c != '\'' && c != ',') {
                    return false;
                }
            }
            if (!letter) {
                return false;
            }
        }
        return true;
    }

    /** Whether a line holds any of the entities. */
    private static boolean overlapsEntity(@NonNull String line, @NonNull List<TextEntity> entities) {
        for (TextEntity entity : entities) {
            if (line.contains(entity.getText()) || entity.getText().contains(line)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a line is nothing but entities and the labels and punctuation between them, such
     * as "Tel: +1 650 555 0100", which the contact already has in its own fields.
     */
    private static boolean isAllEntities(@NonNull String line, @NonNull List<TextEntity> entities) {
        String rest = line;
        boolean any = false;
        for (TextEntity entity : entities) {
            if (rest.contains(entity.getText())) {
                rest = rest.replace(entity.getText(), " ");
                any = true;
            }
        }
        if (!any) {
            return false;
        }
        // What's left is a label at most: a word or two such as "Tel", "Email" or "Mobile".
        String left = rest.replaceAll("[^\\p{L}]+", " ").trim();
        return left.isEmpty() || left.split(" ").length <= 2;
    }

    /** A line's height: how far its top-left corner is from its bottom-left. */
    private static float lineHeight(@NonNull float[] corners) {
        // Top-left, top-right, bottom-right, bottom-left, x then y.
        return (float) Math.hypot(corners[6] - corners[0], corners[7] - corners[1]);
    }

    /** A web address with a scheme, which one written as "example.com" lacks. */
    @NonNull
    private static Uri webAddress(@NonNull String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return Uri.parse(text);
        }
        return Uri.parse("https://" + text);
    }

    /** The card as a small JPEG, for the contact's photo. */
    @NonNull
    private static byte[] jpeg(@NonNull Bitmap picture) {
        Bitmap small = picture;
        int longest = Math.max(picture.getWidth(), picture.getHeight());
        if (longest > CONTACT_PHOTO_SIZE) {
            float scale = (float) CONTACT_PHOTO_SIZE / longest;
            small = Bitmap.createScaledBitmap(picture, Math.round(picture.getWidth() * scale),
                    Math.round(picture.getHeight() * scale), true);
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        small.compress(Bitmap.CompressFormat.JPEG, 85, bytes);
        if (small != picture) {
            small.recycle();
        }
        return bytes.toByteArray();
    }
}
