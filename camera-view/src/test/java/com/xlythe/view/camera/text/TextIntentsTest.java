package com.xlythe.view.camera.text;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.provider.CalendarContract;
import android.provider.ContactsContract;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The intents made from what was found in recognised text: a business card as a new contact, and
 * each kind of entity as what it opens.
 *
 * <p>The card is laid out as a real one is: the name largest, then a title and a company, then
 * the numbers and addresses, some behind a label.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
// The contact's photo is a real JPEG, which legacy graphics would only pretend to write.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TextIntentsTest {
    private static final String NAME = "Jane Q. Doe";
    private static final String PHONE = "+1 650 555 0100";
    private static final String MOBILE = "+1 650 555 0199";
    private static final String EMAIL = "jane@acme.example";
    private static final String ADDRESS = "1600 Amphitheatre Pkwy, Mountain View, CA 94043";

    @Test
    public void aBusinessCardBecomesANewContact() {
        RecognizedText card = card();
        List<TextEntity> entities = entitiesOf(card);

        Intent intent = TextIntents.newContact(card, entities, null);

        assertEquals(ContactsContract.Intents.Insert.ACTION, intent.getAction());
        assertEquals(ContactsContract.RawContacts.CONTENT_TYPE, intent.getType());
        assertEquals("the line in the largest letters",
                NAME, intent.getStringExtra(ContactsContract.Intents.Insert.NAME));
        assertEquals(PHONE, intent.getStringExtra(ContactsContract.Intents.Insert.PHONE));
        assertEquals(MOBILE,
                intent.getStringExtra(ContactsContract.Intents.Insert.SECONDARY_PHONE));
        assertEquals(EMAIL, intent.getStringExtra(ContactsContract.Intents.Insert.EMAIL));
        assertEquals(ADDRESS, intent.getStringExtra(ContactsContract.Intents.Insert.POSTAL));
        assertEquals("the title and company, and none of what has a field of its own",
                "Senior Engineer\nAcme Robotics Inc",
                intent.getStringExtra(ContactsContract.Intents.Insert.NOTES));
        assertFalse("no picture, no photo",
                intent.hasExtra(ContactsContract.Intents.Insert.DATA));
    }

    @Test
    public void theCardsPictureIsTheContactsPhotoSmallEnoughToSend() {
        Bitmap picture = Bitmap.createBitmap(2000, 1200, Bitmap.Config.ARGB_8888);

        Intent intent = TextIntents.newContact(card(), entitiesOf(card()), picture);

        ArrayList<ContentValues> data =
                intent.getParcelableArrayListExtra(ContactsContract.Intents.Insert.DATA);
        assertNotNull(data);
        assertEquals(1, data.size());
        assertEquals(ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE,
                data.get(0).getAsString(ContactsContract.Data.MIMETYPE));
        byte[] jpeg = data.get(0).getAsByteArray(ContactsContract.CommonDataKinds.Photo.PHOTO);
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, bounds);
        assertEquals(TextIntents.CONTACT_PHOTO_SIZE, bounds.outWidth);
        assertEquals(432, bounds.outHeight);
        assertFalse("the app's picture is left alone", picture.isRecycled());
    }

    @Test
    public void aContactTakesThreeNumbersAndThreeAddressesAtMost() {
        List<TextEntity> entities = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            entities.add(new TextEntity(TextEntity.TYPE_PHONE, "555 010" + i, 0, 0, 0));
            entities.add(new TextEntity(TextEntity.TYPE_EMAIL, i + "@example.com", 0, 0, 0));
        }

        Intent intent = TextIntents.newContact(
                new RecognizedText(Collections.emptyList()), entities, null);

        assertEquals("555 0100", intent.getStringExtra(ContactsContract.Intents.Insert.PHONE));
        assertEquals("555 0102",
                intent.getStringExtra(ContactsContract.Intents.Insert.TERTIARY_PHONE));
        assertEquals("2@example.com",
                intent.getStringExtra(ContactsContract.Intents.Insert.TERTIARY_EMAIL));
        assertNull("nothing to take a name from",
                intent.getStringExtra(ContactsContract.Intents.Insert.NAME));
    }

    @Test
    public void aNameIsTwoToFourWordsOfLetters() {
        assertTrue(TextIntents.isNameShaped("Jane Doe"));
        assertTrue(TextIntents.isNameShaped("Jane Q. Doe"));
        assertTrue(TextIntents.isNameShaped("Mary-Jane O'Neil"));
        assertTrue(TextIntents.isNameShaped("José García López"));
        assertFalse("one word", TextIntents.isNameShaped("Jane"));
        assertFalse("five words", TextIntents.isNameShaped("A B C D E"));
        assertFalse("digits", TextIntents.isNameShaped("Suite 200"));
        assertFalse("an address", TextIntents.isNameShaped("jane@acme.example"));
    }

    @Test
    public void aPhoneNumberIsACall() {
        Intent intent = TextIntents.forEntity(entity(TextEntity.TYPE_PHONE, PHONE));

        assertEquals(Intent.ACTION_DIAL, intent.getAction());
        assertEquals("tel", intent.getData().getScheme());
        assertEquals(PHONE, intent.getData().getSchemeSpecificPart());
    }

    @Test
    public void anEmailAddressIsANewEmail() {
        Intent intent = TextIntents.forEntity(entity(TextEntity.TYPE_EMAIL, EMAIL));

        assertEquals(Intent.ACTION_SENDTO, intent.getAction());
        assertEquals("mailto", intent.getData().getScheme());
        assertEquals(EMAIL, intent.getData().getSchemeSpecificPart());
    }

    @Test
    public void aWebAddressIsThePageWithASchemeIfItHadNone() {
        assertEquals(Uri.parse("https://example.com/menu"), TextIntents.forEntity(
                entity(TextEntity.TYPE_URL, "example.com/menu")).getData());
        assertEquals(Uri.parse("HTTP://Example.com"), TextIntents.forEntity(
                entity(TextEntity.TYPE_URL, "HTTP://Example.com")).getData());
        assertEquals(Intent.ACTION_VIEW, TextIntents.forEntity(
                entity(TextEntity.TYPE_URL, "example.com")).getAction());
    }

    @Test
    public void aPostalAddressIsAMap() {
        Intent intent = TextIntents.forEntity(entity(TextEntity.TYPE_ADDRESS, ADDRESS));

        assertEquals(Intent.ACTION_VIEW, intent.getAction());
        assertEquals("geo", intent.getData().getScheme());
        assertEquals("0,0?q=" + ADDRESS, intent.getData().getSchemeSpecificPart());
    }

    @Test
    public void aDateIsANewEvent() {
        TextEntity date = new TextEntity(TextEntity.TYPE_DATE_TIME, "May 4 at 3pm", 0, 12,
                1_777_906_800_000L);

        Intent intent = TextIntents.forEntity(date);
        assertEquals(Intent.ACTION_INSERT, intent.getAction());
        assertEquals(CalendarContract.Events.CONTENT_URI, intent.getData());
        assertEquals(1_777_906_800_000L,
                intent.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, 0));
        assertFalse(intent.hasExtra(CalendarContract.Events.TITLE));

        Intent titled = TextIntents.newEvent(date, "Dentist");
        assertEquals("Dentist", titled.getStringExtra(CalendarContract.Events.TITLE));
    }

    @Test
    public void aLetterIsShared() {
        Intent chooser = TextIntents.share("Dear Jane,");

        assertEquals(Intent.ACTION_CHOOSER, chooser.getAction());
        Intent send = chooser.getParcelableExtra(Intent.EXTRA_INTENT);
        assertNotNull(send);
        assertEquals(Intent.ACTION_SEND, send.getAction());
        assertEquals("text/plain", send.getType());
        assertEquals("Dear Jane,", send.getStringExtra(Intent.EXTRA_TEXT));
    }

    @Test
    public void theNameIsTheLargestLineShapedLikeOne() {
        RecognizedText card = card();

        RecognizedText.Line name = TextIntents.nameLine(card, entitiesOf(card));

        assertNotNull(name);
        assertSame(card.getBlocks().get(0).getLines().get(0), name);
    }

    /** A card: the name at 60 pixels high, the title and company at 30, the rest at 24. */
    private static RecognizedText card() {
        return new RecognizedText(Arrays.asList(
                block(line(NAME, 60), line("Senior Engineer", 30), line("Acme Robotics Inc", 30)),
                block(line("Tel: " + PHONE, 24), line("Mobile " + MOBILE, 24),
                        line(EMAIL, 24), line(ADDRESS, 24))));
    }

    /** What entity extraction finds in {@link #card()}'s text. */
    private static List<TextEntity> entitiesOf(RecognizedText card) {
        String text = card.getText();
        List<TextEntity> entities = new ArrayList<>();
        entities.add(found(text, TextEntity.TYPE_PHONE, PHONE));
        entities.add(found(text, TextEntity.TYPE_PHONE, MOBILE));
        entities.add(found(text, TextEntity.TYPE_EMAIL, EMAIL));
        entities.add(found(text, TextEntity.TYPE_ADDRESS, ADDRESS));
        return entities;
    }

    private static TextEntity found(String text, int type, String entity) {
        int start = text.indexOf(entity);
        assertTrue(entity + " is on the card", start >= 0);
        return new TextEntity(type, entity, start, start + entity.length(), 0);
    }

    private static TextEntity entity(int type, String text) {
        return new TextEntity(type, text, 0, text.length(), 0);
    }

    private static int nextTop = 0;

    /** A block of lines, its corners around them. */
    private static RecognizedText.Block block(RecognizedText.Line... lines) {
        StringBuilder text = new StringBuilder();
        for (RecognizedText.Line line : lines) {
            if (text.length() > 0) {
                text.append('\n');
            }
            text.append(line.getText());
        }
        return new RecognizedText.Block(text.toString(), new float[] {0, 0, 600, 0, 600, 300, 0, 300},
                0.9f, "en", Arrays.asList(lines));
    }

    /** A line of a given height, stacked under the one before. */
    private static RecognizedText.Line line(String text, float height) {
        float top = nextTop;
        nextTop += (int) height + 10;
        return new RecognizedText.Line(text,
                new float[] {20, top, 580, top, 580, top + height, 20, top + height}, 0.9f, "en",
                Collections.emptyList());
    }
}
