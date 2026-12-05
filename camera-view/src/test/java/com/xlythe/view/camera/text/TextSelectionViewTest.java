package com.xlythe.view.camera.text;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import android.app.Activity;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.ActionMode;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.fakes.RoboMenu;
import org.robolectric.fakes.RoboMenuItem;
import org.robolectric.shadows.ShadowLooper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Selecting and copying recognised text by touch, and reading it out to accessibility services.
 * The text is {@link TextSelectionTest#sample}, laid out in the view's own pixels.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class TextSelectionViewTest {
    private Activity activity;
    private TextSelectionView view;
    /** Everything the listener was told, oldest first. */
    private final List<String> selections = new ArrayList<>();

    @Before
    public void setUp() {
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        view = new TextSelectionView(activity);
        activity.setContentView(view, new ViewGroup.LayoutParams(400, 400));
        view.layout(0, 0, 400, 400);
        view.setOnSelectionChangedListener(selections::add);
        view.setText(TextSelectionTest.sample());
        selections.clear();
    }

    /** Holding a finger on a word selects it, as holding one on a text view's word does. */
    @Test
    public void holdingAWordSelectsIt() {
        long down = SystemClock.uptimeMillis();
        assertTrue("a touch on a word is the view's",
                view.dispatchTouchEvent(event(down, MotionEvent.ACTION_DOWN, 85, 10)));
        ShadowLooper.idleMainLooper(ViewConfiguration.getLongPressTimeout() + 50,
                TimeUnit.MILLISECONDS);
        view.dispatchTouchEvent(event(down, MotionEvent.ACTION_UP, 85, 10));

        assertEquals("world", view.getSelectedText());
        assertEquals("world", selections.get(selections.size() - 1));
    }

    /**
     * Text that moves with a zoomed picture keeps what is selected, and is touched where it is
     * drawn now.
     */
    @Test
    public void movedTextKeepsItsSelection() {
        assertTrue(view.selectWordIfAt(85, 10));
        assertEquals("world", view.getSelectedText());

        Matrix zoomed = new Matrix();
        zoomed.setScale(2f, 2f);
        zoomed.postTranslate(10f, 20f);
        view.setTextMatrix(zoomed);

        assertEquals("the selection outlived the zoom", "world", view.getSelectedText());
        assertTrue("a tap where the selection now is is the selection's",
                view.claimsTouchAt(180, 40));
        assertEquals("the text given stays as it was given", TextSelectionTest.sample(),
                view.getText());

        view.clearSelection();
        assertTrue("where Hello is now", view.selectWordIfAt(60, 40));
        assertEquals("Hello", view.getSelectedText());
        view.clearSelection();
        assertTrue("where world is now", view.selectWordIfAt(180, 40));
        assertEquals("world", view.getSelectedText());
    }

    /** With nothing selected, a touch even on a word is left to a view that zooms. */
    @Test
    public void nothingSelectedClaimsNoTouch() {
        assertFalse(view.claimsTouchAt(85, 10));
        assertFalse("nothing there", view.selectWordIfAt(300, 300));
        assertEquals("", view.getSelectedText());
    }

    /** Away from every word, with nothing selected, a touch goes through to the preview. */
    @Test
    public void aTouchAwayFromTheTextGoesThrough() {
        long down = SystemClock.uptimeMillis();
        assertFalse(view.dispatchTouchEvent(event(down, MotionEvent.ACTION_DOWN, 300, 300)));
    }

    /** A tap while something is selected clears it. */
    @Test
    public void aTapClearsTheSelection() {
        view.selectWordAt(25, 10);
        long down = SystemClock.uptimeMillis();
        view.dispatchTouchEvent(event(down, MotionEvent.ACTION_DOWN, 300, 300));
        view.dispatchTouchEvent(event(down + 10, MotionEvent.ACTION_UP, 300, 300));

        assertEquals("", view.getSelectedText());
        assertEquals("", selections.get(selections.size() - 1));
    }

    /** Dragging the end handle over the next line takes in every word up to it. */
    @Test
    public void draggingTheEndHandleExtendsTheSelection() {
        view.selectWordAt(25, 10);
        // The end handle hangs below the bottom right of "Hello", at (50, 20).
        long down = SystemClock.uptimeMillis();
        assertTrue(view.dispatchTouchEvent(event(down, MotionEvent.ACTION_DOWN, 52, 30)));
        view.dispatchTouchEvent(event(down + 10, MotionEvent.ACTION_MOVE, 40, 45 + halfHandle()));
        view.dispatchTouchEvent(event(down + 20, MotionEvent.ACTION_UP, 40, 45 + halfHandle()));

        assertEquals("Hello world\nsecond", view.getSelectedText());
    }

    @Test
    public void theToolbarOffersThePlatformsCopyAndSelectAll() {
        RoboMenu menu = new RoboMenu(activity);
        ActionMode mode = mock(ActionMode.class);

        assertTrue(view.mActionModeCallback.onCreateActionMode(mode, menu));

        assertNotNull(menu.findItem(android.R.id.copy));
        assertEquals(activity.getString(android.R.string.copy),
                menu.findItem(android.R.id.copy).getTitle().toString());
        assertNotNull(menu.findItem(android.R.id.selectAll));
    }

    @Test
    public void copyingPutsTheSelectionOnTheClipboard() {
        view.selectWordAt(25, 10);
        ActionMode mode = mock(ActionMode.class);

        view.mActionModeCallback.onActionItemClicked(mode, new RoboMenuItem(android.R.id.copy));

        ClipboardManager clipboard =
                (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        assertEquals("Hello", clipboard.getPrimaryClip().getItemAt(0).getText().toString());
        assertNull("with no label of the library's own",
                clipboard.getPrimaryClip().getDescription().getLabel());
        assertEquals("and the selection is done with", "", view.getSelectedText());
    }

    @Test
    public void selectAllFromTheToolbarTakesEverything() {
        view.selectWordAt(25, 10);

        view.mActionModeCallback.onActionItemClicked(mock(ActionMode.class),
                new RoboMenuItem(android.R.id.selectAll));

        assertEquals("Hello world\nsecond line\n東京タワー", view.getSelectedText());
    }

    /** New text, such as from the next frame, starts with nothing selected. */
    @Test
    public void newTextClearsTheSelection() {
        view.selectWordAt(25, 10);
        view.setText(TextSelectionTest.sample());
        assertEquals("", view.getSelectedText());
        view.setText(null);
        assertNull(view.getText());
        assertFalse("with no text a touch goes through", view.dispatchTouchEvent(
                event(SystemClock.uptimeMillis(), MotionEvent.ACTION_DOWN, 25, 10)));
    }

    /** Each block is a node of its own for a screen reader, with its text and where it is. */
    @Test
    public void eachBlockIsReadOutWhereItIs() {
        AccessibilityNodeProvider provider = view.getAccessibilityNodeProvider();
        assertNotNull(provider);

        AccessibilityNodeInfo second = provider.createAccessibilityNodeInfo(1);

        assertEquals("東京タワー", second.getText().toString());
        Rect bounds = new Rect();
        second.getBoundsInParent(bounds);
        assertEquals(new Rect(0, 100, 100, 120), bounds);
    }

    /** Copying a block is open to accessibility services too. */
    @Test
    public void aScreenReaderCanCopyABlock() {
        AccessibilityNodeProvider provider = view.getAccessibilityNodeProvider();

        assertTrue(provider.performAction(0, AccessibilityNodeInfo.ACTION_COPY, null));

        ClipboardManager clipboard =
                (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        assertEquals("Hello world\nsecond line",
                clipboard.getPrimaryClip().getItemAt(0).getText().toString());
    }

    /** Half the handle's height, which a drag allows for because the handle hangs below. */
    private float halfHandle() {
        android.content.res.TypedArray theme = activity.obtainStyledAttributes(
                new int[] {android.R.attr.textSelectHandleRight});
        try {
            android.graphics.drawable.Drawable handle = theme.getDrawable(0);
            return handle == null ? 0 : handle.getIntrinsicHeight() / 2f;
        } finally {
            theme.recycle();
        }
    }

    private static MotionEvent event(long downTime, int action, float x, float y) {
        return MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0);
    }
}
