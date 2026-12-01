package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.view.KeyEvent;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;

/** Which playback key does what, to a player that only records what it was asked. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class PlaybackKeysTest {
    /** Records each call, and plays and pauses as asked. */
    private static final class FakePlayer implements PlaybackKeys.Player {
        final List<String> calls = new ArrayList<>();
        boolean playing;

        @Override public boolean isPlaying() { return playing; }
        @Override public boolean play() { calls.add("play"); playing = true; return true; }
        @Override public boolean pause() { calls.add("pause"); playing = false; return true; }
        @Override public void seekBy(int deltaMillis) { calls.add("seek " + deltaMillis); }
        @Override public void toggleMute() { calls.add("mute"); }
    }

    private final FakePlayer player = new FakePlayer();

    @Test
    public void jAndLSkipTenSecondsAndTheArrowsFive() {
        down(KeyEvent.KEYCODE_L, 0);
        down(KeyEvent.KEYCODE_J, 0);
        down(KeyEvent.KEYCODE_DPAD_RIGHT, 0);
        down(KeyEvent.KEYCODE_DPAD_LEFT, 0);
        down(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, 0);
        down(KeyEvent.KEYCODE_MEDIA_REWIND, 0);

        assertEquals(List.of("seek 10000", "seek -10000", "seek 5000", "seek -5000",
                "seek 10000", "seek -10000"), player.calls);
    }

    /** Skipping repeats while the key is held; a toggle does not. */
    @Test
    public void skipsRepeatButTogglesDoNot() {
        down(KeyEvent.KEYCODE_L, 0);
        down(KeyEvent.KEYCODE_L, 1);
        down(KeyEvent.KEYCODE_SPACE, 0);
        down(KeyEvent.KEYCODE_SPACE, 1);
        down(KeyEvent.KEYCODE_M, 0);
        down(KeyEvent.KEYCODE_M, 1);

        assertEquals(List.of("seek 10000", "seek 10000", "play", "mute"), player.calls);
    }

    @Test
    public void theTogglesPlayAndPause() {
        for (int key : new int[] {KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_K,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK}) {
            boolean before = player.playing;
            assertTrue(down(key, 0));
            assertEquals(!before, player.playing);
        }
        down(KeyEvent.KEYCODE_MEDIA_PLAY, 0);
        assertTrue(player.playing);
        down(KeyEvent.KEYCODE_MEDIA_STOP, 0);
        assertFalse(player.playing);
    }

    /** Every key answered going down is consumed coming up, and others are left alone. */
    @Test
    public void answeredKeysAreConsumedBothWays() {
        int[] answered = {KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_K, KeyEvent.KEYCODE_J,
                KeyEvent.KEYCODE_L, KeyEvent.KEYCODE_M, KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_PLAY,
                KeyEvent.KEYCODE_MEDIA_PAUSE};
        for (int key : answered) {
            assertTrue(down(key, 0));
            assertTrue(PlaybackKeys.onKeyUp(key));
        }
        assertFalse(down(KeyEvent.KEYCODE_A, 0));
        assertFalse(PlaybackKeys.onKeyUp(KeyEvent.KEYCODE_A));
        assertFalse("the volume stays the system's", down(KeyEvent.KEYCODE_VOLUME_UP, 0));
    }

    private boolean down(int keyCode, int repeat) {
        return PlaybackKeys.onKeyDown(keyCode,
                new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, keyCode, repeat), player);
    }
}
