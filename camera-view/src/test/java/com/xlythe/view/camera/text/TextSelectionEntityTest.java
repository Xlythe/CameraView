package com.xlythe.view.camera.text;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.PendingIntent;
import android.app.RemoteAction;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.view.animation.AnimationUtils;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.ui.ActionButtons;
import com.xlythe.view.camera.ui.Motion;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * An entity in the text, as the system's classifier finds it, is selected whole by a tap or a
 * held finger, with the system's actions on it drawn beside it, which the app can add to or take
 * away, and which do what the system says when pressed.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class TextSelectionEntityTest {
    /** Long enough for the actions to be out. */
    private static final long OUT = Math.round(Motion.ARRIVAL * Motion.MORPH_MILLIS)
            + Motion.MORPH_MILLIS + 6 * ActionButtons.STAGGER_MILLIS;
    /** What the system's call action opens. */
    private static final Intent DIAL = new Intent(Intent.ACTION_DIAL, Uri.parse("tel:6505550100"));

    private Activity activity;
    private TextSelectionView view;

    @Before
    public void setUp() {
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        view = new TextSelectionView(activity);
        activity.setContentView(view, new ViewGroup.LayoutParams(400, 400));
        view.layout(0, 0, 400, 400);
        view.setText(card());
        // The system's classifier, as it would answer for the card: the number, with a call.
        view.onEntitiesFound(Collections.singletonList(phone(true)));
    }

    @Test
    public void aTapOnAnEntitySelectsAllOfItWithTheSystemsActions() {
        tap(150, 110);

        assertEquals("650 555 0100", view.getSelectedText());
        assertEquals(1, view.getActions().size());
        MenuItem call = view.getActions().get(0).item;
        assertEquals(android.R.id.textAssist, call.getItemId());
        assertEquals("Call", call.getTitle().toString());
        assertEquals(TextEntity.TYPE_PHONE, view.getEntities().get(0).getType());
        assertEquals("650 555 0100", view.getEntities().get(0).getText());
    }

    @Test
    public void holdingAWordOfAnEntitySelectsAllOfIt() {
        long down = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(event(down, MotionEvent.ACTION_DOWN, 230, 110));
        ShadowLooper.idleMainLooper(ViewConfiguration.getLongPressTimeout() + 50,
                TimeUnit.MILLISECONDS);
        view.dispatchTouchEvent(event(down, MotionEvent.ACTION_UP, 230, 110));

        assertEquals("650 555 0100", view.getSelectedText());
        assertEquals(1, view.getActions().size());
    }

    @Test
    public void aTapAwayFromEveryEntityStillClearsTheSelection() {
        view.selectWordAt(25, 10);

        tap(25, 50);

        assertEquals("", view.getSelectedText());
    }

    @Test
    public void theActionsGrowOutBesideTheEntityOnceItsHighlightLands() {
        tap(150, 110);
        float[] centres = new float[2];
        float[] growth = new float[1];

        view.actionsAt(AnimationUtils.currentAnimationTimeMillis(), centres, growth);
        assertEquals("none before it lands", 0f, growth[0], 0f);

        idle(OUT);
        view.actionsAt(AnimationUtils.currentAnimationTimeMillis(), centres, growth);

        assertEquals(1f, growth[0], 0.001f);
        // Beside the number, which runs from 100 to 300 across and 100 to 120 down: about its
        // middle, 16 dp off it and half a 40 dp button more, above it where there's room.
        float density = activity.getResources().getDisplayMetrics().density;
        assertEquals(200f, centres[0], 1f);
        float off = 36 * density;
        assertTrue("beside it at " + centres[1], Math.abs(centres[1] - (100 - off)) < 1f
                || Math.abs(centres[1] - (120 + off)) < 1f);
    }

    /**
     * Text moved with a zoomed picture, as a MediaView moves it under a translation, keeps its
     * entities: a tap where the number is drawn now selects all of it, and its actions come out
     * beside it there.
     */
    @Test
    public void anEntityInMovedTextIsSelectedWhereItIsDrawnNow() {
        Matrix moved = new Matrix();
        moved.setTranslate(20, 150);
        view.setTextMatrix(moved);

        tap(150 + 20, 110 + 150);
        idle(OUT);

        assertEquals("650 555 0100", view.getSelectedText());
        assertEquals(1, view.getActions().size());
        assertBesideTheNumber(20, 150);
    }

    /** Actions already out move with the text when the picture under it moves. */
    @Test
    public void theActionsMoveWithTheText() {
        tap(150, 110);
        idle(OUT);
        assertBesideTheNumber(0, 0);

        Matrix moved = new Matrix();
        moved.setTranslate(20, 150);
        view.setTextMatrix(moved);
        idle(OUT);

        assertEquals("650 555 0100", view.getSelectedText());
        assertBesideTheNumber(20, 150);
    }

    @Test
    public void theAppAddsItsOwnBesideTheSystemsOrTakesThemAway() {
        List<TextEntity> askedFor = new ArrayList<>();
        view.setEntityActionCallback((entity, menu) -> {
            askedFor.add(entity);
            menu.removeItem(android.R.id.textAssist);
            menu.add(Menu.NONE, 9, 0, "dial").setIcon(new ColorDrawable(Color.BLACK))
                    .setIntent(TextIntents.forEntity(entity));
        });

        tap(150, 110);

        assertEquals(1, askedFor.size());
        assertEquals("650 555 0100", askedFor.get(0).getText());
        assertEquals(1, view.getActions().size());
        assertEquals(9, view.getActions().get(0).item.getItemId());
    }

    @Test
    public void aPressIsTheAppsFirstWithItsEntity() {
        List<MenuItem> pressed = new ArrayList<>();
        view.setEntityActionCallback(new TextSelectionView.EntityActionCallback() {
            @Override
            public void onCreateEntityActions(@NonNull TextEntity entity, @NonNull Menu menu) {}

            @Override
            public boolean onEntityActionClicked(@NonNull TextEntity entity,
                    @NonNull MenuItem item) {
                pressed.add(item);
                return true;
            }
        });
        tap(150, 110);
        idle(OUT);

        pressAction(0);

        assertEquals(1, pressed.size());
        assertEquals("Call", pressed.get(0).getTitle().toString());
        assertEquals("the number stays selected", "650 555 0100", view.getSelectedText());
    }

    @Test
    public void aSystemActionTheAppLeavesDoesWhatTheSystemSays() {
        tap(150, 110);
        idle(OUT);

        pressAction(0);

        Intent started = Shadows.shadowOf(activity.getApplication()).getNextStartedActivity();
        assertNotNull(started);
        assertEquals(DIAL.getData(), started.getData());
    }

    @Test
    public void anEntityTheSystemHasNoActionsForOffersOnlyTheApps() {
        view.onEntitiesFound(Collections.singletonList(phone(false)));
        view.setEntityActionCallback((entity, menu) -> menu.add(Menu.NONE, 9, 0, "dial")
                .setIcon(new ColorDrawable(Color.BLACK)).setIntent(TextIntents.forEntity(entity)));

        tap(150, 110);
        idle(OUT);
        pressAction(0);

        Intent started = Shadows.shadowOf(activity.getApplication()).getNextStartedActivity();
        assertNotNull(started);
        assertEquals(Intent.ACTION_DIAL, started.getAction());
    }

    @Test
    public void selectingSomethingElsePutsTheActionsBack() {
        tap(150, 110);
        idle(OUT);

        view.selectWordAt(25, 110);

        assertEquals("Call", view.getSelectedText());
        assertTrue(view.getActions().isEmpty());
    }

    @Test
    public void entitiesFoundWithNothingSelectedBringOutNoToolbar() {
        view.setText(card());
        // The classifier's answer, as it arrives for new text, with nothing selected.
        org.robolectric.shadows.ShadowLooper.idleMainLooper();
        view.onEntitiesFound(Collections.singletonList(phone(true)));

        assertEquals("", view.getSelectedText());
        assertTrue(view.getActions().isEmpty());
        assertTrue("no toolbar for nothing", !view.isToolbarShowing());
    }

    @Test
    public void newTextPutsTheActionsAwayAndForgetsTheEntities() {
        tap(150, 110);

        view.setText(card());

        assertTrue(view.getActions().isEmpty());
        assertTrue(view.getEntities().isEmpty());
    }

    @Test
    public void aScreenReaderFindsAndPressesEachAction() {
        tap(150, 110);
        idle(OUT);
        AccessibilityNodeProvider provider = view.getAccessibilityNodeProvider();
        int id = (1 << 16);

        AccessibilityNodeInfo node = provider.createAccessibilityNodeInfo(id);

        assertNotNull(node);
        assertEquals("the system's description", "Call 650 555 0100",
                node.getContentDescription().toString());
        assertTrue(provider.performAction(id, AccessibilityNodeInfo.ACTION_CLICK, null));
        assertNotNull(Shadows.shadowOf(activity.getApplication()).getNextStartedActivity());
    }

    /** A card: a name above "Call 650 555 0100". */
    private static RecognizedText card() {
        RecognizedText.Line name = TextSelectionTest.line("Ada Example", 0, 0,
                TextSelectionTest.word("Ada", 0, 0, 60, 30, 0, 3),
                TextSelectionTest.word("Example", 70, 0, 200, 30, 4, 11));
        RecognizedText.Line number = TextSelectionTest.line("Call 650 555 0100", 0, 100,
                TextSelectionTest.word("Call", 0, 100, 80, 120, 0, 4),
                TextSelectionTest.word("650", 100, 100, 160, 120, 5, 8),
                TextSelectionTest.word("555", 170, 100, 230, 120, 9, 12),
                TextSelectionTest.word("0100", 240, 100, 300, 120, 13, 17));
        return new RecognizedText(Arrays.asList(
                new RecognizedText.Block("Ada Example", TextSelectionTest.box(0, 0, 200, 30), 0.9f,
                        "en", Collections.singletonList(name)),
                new RecognizedText.Block("Call 650 555 0100",
                        TextSelectionTest.box(0, 100, 300, 120), 0.9f, "en",
                        Collections.singletonList(number))));
    }

    /** The number on the card, as the system finds it, with a call where it offers one. */
    private SystemTextActions.Link phone(boolean withCall) {
        // "Ada Example\nCall 650 555 0100": the number is characters 17 to 29.
        List<RemoteAction> actions = new ArrayList<>();
        List<Drawable> icons = new ArrayList<>();
        if (withCall) {
            Icon icon = Icon.createWithBitmap(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888));
            PendingIntent intent = PendingIntent.getActivity(activity, 0, DIAL,
                    PendingIntent.FLAG_IMMUTABLE);
            actions.add(new RemoteAction(icon, "Call", "Call 650 555 0100", intent));
            icons.add(new ColorDrawable(Color.GREEN));
        }
        return new SystemTextActions.Link(TextEntity.TYPE_PHONE, 17, 29, actions, icons);
    }

    /** Taps an action's button where it is once out. */
    private void pressAction(int index) {
        float[] centres = new float[(index + 1) * 2];
        view.actionsAt(AnimationUtils.currentAnimationTimeMillis(), centres,
                new float[index + 1]);
        tap(centres[index * 2], centres[index * 2 + 1]);
    }

    /**
     * That the action is out beside the number, which runs from 100 to 300 across and 100 to 120
     * down before it is moved by this much: about its middle, above or below it.
     */
    private void assertBesideTheNumber(float dx, float dy) {
        float[] centres = new float[2];
        float[] growth = new float[1];
        view.actionsAt(AnimationUtils.currentAnimationTimeMillis(), centres, growth);
        assertEquals(1f, growth[0], 0.001f);
        float density = activity.getResources().getDisplayMetrics().density;
        assertEquals(200f + dx, centres[0], 1f);
        float off = 36 * density;
        assertTrue("beside it at " + centres[1], Math.abs(centres[1] - (100 + dy - off)) < 1f
                || Math.abs(centres[1] - (120 + dy + off)) < 1f);
    }

    private void tap(float x, float y) {
        long down = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(event(down, MotionEvent.ACTION_DOWN, x, y));
        view.dispatchTouchEvent(event(down, MotionEvent.ACTION_UP, x, y));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private static void idle(long millis) {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis));
    }

    private static MotionEvent event(long downTime, int action, float x, float y) {
        return MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0);
    }
}
