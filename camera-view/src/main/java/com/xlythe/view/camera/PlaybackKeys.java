package com.xlythe.view.camera;

import android.view.KeyEvent;

import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;

/**
 * The keys a video or recording answers while its view has focus, as YouTube's player answers
 * them: Space or K plays and pauses, J and L skip back and forward ten seconds, the arrows five,
 * and M mutes. A headset's, a keyboard's or a remote's media keys do what they say.
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
@UiThread
public final class PlaybackKeys {
    /** What the keys work. */
    public interface Player {
        boolean isPlaying();

        boolean play();

        boolean pause();

        /** Moves the playhead by {@code deltaMillis}, within the media, where it can seek. */
        void seekBy(int deltaMillis);

        /** Silences the sound, or brings it back. */
        void toggleMute();
    }

    /** How far the arrow keys skip. */
    @VisibleForTesting
    static final int SHORT_SKIP_MILLIS = 5_000;

    /** How far J, L, rewind and fast forward skip. */
    @VisibleForTesting
    static final int LONG_SKIP_MILLIS = 10_000;

    private PlaybackKeys() {}

    /**
     * Answers a key going down.
     *
     * @return whether it is a key a player answers, which is consumed whether or not it did
     *     anything, so that it does not also move focus or change the volume
     */
    public static boolean onKeyDown(int keyCode, @NonNull KeyEvent event,
            @NonNull Player player) {
        boolean first = event.getRepeatCount() == 0;
        switch (keyCode) {
            case KeyEvent.KEYCODE_SPACE:
            case KeyEvent.KEYCODE_K:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
                // Held, a toggle would flicker between the two, so only the first press counts.
                if (first) {
                    if (player.isPlaying()) {
                        player.pause();
                    } else {
                        player.play();
                    }
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                if (first) {
                    player.play();
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_STOP:
                if (first) {
                    player.pause();
                }
                return true;
            case KeyEvent.KEYCODE_M:
                if (first) {
                    player.toggleMute();
                }
                return true;
            // Skipping repeats while the key is held, as scrubbing with a held arrow does.
            case KeyEvent.KEYCODE_J:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                player.seekBy(-LONG_SKIP_MILLIS);
                return true;
            case KeyEvent.KEYCODE_L:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                player.seekBy(LONG_SKIP_MILLIS);
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                player.seekBy(-SHORT_SKIP_MILLIS);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                player.seekBy(SHORT_SKIP_MILLIS);
                return true;
            default:
                return false;
        }
    }

    /** Whether a key going up is one a player answered going down, and so is consumed too. */
    public static boolean onKeyUp(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_SPACE:
            case KeyEvent.KEYCODE_K:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_STOP:
            case KeyEvent.KEYCODE_M:
            case KeyEvent.KEYCODE_J:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_L:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                return true;
            default:
                return false;
        }
    }
}
