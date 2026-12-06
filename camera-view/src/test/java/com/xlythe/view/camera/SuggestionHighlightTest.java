package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.robolectric.Shadows.shadowOf;

import android.animation.ValueAnimator;
import android.app.PendingIntent;
import android.app.RemoteAction;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Looper;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.animation.AnimationUtils;

import androidx.annotation.NonNull;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.test.core.app.ApplicationProvider;

import com.xlythe.view.camera.text.RecognizedText;
import com.xlythe.view.camera.text.SystemTextActions;
import com.xlythe.view.camera.text.TextEntity;
import com.xlythe.view.camera.ui.ActionButtons;
import com.xlythe.view.camera.ui.Haptics;
import com.xlythe.view.camera.ui.Motion;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.BiConsumer;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class SuggestionHighlightTest {
    /** The view's size: a phone held upright. */
    private static final int WIDTH = 1080;
    private static final int HEIGHT = 1920;
    /** When the brackets land and the buttons start growing out. */
    private static final long LANDING = Math.round(Motion.ARRIVAL * Motion.MORPH_MILLIS);
    /** Long enough for every button to be out. */
    private static final long OUT =
            LANDING + Motion.MORPH_MILLIS + 6 * ActionButtons.STAGGER_MILLIS;

    /** The actions pressed, with the suggestion each was for. */
    private final List<Suggestion> pressedFor = new ArrayList<>();
    private final List<MenuItem> pressed = new ArrayList<>();
    /** How often the app was asked for actions. */
    private int asked;
    /** Adds the actions the app offers for a suggestion: one per code and document by default. */
    private BiConsumer<Suggestion, Menu> offer = (suggestion, menu) -> {
        if (suggestion.getKind() == Suggestion.BARCODE) {
            menu.add(Menu.NONE, 1, 0, "open").setIcon(icon());
        } else {
            menu.add(Menu.NONE, 2, 0, "scan").setIcon(icon());
        }
    };
    private SuggestionHighlight view;
    private Canvas canvas;

    @Before
    public void setUp() {
        setDurationScale(1f);
        view = new SuggestionHighlight(ApplicationProvider.getApplicationContext());
        view.measure(View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, WIDTH, HEIGHT);
        view.setHost(new SuggestionHighlight.Host() {
            @Override
            public void onCreateSuggestionActions(@NonNull Suggestion suggestion,
                    @NonNull Menu menu) {
                asked++;
                offer.accept(suggestion, menu);
            }

            @Override
            public void onSuggestionActionClicked(@NonNull Suggestion suggestion,
                    @NonNull MenuItem item) {
                pressedFor.add(suggestion);
                pressed.add(item);
            }
        });
        canvas = new Canvas(Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888));
    }

    @After
    public void tearDown() {
        setDurationScale(1f);
    }

    @Test
    public void aCodesActionsGrowOutBesideItOnceItsBracketsLand() {
        Suggestion code = code(1, 340, 800, 400);
        view.onSuggestionsChanged(Collections.singletonList(code));
        float[] centres = new float[2];
        float[] growth = new float[1];

        assertEquals(Collections.singletonList(code), view.getSubject());
        assertEquals("open", view.getActions().get(0).item.getTitle().toString());
        view.actionsAt(now(), centres, growth);
        assertEquals("none before the brackets land", 0f, growth[0], 0f);

        idle(OUT);
        view.actionsAt(now(), centres, growth);

        // A row of one above the code: 800 less 16 less half of 40, about its middle.
        assertArrayEquals(new float[] {540, 764}, centres, 0.5f);
        assertEquals(1f, growth[0], 0.001f);
    }

    @Test
    public void suggestionsHeardBeforeTheViewIsLaidOutGetTheirActionsOnceItIs() {
        view = new SuggestionHighlight(ApplicationProvider.getApplicationContext());
        view.setHost(new SuggestionHighlight.Host() {
            @Override
            public void onCreateSuggestionActions(@NonNull Suggestion suggestion,
                    @NonNull Menu menu) {
                offer.accept(suggestion, menu);
            }

            @Override
            public void onSuggestionActionClicked(@NonNull Suggestion suggestion,
                    @NonNull MenuItem item) {}
        });
        view.onSuggestionsChanged(Collections.singletonList(code(1, 340, 800, 400)));
        assertTrue("no room yet", view.getActions().isEmpty());

        view.measure(View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, WIDTH, HEIGHT);

        assertEquals(1, view.getActions().size());
    }

    @Test
    public void theAppIsAskedOnceForEachSuggestionHoweverOftenItIsHeard() {
        Suggestion code = code(1, 340, 800, 400);
        view.onSuggestionsChanged(Collections.singletonList(code));
        view.onSuggestionsChanged(Collections.singletonList(code(1, 342, 801, 400)));
        view.onSuggestionsChanged(Collections.singletonList(code(1, 341, 800, 400)));

        assertEquals(1, asked);
    }

    @Test
    public void aCodeOnAPageLeadsAndThePagesActionsJoinItsBeside() {
        Suggestion page = document(1, 140, 500, 800, 1100);
        Suggestion code = code(2, 440, 900, 200);

        view.onSuggestionsChanged(Arrays.asList(page, code));

        assertEquals(Arrays.asList(code, page), view.getSubject());
        assertEquals("open", view.getActions().get(0).item.getTitle().toString());
        assertEquals("scan", view.getActions().get(1).item.getTitle().toString());
    }

    @Test
    public void somethingApartFromTheLeadWaitsItsTurn() {
        Suggestion page = document(1, 100, 100, 300, 400);
        Suggestion code = code(2, 600, 1200, 200);

        view.onSuggestionsChanged(Arrays.asList(page, code));

        assertEquals(Collections.singletonList(code), view.getSubject());
        assertEquals(1, view.getActions().size());
    }

    @Test
    public void subtleWhileItMovesTheActionsSettleWithOneTickOnceItHoldsStill() {
        Suggestion code = code(1, 340, 800, 400);
        view.onSuggestionsChanged(Collections.singletonList(code));
        assertEquals("subtle while just come", SuggestionHighlight.SUBTLE, view.presence(now()),
                0.001f);

        // The camera moves on: each analysis finds the code further across.
        for (int i = 1; i <= 4; i++) {
            idle(200);
            view.onSuggestionsChanged(Collections.singletonList(code(1, 340 + 60 * i, 800, 400)));
            assertTrue(view.presence(now()) < 0.5f);
        }
        assertTrue(shadowOf(view).lastHapticFeedbackPerformed() != Haptics.foundFeedback());

        idle(SuggestionHighlight.STEADY_MILLIS);
        draw();
        idle(5 * Motion.SETTLE_MILLIS);

        assertEquals("settled", 1f, view.presence(now()), 0.01f);
        assertEquals(Haptics.foundFeedback(), shadowOf(view).lastHapticFeedbackPerformed());
    }

    @Test
    public void aSmallCodesCornersWaveringAFewPixelsIsStillHeldStill() {
        view.onSuggestionsChanged(Collections.singletonList(code(1, 500, 800, 120)));
        idle(SuggestionHighlight.STEADY_MILLIS);
        draw();
        assertEquals(1f, view.presence(now() + 5 * Motion.SETTLE_MILLIS), 0.01f);

        // 20 px is a sixth of the code, and 2% of the view: a code read afresh, not a hand.
        for (int i = 1; i <= 4; i++) {
            idle(200);
            view.onSuggestionsChanged(Collections.singletonList(
                    code(1, 500 + (i % 2 == 0 ? 20 : 0), 800, 120)));
        }
        draw();

        assertEquals(1f, view.presence(now() + 5 * Motion.SETTLE_MILLIS), 0.01f);
    }

    @Test
    public void whenItLeavesViewItsActionsGoBackIntoIt() {
        view.onSuggestionsChanged(Collections.singletonList(code(1, 340, 800, 400)));
        idle(OUT);
        assertTrue(view.onTap(540, 764));
        pressed.clear();

        view.onSuggestionsChanged(Collections.<Suggestion>emptyList());

        assertTrue(view.isClearing());
        assertFalse("nothing to press while they go", view.onTap(540, 764));
        idle(Motion.CLEAR_MILLIS);
        draw();
        assertFalse(view.isClearing());
        assertTrue(view.getActions().isEmpty());
        assertTrue(view.getSubject().isEmpty());
    }

    @Test
    public void somethingLikelierPutsTheActionsOutNowBackFirst() {
        Suggestion page = document(1, 100, 100, 300, 400);
        view.onSuggestionsChanged(Collections.singletonList(page));
        idle(OUT);
        Suggestion code = code(2, 600, 1200, 200);

        view.onSuggestionsChanged(Arrays.asList(page, code));

        assertTrue(view.isClearing());
        assertEquals(Collections.singletonList(page), view.getSubject());
        idle(Motion.CLEAR_MILLIS);
        draw();
        assertEquals(Collections.singletonList(code), view.getSubject());
    }

    @Test
    public void aTapOnAnActionIsTheAppsWithItsSuggestion() {
        Suggestion page = document(1, 140, 500, 800, 1100);
        Suggestion code = code(2, 440, 900, 200);
        view.onSuggestionsChanged(Arrays.asList(page, code));
        idle(OUT);

        // Two buttons above the page, at 514 and 566.
        assertTrue(view.onTap(566, 464));

        assertEquals(1, pressed.size());
        assertEquals("scan", pressed.get(0).getTitle().toString());
        assertSame(page, pressedFor.get(0));
        assertFalse("a tap anywhere else is the preview's", view.onTap(540, 1500));
    }

    @Test
    public void offeredNothingNothingIsDrawnAndNoTapIsTaken() {
        offer = (suggestion, menu) -> menu.add("no icon");

        view.onSuggestionsChanged(Collections.singletonList(code(1, 340, 800, 400)));
        idle(OUT);

        assertTrue(view.getSubject().isEmpty());
        assertFalse(view.onTap(540, 764));
    }

    @Test
    public void withAnimationsOffEverythingShowsAtOnce() {
        setDurationScale(0f);
        view.onSuggestionsChanged(Collections.singletonList(code(1, 340, 800, 400)));
        float[] centres = new float[2];
        float[] growth = new float[1];

        view.actionsAt(now(), centres, growth);

        assertEquals(1f, growth[0], 0f);
        assertEquals(1f, view.presence(now()), 0f);
        assertEquals(Haptics.foundFeedback(), shadowOf(view).lastHapticFeedbackPerformed());
    }

    @Test
    public void eachActionIsReadOutAsAButtonByItsTitle() {
        view.onSuggestionsChanged(Collections.singletonList(code(1, 340, 800, 400)));
        idle(OUT);
        List<Integer> ids = new ArrayList<>();
        AccessibilityNodeInfoCompat node = AccessibilityNodeInfoCompat.obtain();

        ExposedHelper.visible(view, ids);
        ExposedHelper.populate(view, 0, node);

        assertEquals(Collections.singletonList(0), ids);
        assertEquals("open", node.getContentDescription().toString());
        assertTrue((node.getActions() & AccessibilityNodeInfoCompat.ACTION_CLICK) != 0);
    }

    @Test
    public void textOffersTheSystemsActionsOnWhatItHoldsAfterTheApps() {
        offer = (suggestion, menu) -> {
            if (suggestion.getKind() == Suggestion.TEXT) {
                menu.add(Menu.NONE, 3, 0, "join").setIcon(icon());
            }
        };
        Suggestion text = text(1, "Call +1 650 555 0100");
        view.onSuggestionsChanged(Collections.singletonList(text));
        assertTrue("nothing until the system has read it", view.getSubject().isEmpty());

        PendingIntent call = PendingIntent.getActivity(ApplicationProvider.getApplicationContext(),
                0, new Intent(Intent.ACTION_DIAL), PendingIntent.FLAG_IMMUTABLE);
        view.onTextRead(1, Collections.singletonList(new SystemTextActions.Link(
                TextEntity.TYPE_PHONE, 5, 20, Collections.singletonList(new RemoteAction(
                        Icon.createWithBitmap(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)),
                        "Call", "Call +1 650 555 0100", call)),
                Collections.<Drawable>singletonList(icon()))));

        assertEquals(Collections.singletonList(text), view.getSubject());
        assertEquals("join", view.getActions().get(0).item.getTitle().toString());
        MenuItem system = view.getActions().get(1).item;
        assertEquals("Call", system.getTitle().toString());
        assertEquals(android.R.id.textAssist, system.getItemId());
        assertSame(call, view.systemIntentFor(system));
        assertEquals(null, view.systemIntentFor(view.getActions().get(0).item));
    }

    @Test
    public void textThatLeavesBeforeTheSystemHasReadItIsLetGo() {
        view.onSuggestionsChanged(Collections.singletonList(text(1, "Call +1 650 555 0100")));
        view.onSuggestionsChanged(Collections.<Suggestion>emptyList());

        view.onTextRead(1, Collections.<SystemTextActions.Link>emptyList());

        assertTrue(view.getSubject().isEmpty());
    }

    /** Text across the middle of the view, saying this. */
    private static Suggestion text(long id, String said) {
        float[] corners = {200, 900, 880, 900, 880, 1000, 200, 1000};
        RecognizedText.Line line = new RecognizedText.Line(said, corners, 0.9f, "en",
                Collections.<RecognizedText.Word>emptyList());
        RecognizedText text = new RecognizedText(Collections.singletonList(
                new RecognizedText.Block(said, corners, 0.9f, "en",
                        Collections.singletonList(line))));
        return new Suggestion(id, Suggestion.TEXT, null, Suggestion.DOCUMENT_NONE, text, null,
                corners, 0.9f);
    }

    /** A code with its top left here, this wide, square. */
    private static Suggestion code(long id, float left, float top, float size) {
        com.google.mlkit.vision.barcode.common.Barcode mlKit =
                mock(com.google.mlkit.vision.barcode.common.Barcode.class);
        when(mlKit.getRawValue()).thenReturn("https://example.com/" + id);
        when(mlKit.getFormat()).thenReturn(Barcode.Format.QR_CODE);
        return new Suggestion(id, Suggestion.BARCODE, new Barcode(mlKit),
                Suggestion.DOCUMENT_NONE, new float[] {left, top, left + size, top, left + size,
                        top + size, left, top + size}, 1f);
    }

    /** A page with its top left here, this wide and tall. */
    private static Suggestion document(long id, float left, float top, float width,
            float height) {
        return new Suggestion(id, Suggestion.DOCUMENT, null, Suggestion.DOCUMENT_PAGE,
                new float[] {left, top, left + width, top, left + width, top + height, left,
                        top + height}, 0.9f);
    }

    private void draw() {
        view.draw(canvas);
    }

    private static ColorDrawable icon() {
        return new ColorDrawable(Color.BLACK);
    }

    private static long now() {
        return AnimationUtils.currentAnimationTimeMillis();
    }

    private static void idle(long millis) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis));
    }

    /** Sets the animator duration scale the system's settings would, 0 turning animations off. */
    private static void setDurationScale(float scale) {
        try {
            ValueAnimator.class.getMethod("setDurationScale", float.class).invoke(null, scale);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** Reaches the accessibility helper's protected hooks, as a screen reader would. */
    private static final class ExposedHelper {
        static void visible(SuggestionHighlight view, List<Integer> ids) {
            try {
                java.lang.reflect.Method method = androidx.customview.widget.ExploreByTouchHelper
                        .class.getDeclaredMethod("getVisibleVirtualViews", List.class);
                method.setAccessible(true);
                method.invoke(view.getAccessibility(), ids);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        static void populate(SuggestionHighlight view, int id,
                AccessibilityNodeInfoCompat node) {
            try {
                java.lang.reflect.Method method = androidx.customview.widget.ExploreByTouchHelper
                        .class.getDeclaredMethod("onPopulateNodeForVirtualView", int.class,
                                AccessibilityNodeInfoCompat.class);
                method.setAccessible(true);
                method.invoke(view.getAccessibility(), id, node);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }
    }
}
