package com.xlythe.view.camera;

import android.content.Context;
import android.net.Uri;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.UiThread;

/**
 * Plays a network feed the platform's player doesn't, or plays less well: HLS and DASH, through
 * media3, where the app includes media3's modules for them. {@link VideoView} plays every other
 * uri, and every feed where there is no such player, with {@link android.media.MediaPlayer}.
 *
 * <p>Everything is called on the main thread, and the listener answers there.</p>
 */
interface FeedPlayer {
    /** Makes the player for a feed, or null where the platform's player plays it. */
    interface Factory {
        @UiThread
        @Nullable
        FeedPlayer create(@NonNull Context context, @NonNull Uri uri);
    }

    /** Hears what the feed does. */
    interface Listener {
        /**
         * The feed is ready, showing its first frame where it has one.
         *
         * @param live whether it has no end, as a live playlist does, and plays only from now
         */
        @UiThread
        void onPrepared(boolean live);

        /** The feed's picture is this size, which can change as an adaptive stream does. */
        @UiThread
        void onVideoSizeChanged(int width, int height);

        /** The feed cannot be played, or stopped playing, and the player has given up on it. */
        @UiThread
        void onError();

        /** A feed with an end reached it. */
        @UiThread
        void onCompletion();
    }

    /** Starts reading the feed into a surface, paused. */
    @UiThread
    void prepare(@NonNull Surface surface, @NonNull Listener listener);

    /** Plays the feed, a live one from now. */
    @UiThread
    void play();

    /** Pauses the feed. */
    @UiThread
    void pause();

    /** Moves the playhead of a feed with an end, in milliseconds from its start. */
    @UiThread
    void seekTo(long positionMs);

    /** Where the playhead is, in milliseconds from the start. */
    @UiThread
    long getPosition();

    /** How long the feed is, in milliseconds, or 0 for one with no end. */
    @UiThread
    long getDuration();

    /** The volume, from 0 to 1. */
    @UiThread
    void setVolume(float volume);

    /** Whether a feed with an end starts again from its start once it reaches it. */
    @UiThread
    void setLooping(boolean looping);

    /** Stops the feed and lets go of everything it held. */
    @UiThread
    void release();
}
