package com.xlythe.view.camera.ui;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;

import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.test.core.app.ApplicationProvider;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.util.ArrayList;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class ActionButtonsTest {
    /** A phone held upright. */
    private static final int WIDTH = 1080;
    private static final int HEIGHT = 1920;
    /** A subject in the middle of it. */
    private static final RectF SUBJECT = new RectF(340, 800, 740, 1200);

    private View view;
    private ActionButtons buttons;

    @Before
    public void setUp() {
        view = new View(ApplicationProvider.getApplicationContext());
        view.measure(View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, WIDTH, HEIGHT);
        buttons = new ActionButtons(view);
    }

    @Test
    public void onlyVisibleItemsWithIconsAreOfferedInOrderUpToTheMost() {
        Menu menu = buttons.newMenu();
        menu.add(Menu.NONE, 1, 0, "a").setIcon(icon());
        menu.add(Menu.NONE, 2, 1, "no icon");
        menu.add(Menu.NONE, 3, 2, "hidden").setIcon(icon()).setVisible(false);
        for (int i = 4; i <= 10; i++) {
            menu.add(Menu.NONE, i, i, "item " + i).setIcon(icon());
        }

        buttons.set(menu);

        List<Integer> shown = new ArrayList<>();
        for (ActionButtons.Action action : buttons.getActions()) {
            shown.add(action.item.getItemId());
        }
        assertEquals(java.util.Arrays.asList(1, 4, 5, 6, 7, 8), shown);
    }

    @Test
    public void iconsAreWhiteUnlessTheItemTintsThemOrKeepsTheirColours() {
        Menu menu = buttons.newMenu();
        menu.add(Menu.NONE, 1, 0, "plain").setIcon(new ColorDrawable(Color.RED));
        menu.add(Menu.NONE, 2, 1, "tinted").setIcon(new ColorDrawable(Color.RED))
                .setIconTintList(android.content.res.ColorStateList.valueOf(Color.GREEN));
        menu.add(Menu.NONE, 3, 2, "own colours").setIcon(new ColorDrawable(Color.RED))
                .setIconTintMode(android.graphics.PorterDuff.Mode.DST);

        buttons.set(menu);

        assertEquals(Color.WHITE, drawn(buttons.getActions().get(0).icon));
        assertEquals(Color.GREEN, drawn(buttons.getActions().get(1).icon));
        assertEquals(Color.RED, drawn(buttons.getActions().get(2).icon));
    }

    @Test
    public void noMoreAreOfferedThanFitAcrossTheView() {
        view.layout(0, 0, 200, HEIGHT);
        buttons = new ActionButtons(view);
        Menu menu = buttons.newMenu();
        for (int i = 0; i < 4; i++) {
            menu.add(Menu.NONE, i, i, "item " + i).setIcon(icon());
        }

        buttons.set(menu);

        // 200 less 16 each side leaves 168: three 40 px buttons, 12 apart, take 144.
        assertEquals(3, buttons.size());
    }

    @Test
    public void theyGrowOutOfTheSubjectsNearEdgeOneAfterAnotherIntoARowAboveIt() {
        offer(3);
        float[] centres = new float[6];
        float[] growth = new float[3];

        buttons.layout(SUBJECT, -10f, 0f);
        buttons.getLayout(centres, growth);
        assertArrayEquals("none before it lands", new float[3], growth, 0f);

        buttons.layout(SUBJECT, ActionButtons.STAGGER_MILLIS / 2f, 0f);
        buttons.getLayout(centres, growth);
        assertTrue("the first starts as it lands", growth[0] > 0f);
        assertEquals("the next a moment later", 0f, growth[1], 0f);
        assertEquals("out of the subject's top edge", SUBJECT.top, centres[1], 3f);

        boolean moving = buttons.layout(SUBJECT, Motion.MORPH_MILLIS + 200f, 0f);
        buttons.getLayout(centres, growth);

        assertFalse(moving);
        assertEquals(ActionLayout.ABOVE, buttons.getSide());
        // 800 less 16 less half of 40; 144 across, about the subject's middle at 540.
        assertArrayEquals(new float[] {488, 764, 540, 764, 592, 764}, centres, 0.5f);
        assertArrayEquals(new float[] {1, 1, 1}, growth, 0.001f);
    }

    @Test
    public void aTapAsWideAsAFingertipFindsAButtonOnceItIsOut() {
        offer(3);
        buttons.layout(SUBJECT, 10f, 0f);
        assertEquals("not while it is barely out", -1, buttons.actionAt(540, 764));

        buttons.layout(SUBJECT, Motion.MORPH_MILLIS + 200f, 0f);

        assertEquals(1, buttons.actionAt(540, 764));
        assertEquals("24 px from its middle, past its 20 px edge", 1,
                buttons.actionAt(540, 764 - 24));
        assertEquals(-1, buttons.actionAt(540, 764 - 30));
    }

    @Test
    public void clearingTheyFadeAndCanNoLongerBePressed() {
        offer(2);
        buttons.layout(SUBJECT, Motion.MORPH_MILLIS + 200f, 0f);
        assertTrue(buttons.actionAt(514, 764) >= 0);

        assertTrue("still going while it clears",
                buttons.layout(SUBJECT, Motion.MORPH_MILLIS + 200f, 0.5f));
        buttons.layout(SUBJECT, Motion.MORPH_MILLIS + 200f, 1f);

        assertEquals(-1, buttons.actionAt(514, 764));
    }

    @Test
    public void aPressReturnsItsItemAndKeepsDrawing() {
        offer(2);
        buttons.layout(SUBJECT, Motion.MORPH_MILLIS + 200f, 0f);
        Canvas canvas = new Canvas(android.graphics.Bitmap.createBitmap(WIDTH, HEIGHT,
                android.graphics.Bitmap.Config.ARGB_8888));
        LightLine line = new LightLine(view.getContext(), new Palette(view.getContext()));
        LightWash wash = new LightWash(new Palette(view.getContext()));
        assertFalse("settled, nothing moves",
                buttons.draw(canvas, line, wash, 0.5f, 1000, 1f, 0f, 1f));

        MenuItem pressed = buttons.press(1, 566, 764, 1000);

        assertSame(buttons.getActions().get(1).item, pressed);
        assertTrue("light spreads through it",
                buttons.draw(canvas, line, wash, 0.5f, 1100, 1f, 0f, 1f));
        assertFalse("and is gone once it has",
                buttons.draw(canvas, line, wash, 0.5f, 1000 + Motion.RIPPLE_MILLIS, 1f, 0f, 1f));
    }

    @Test
    public void eachIsReadOutByItsTitleWhereItIsOnceOut() {
        offer(2);
        buttons.getActions().get(1).item.setEnabled(false);
        buttons.layout(SUBJECT, 0f, 0f);
        AccessibilityNodeInfoCompat first = AccessibilityNodeInfoCompat.obtain();
        AccessibilityNodeInfoCompat second = AccessibilityNodeInfoCompat.obtain();

        buttons.populateNode(0, first);
        buttons.populateNode(1, second);

        assertEquals("item 0", first.getContentDescription().toString());
        assertTrue((first.getActions() & AccessibilityNodeInfoCompat.ACTION_CLICK) != 0);
        assertFalse(second.isEnabled());
        assertEquals(0, second.getActions() & AccessibilityNodeInfoCompat.ACTION_CLICK);
        Rect bounds = new Rect();
        first.getBoundsInParent(bounds);
        assertEquals(new Rect(514 - 24, 764 - 24, 514 + 24, 764 + 24), bounds);
    }

    /** Offers this many items, each with an icon. */
    private void offer(int count) {
        Menu menu = buttons.newMenu();
        for (int i = 0; i < count; i++) {
            menu.add(Menu.NONE, i, i, "item " + i).setIcon(icon());
        }
        buttons.set(menu);
    }

    /** The colour an icon draws. */
    private static int drawn(android.graphics.drawable.Drawable icon) {
        android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(4, 4,
                android.graphics.Bitmap.Config.ARGB_8888);
        icon.setBounds(0, 0, 4, 4);
        icon.draw(new Canvas(bitmap));
        return bitmap.getPixel(2, 2);
    }

    private static ColorDrawable icon() {
        return new ColorDrawable(Color.BLACK);
    }
}
