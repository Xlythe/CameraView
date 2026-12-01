package com.xlythe.view.camera;

import android.content.Context;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;

/**
 * A media session for a player, so the media keys of a headset, a Bluetooth remote or a car reach
 * it while it plays, as they reach any media app's. The system sends those keys to the session
 * that played last, not to the view with focus, so the player claims them from its first play
 * until it is released.
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
@RequiresApi(21)
@UiThread
public final class PlaybackSession {
    private static final String TAG = "PlaybackSession";

    /** What the session can be asked to do. */
    private static final long ACTIONS = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
            | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP
            | PlaybackState.ACTION_FAST_FORWARD | PlaybackState.ACTION_REWIND;

    /** The platform's session. */
    @NonNull private final MediaSession mSession;

    /** Hears the session's controls and passes them to the player. */
    @NonNull private final MediaSession.Callback mCallback;

    private PlaybackSession(@NonNull MediaSession session, @NonNull PlaybackKeys.Player player) {
        mSession = session;
        mCallback = new MediaSession.Callback() {
            @Override
            public void onPlay() {
                player.play();
            }

            @Override
            public void onPause() {
                player.pause();
            }

            @Override
            public void onStop() {
                player.pause();
            }

            @Override
            public void onFastForward() {
                player.seekBy(PlaybackKeys.LONG_SKIP_MILLIS);
            }

            @Override
            public void onRewind() {
                player.seekBy(-PlaybackKeys.LONG_SKIP_MILLIS);
            }
        };
        mSession.setCallback(mCallback, new Handler(Looper.getMainLooper()));
    }

    /**
     * A session for {@code player}, or null where the system will not give one, which leaves the
     * player answering keys only while its view has focus.
     */
    @Nullable
    @SuppressWarnings("deprecation")
    public static PlaybackSession create(@NonNull Context context,
            @NonNull PlaybackKeys.Player player) {
        try {
            MediaSession session = new MediaSession(context, TAG);
            if (Build.VERSION.SDK_INT < 26) {
                // Every session handles both from API 26, and asking is deprecated there.
                session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                        | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
            }
            return new PlaybackSession(session, player);
        } catch (RuntimeException e) {
            Log.w(TAG, "No media session for this player", e);
            return null;
        }
    }

    /** Says whether the player is playing, and claims the media keys once it is. */
    public void setPlaying(boolean playing) {
        mSession.setPlaybackState(new PlaybackState.Builder()
                .setActions(ACTIONS)
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        PlaybackState.PLAYBACK_POSITION_UNKNOWN, playing ? 1f : 0f)
                .build());
        if (playing && !mSession.isActive()) {
            mSession.setActive(true);
        }
    }

    /** Whether the session holds the media keys. */
    public boolean isActive() {
        return mSession.isActive();
    }

    /** Gives the media keys back, for good. */
    public void release() {
        mSession.setActive(false);
        mSession.release();
    }

    /** The callback the system calls with the media keys, for a test to call in its place. */
    @VisibleForTesting
    @NonNull
    public MediaSession.Callback getCallback() {
        return mCallback;
    }
}
