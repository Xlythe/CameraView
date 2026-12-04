package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.Surface;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowDisplayManager;
import org.robolectric.shadows.ShadowLooper;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Hearing the device's screen turn: a turn of its own screen, quarter or half, is heard once;
 * anything else about a display changing, or another display turning, isn't.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@LooperMode(LooperMode.Mode.PAUSED)
public class RotationWatcherTest {
    private Context context;
    private Display device;
    private final AtomicInteger turns = new AtomicInteger();
    private RotationWatcher watcher;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        device = context.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        Shadows.shadowOf(device).setRotation(Surface.ROTATION_90);
        idle();
        watcher = new RotationWatcher(context, turns::incrementAndGet);
        watcher.start(new Handler(Looper.getMainLooper()));
    }

    @Test
    public void aHalfTurnIsHeard() {
        Shadows.shadowOf(device).setRotation(Surface.ROTATION_270);
        idle();
        assertEquals(1, turns.get());

        Shadows.shadowOf(device).setRotation(Surface.ROTATION_90);
        idle();
        assertEquals(2, turns.get());
    }

    @Test
    public void aQuarterTurnIsHeard() {
        Shadows.shadowOf(device).setRotation(Surface.ROTATION_0);
        idle();
        assertEquals(1, turns.get());
    }

    @Test
    public void aChangeThatIsNoTurnIsNot() {
        ShadowDisplayManager.changeDisplay(Display.DEFAULT_DISPLAY, "w400dp-h700dp");
        idle();
        Shadows.shadowOf(device).setRotation(Surface.ROTATION_90);
        idle();
        assertEquals(0, turns.get());
    }

    @Test
    public void anotherDisplayTurningIsNot() {
        int tv = ShadowDisplayManager.addDisplay("w1920dp-h1080dp");
        Display display = context.getSystemService(DisplayManager.class).getDisplay(tv);
        Shadows.shadowOf(display).setRotation(Surface.ROTATION_180);
        idle();
        assertEquals(0, turns.get());
    }

    @Test
    public void stoppedNothingIsHeard() {
        watcher.stop();
        Shadows.shadowOf(device).setRotation(Surface.ROTATION_270);
        idle();
        assertEquals(0, turns.get());

        // Started again, it starts from the rotation the screen has then.
        watcher.start(new Handler(Looper.getMainLooper()));
        Shadows.shadowOf(device).setRotation(Surface.ROTATION_270);
        idle();
        assertEquals(0, turns.get());
        Shadows.shadowOf(device).setRotation(Surface.ROTATION_0);
        idle();
        assertEquals(1, turns.get());
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }
}
