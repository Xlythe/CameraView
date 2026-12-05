package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.xlythe.view.camera.text.RecognizedText;
import com.xlythe.view.camera.text.TextEntities;
import com.xlythe.view.camera.text.TextEntity;
import com.xlythe.view.camera.text.TextIntents;
import com.xlythe.view.camera.text.TextRecognizer;

import org.junit.After;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ML Kit's entity extraction and the intents made from what it finds, on a device: a business card
 * printed on a bitmap is read by the bundled Latin model, its entities are found by the real
 * extraction model, and the contacts app opens on a new contact filled in from it.
 *
 * <p>The extraction model downloads on first use, so each test skips where it can't be fetched.
 * The intents are opened where the device has an app for them.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class TextEntitiesDeviceTest {
    /** How long ML Kit is given to read the card, its first run included. */
    private static final long RECOGNITION_SECONDS = 30;
    /** How long the extraction model is given to download and answer. */
    private static final long EXTRACTION_SECONDS = 120;
    /** What this test logs under. */
    private static final String TAG = "TextEntitiesTest";
    /** How long another app is given to show what it was opened on. */
    private static final long APP_SECONDS = 15;
    /** How long the screen has to stay still for the home screen to count as having come up. */
    private static final long SETTLED_MILLIS = 500;

    /** The card's name, printed largest. */
    private static final String NAME = "Robin Castellane";
    /** The card's phone number, as printed. */
    private static final String PHONE = "(650) 555-0142";
    /** The card's email address. */
    private static final String EMAIL = "robin@example.com";
    /** The card's web address. */
    private static final String URL = "www.example.com";
    /** The card's postal address. */
    private static final String ADDRESS = "1600 Harbor Road, Portland, OR 97209";

    @After
    public void leaveOtherApps() {
        UiAutomation automation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
        automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME);
        // Both are only asked for here. Left to land on their own, the home screen can come up
        // just after the next test has started its activity, which then never starts, and the
        // run hangs there.
        try {
            automation.waitForIdle(SETTLED_MILLIS, TimeUnit.SECONDS.toMillis(APP_SECONDS));
        } catch (TimeoutException busy) {
            Log.w(TAG, "The screen did not settle after going home", busy);
        }
    }

    /** The card's number, email address, web address and postal address are each found. */
    @Test
    public void aCardsEntitiesAreFound() throws Exception {
        RecognizedText card = recognize(card());

        List<TextEntity> entities = extract(card.getText(), Locale.US);

        assertEquals(PHONE, only(entities, TextEntity.TYPE_PHONE).getText());
        assertEquals(EMAIL, only(entities, TextEntity.TYPE_EMAIL).getText());
        assertEquals(URL, only(entities, TextEntity.TYPE_URL).getText());
        assertTrue(only(entities, TextEntity.TYPE_ADDRESS).getText().startsWith("1600 Harbor"));
        assertEquals(NAME, TextIntents.newContact(card, entities, null)
                .getStringExtra(android.provider.ContactsContract.Intents.Insert.NAME));
    }

    /** A date and time is found at the moment it names, and becomes an event at it. */
    @Test
    public void aDateBecomesAnEventAtItsTime() throws Exception {
        List<TextEntity> entities = extract("Open studio on Saturday, June 6, 2026 at 4 pm",
                Locale.US);

        // ML Kit reads the weekday on its own as well; the date is the one with the day in it.
        TextEntity date = null;
        for (TextEntity entity : entities) {
            if (entity.getType() == TextEntity.TYPE_DATE_TIME
                    && entity.getText().contains("June 6")) {
                date = entity;
            }
        }
        assertNotNull("the date in " + entities, date);
        Calendar expected = Calendar.getInstance();
        expected.clear();
        expected.set(2026, Calendar.JUNE, 6, 16, 0);
        assertEquals(expected.getTimeInMillis(), date.getTimeMillis());
        Intent event = TextIntents.newEvent(date, "Open studio");
        assertEquals(expected.getTimeInMillis(), event.getLongExtra(
                android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, 0));
    }

    /**
     * The contacts app opens on the card: a new contact with its name and number filled in, and
     * a photo small enough for the intent to be delivered at all.
     */
    @Test
    public void theContactsAppOpensOnTheCard() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        Bitmap picture = card();
        RecognizedText card = recognize(picture);
        List<TextEntity> entities = extract(card.getText(), Locale.US);
        Intent contact = TextIntents.newContact(card, entities, picture)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

        open(context, contact, "no contacts app");

        // Contacts apps split the name into first and last.
        assertNotNull("the contacts app should show the name", awaitText("Castellane"));
        assertNotNull("the contacts app should show the number", awaitText("555-0142"));
    }

    /** A number opens the dialer on it. */
    @Test
    public void aNumberDials() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        List<TextEntity> entities = extract("Call " + PHONE + " to book", Locale.US);
        Intent dial = TextIntents.forEntity(only(entities, TextEntity.TYPE_PHONE))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

        open(context, dial, "no dialer");

        assertNotNull("the dialer should show the number", awaitText("555"));
    }

    /**
     * Opens an intent, skipping the test where nothing handles it. Not asked of the package
     * manager first, which from API 30 sees only the apps this one declares it looks for.
     */
    private static void open(@NonNull Context context, @NonNull Intent intent,
            @NonNull String missing) {
        try {
            context.startActivity(intent);
        } catch (ActivityNotFoundException none) {
            Assume.assumeTrue(missing, false);
        }
    }

    /** The one entity of a type, failing on none or several. */
    @NonNull
    private static TextEntity only(@NonNull List<TextEntity> entities, @TextEntity.Type int type) {
        TextEntity found = null;
        for (TextEntity entity : entities) {
            if (entity.getType() == type) {
                assertTrue("one of type " + type + " in " + entities, found == null);
                found = entity;
            }
        }
        assertNotNull("type " + type + " in " + entities, found);
        return found;
    }

    /** Finds the entities in text, skipping the test where the model can't be fetched. */
    @NonNull
    private static List<TextEntity> extract(@NonNull String text, @NonNull Locale locale)
            throws InterruptedException {
        assertTrue(TextEntities.isAvailable());
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<List<TextEntity>> found = new AtomicReference<>();
        TextEntities.extract(text, locale, new TextEntities.Callback() {
            @Override
            public void onEntitiesFound(@NonNull List<TextEntity> entities) {
                found.set(entities);
                done.countDown();
            }

            @Override
            public void onFailure() {
                done.countDown();
            }
        });
        assertTrue("ML Kit should answer", done.await(EXTRACTION_SECONDS, TimeUnit.SECONDS));
        Assume.assumeTrue("the extraction model could not be fetched", found.get() != null);
        return found.get();
    }

    @NonNull
    private static RecognizedText recognize(@NonNull Bitmap picture) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<RecognizedText> result = new AtomicReference<>();
        TextRecognizer.recognize(picture, TextRecognizer.SCRIPT_LATIN,
                new TextRecognizer.Callback() {
                    @Override
                    public void onTextRecognized(@NonNull RecognizedText text) {
                        result.set(text);
                        done.countDown();
                    }

                    @Override
                    public void onFailure() {
                        done.countDown();
                    }
                });
        assertTrue("ML Kit should answer", done.await(RECOGNITION_SECONDS, TimeUnit.SECONDS));
        assertNotNull("ML Kit should read the card", result.get());
        return result.get();
    }

    /** A business card: the name largest, then a title and company, then the entities. */
    @NonNull
    private static Bitmap card() {
        Bitmap card = Bitmap.createBitmap(1400, 840, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(card);
        canvas.drawColor(Color.WHITE);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.rgb(25, 30, 40));
        paint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        paint.setTextSize(100);
        canvas.drawText(NAME, 80, 160, paint);
        paint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));
        paint.setTextSize(56);
        canvas.drawText("Lighting Designer", 80, 280, paint);
        canvas.drawText("Northlight Studio", 80, 360, paint);
        paint.setTextSize(52);
        canvas.drawText("Tel: " + PHONE, 80, 510, paint);
        canvas.drawText(EMAIL, 80, 590, paint);
        canvas.drawText(URL, 80, 670, paint);
        canvas.drawText(ADDRESS, 80, 750, paint);
        return card;
    }

    /** Waits for a node in any window whose text holds the given text. */
    @Nullable
    private static AccessibilityNodeInfo awaitText(@NonNull String text) {
        UiAutomation automation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        AccessibilityServiceInfo info = automation.getServiceInfo();
        info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
        automation.setServiceInfo(info);
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(APP_SECONDS);
        while (SystemClock.uptimeMillis() < deadline) {
            List<AccessibilityNodeInfo> roots = new ArrayList<>();
            for (AccessibilityWindowInfo window : automation.getWindows()) {
                roots.add(window.getRoot());
            }
            for (AccessibilityNodeInfo root : roots) {
                AccessibilityNodeInfo found = find(root, text);
                if (found != null) {
                    return found;
                }
            }
            SystemClock.sleep(250);
        }
        return null;
    }

    /** The node under root whose text holds the given text. */
    @Nullable
    private static AccessibilityNodeInfo find(@Nullable AccessibilityNodeInfo root,
            @NonNull String text) {
        if (root == null) {
            return null;
        }
        if (root.getText() != null && root.getText().toString().contains(text)) {
            return root;
        }
        for (int i = 0; i < root.getChildCount(); i++) {
            AccessibilityNodeInfo found = find(root.getChild(i), text);
            if (found != null) {
                return found;
            }
        }
        return null;
    }
}
