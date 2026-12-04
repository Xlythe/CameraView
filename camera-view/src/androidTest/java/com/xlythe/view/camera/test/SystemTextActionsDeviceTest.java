package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.RemoteAction;
import android.content.Context;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.xlythe.view.camera.text.SystemTextActions;
import com.xlythe.view.camera.text.TextEntities;
import com.xlythe.view.camera.text.TextEntity;

import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The system's own text classifier on a device, with no camera and nothing downloaded: a business
 * card's text yields its phone number and email address, each with the system's actions, and
 * {@link TextEntities} finds them through it where the app has no ML Kit entity extraction. What
 * was found is logged.
 */
@RunWith(AndroidJUnit4.class)
public final class SystemTextActionsDeviceTest {
    private static final String TAG = "SystemTextActions";

    /**
     * A business card, as text recognition reads it. Its number is in Ofcom's drama range, of a
     * real number's shape but ringing no one.
     */
    private static final String CARD = "Ada Example\nCamera Engineer\nExample Optics\n"
            + "+44 20 7946 0958\nada@example.com";

    /**
     * The same card with a number in the US's fictional 555-01XX range, which the classifier's
     * number check may turn down.
     */
    private static final String FICTIONAL = "Ada Example\n+1 650 555 0100\nada@example.com";

    @Test
    public void aCardsNumberAndAddressComeWithTheSystemsActions() {
        Assume.assumeTrue("the system finds entities from API 28", Build.VERSION.SDK_INT >= 28);
        Context context = ApplicationProvider.getApplicationContext();
        long start = android.os.SystemClock.uptimeMillis();

        List<SystemTextActions.Link> links = SystemTextActions.find(context, CARD, true);

        Log.i(TAG, "found " + links.size() + " in "
                + (android.os.SystemClock.uptimeMillis() - start) + " ms");
        boolean phone = false;
        boolean email = false;
        for (SystemTextActions.Link link : links) {
            List<String> titles = new ArrayList<>();
            for (RemoteAction action : link.actions) {
                titles.add(String.valueOf(action.getTitle()));
            }
            Log.i(TAG, "type " + link.type + " \"" + CARD.substring(link.start, link.end)
                    + "\" actions " + titles);
            phone |= link.type == TextEntity.TYPE_PHONE && !link.actions.isEmpty();
            email |= link.type == TextEntity.TYPE_EMAIL && !link.actions.isEmpty();
        }
        assertTrue("no phone number with an action among " + links.size(), phone);
        assertTrue("no email address with an action among " + links.size(), email);

        // Logged for the record: whether a 555-01XX number counts.
        for (SystemTextActions.Link link : SystemTextActions.find(context, FICTIONAL, false)) {
            Log.i(TAG, "fictional card: type " + link.type + " " + FICTIONAL.substring(link.start,
                    link.end));
        }
    }

    @Test
    public void textEntitiesFindsThemThroughTheSystemWithoutMlKit() throws Exception {
        Assume.assumeTrue("the system finds entities from API 28", Build.VERSION.SDK_INT >= 28);
        Assume.assumeTrue("this app has ML Kit's entity extraction, which would answer first",
                !TextEntities.isAvailable());
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<List<TextEntity>> found = new AtomicReference<>();
        TextEntities.extract(ApplicationProvider.getApplicationContext(), CARD,
                new TextEntities.Callback() {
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
        assertTrue(done.await(30, TimeUnit.SECONDS));
        List<TextEntity> entities = found.get();
        Log.i(TAG, "TextEntities found " + entities);
        assertTrue(entities != null && entities.size() >= 2);
        assertEquals("+44 20 7946 0958", textOf(entities, TextEntity.TYPE_PHONE));
        assertEquals("ada@example.com", textOf(entities, TextEntity.TYPE_EMAIL));
    }

    private static String textOf(@NonNull List<TextEntity> entities, int type) {
        for (TextEntity entity : entities) {
            if (entity.getType() == type) {
                return entity.getText();
            }
        }
        return null;
    }
}
