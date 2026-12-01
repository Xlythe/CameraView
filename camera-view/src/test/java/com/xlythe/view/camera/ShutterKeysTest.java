package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.Handler;
import android.os.Looper;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** Presses of shutter keys come to pictures and holds, one key at a time. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class ShutterKeysTest {
    private static final long HOLD_MILLIS = 500;

    private final List<String> heard = new ArrayList<>();
    /** What the next hold answers: whether it began. */
    private boolean holdBegins = true;

    private final ShutterKeys keys = new ShutterKeys(new Handler(Looper.getMainLooper()),
            HOLD_MILLIS, new ShutterKeys.Actions() {
                @Override
                public void onShutter() {
                    heard.add("shutter");
                }

                @Override
                public boolean onHoldStarted() {
                    heard.add("hold");
                    return holdBegins;
                }

                @Override
                public void onHoldEnded() {
                    heard.add("end");
                }
            });

    @Test
    public void aBriefPressIsAPicture() {
        keys.press("space");
        idleFor(HOLD_MILLIS - 100);
        keys.release("space");
        idleFor(HOLD_MILLIS);

        assertEquals(List.of("shutter"), heard);
        assertFalse(keys.isPressed());
    }

    @Test
    public void aHeldPressIsAHoldThatEndsWhenLetGo() {
        keys.press("volume");
        idleFor(HOLD_MILLIS);
        assertTrue(keys.isPressed());
        keys.release("volume");

        assertEquals(List.of("hold", "end"), heard);
    }

    /** A hold that could not begin, as without the microphone, is still a picture. */
    @Test
    public void aHoldThatDoesNotBeginIsAPicture() {
        holdBegins = false;

        keys.press("camera");
        idleFor(HOLD_MILLIS);
        keys.release("camera");

        assertEquals(List.of("hold", "shutter"), heard);
    }

    @Test
    public void anotherKeyWhileOneIsDownIsIgnored() {
        keys.press("volume up");
        keys.press("volume down");
        keys.release("volume down");
        assertTrue(heard.isEmpty());

        keys.release("volume up");
        assertEquals(List.of("shutter"), heard);
    }

    @Test
    public void cancellingTakesNoPictureAndEndsAHold() {
        keys.press("space");
        keys.cancel();
        idleFor(HOLD_MILLIS);
        assertTrue("no picture, and no hold either", heard.isEmpty());

        keys.press("space");
        idleFor(HOLD_MILLIS);
        keys.cancel();
        keys.release("space");
        assertEquals(List.of("hold", "end"), heard);
    }

    private static void idleFor(long millis) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis));
    }
}
