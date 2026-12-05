package com.xlythe.view.camera;

import android.content.Context;
import android.net.Uri;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.exoplayer.ExoPlayer;

/**
 * Plays HLS and DASH feeds through media3's ExoPlayer, where the app includes
 * {@code androidx.media3:media3-exoplayer-hls} or {@code -dash}.
 *
 * <p>Neither module is a dependency of the library. media3's default media source factory finds
 * each by name when it is there, which is also how this tells whether it is. Without them, or in
 * the core build, which has no media3 at all, {@link VideoView} plays the feed with the platform's
 * player.</p>
 */
@OptIn(markerClass = UnstableApi.class)
final class Media3FeedPlayer implements FeedPlayer, Player.Listener {
    /** media3's HLS source, which its default factory loads by this name when the app has it. */
    @VisibleForTesting
    static final String HLS_FACTORY = "androidx.media3.exoplayer.hls.HlsMediaSource$Factory";

    /** media3's DASH source, loaded the same way. */
    @VisibleForTesting
    static final String DASH_FACTORY = "androidx.media3.exoplayer.dash.DashMediaSource$Factory";

    /** The application, which the player outlives any one view in. */
    private final Context mContext;
    /** The feed. */
    private final Uri mUri;
    /** The feed's type, which picks media3's source for it. */
    private final String mMimeType;

    /** The player, from {@link #prepare} until {@link #release}. */
    @Nullable private ExoPlayer mPlayer;
    /** Hears what the feed does, from {@link #prepare} until {@link #release}. */
    @Nullable private Listener mListener;
    /** Whether the feed has been ready once, so its first readiness is told apart. */
    private boolean mPrepared;
    /** Whether the feed has no end, known once it is ready. */
    private boolean mLive;
    /** Whether the feed has played since it was ready; a live feed's first play is from now. */
    private boolean mPlayed;
    /** The volume asked for, kept for a player made after it. */
    private float mVolume = 1f;
    /** Whether to loop, kept for a player made after it was asked. */
    private boolean mLooping;

    private Media3FeedPlayer(@NonNull Context context, @NonNull Uri uri, @NonNull String mimeType) {
        mContext = context;
        mUri = uri;
        mMimeType = mimeType;
    }

    /** A player for a feed media3 plays with a module the app included, or null for any other. */
    @Nullable
    static FeedPlayer create(@NonNull Context context, @NonNull Uri uri) {
        String mimeType = mimeTypeOf(uri);
        return mimeType == null
                ? null : new Media3FeedPlayer(context.getApplicationContext(), uri, mimeType);
    }

    /**
     * The type of a feed over HTTP that media3 plays with a module the app included, by its
     * path's extension as media3 tells it: an HLS playlist ({@code .m3u8}) or a DASH manifest
     * ({@code .mpd}). Null for anything else, or where the app left that module out.
     */
    @VisibleForTesting
    @Nullable
    static String mimeTypeOf(@NonNull Uri uri) {
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            return null;
        }
        switch (Util.inferContentType(uri)) {
            case C.CONTENT_TYPE_HLS:
                return isPresent(HLS_FACTORY) ? MimeTypes.APPLICATION_M3U8 : null;
            case C.CONTENT_TYPE_DASH:
                return isPresent(DASH_FACTORY) ? MimeTypes.APPLICATION_MPD : null;
            default:
                return null;
        }
    }

    /** Whether the app includes a class, here the media source a module adds. */
    private static boolean isPresent(@NonNull String className) {
        try {
            Class.forName(className, false, Media3FeedPlayer.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError absent) {
            return false;
        }
    }

    /** The type this player was made for, for tests. */
    @VisibleForTesting
    @NonNull
    String getMimeType() {
        return mMimeType;
    }

    @UiThread
    @Override
    public void prepare(@NonNull Surface surface, @NonNull Listener listener) {
        mListener = listener;
        ExoPlayer player = new ExoPlayer.Builder(mContext).build();
        mPlayer = player;
        player.addListener(this);
        player.setVideoSurface(surface);
        player.setVolume(mVolume);
        player.setRepeatMode(mLooping ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF);
        player.setMediaItem(new MediaItem.Builder().setUri(mUri).setMimeType(mMimeType).build());
        player.setPlayWhenReady(false);
        player.prepare();
    }

    @UiThread
    @Override
    public void play() {
        ExoPlayer player = mPlayer;
        if (player == null) {
            return;
        }
        if (mLive && !mPlayed) {
            // Prepared, a live feed holds where it was then; played, it plays from now.
            player.seekToDefaultPosition();
        }
        mPlayed = true;
        player.play();
    }

    @UiThread
    @Override
    public void pause() {
        if (mPlayer != null) {
            mPlayer.pause();
        }
    }

    @UiThread
    @Override
    public void seekTo(long positionMs) {
        if (mPlayer != null && !mLive) {
            mPlayer.seekTo(Math.max(0, positionMs));
        }
    }

    @UiThread
    @Override
    public long getPosition() {
        return mPlayer == null ? 0 : Math.max(0, mPlayer.getCurrentPosition());
    }

    @UiThread
    @Override
    public long getDuration() {
        if (mPlayer == null || mLive) {
            return 0;
        }
        long duration = mPlayer.getDuration();
        return duration == C.TIME_UNSET ? 0 : Math.max(0, duration);
    }

    @UiThread
    @Override
    public void setVolume(float volume) {
        mVolume = volume;
        if (mPlayer != null) {
            mPlayer.setVolume(volume);
        }
    }

    @UiThread
    @Override
    public void setLooping(boolean looping) {
        mLooping = looping;
        if (mPlayer != null) {
            mPlayer.setRepeatMode(looping ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF);
        }
    }

    @UiThread
    @Override
    public void release() {
        ExoPlayer player = mPlayer;
        mPlayer = null;
        mListener = null;
        if (player != null) {
            player.removeListener(this);
            player.release();
        }
    }

    @Override
    public void onPlaybackStateChanged(int state) {
        Listener listener = mListener;
        ExoPlayer player = mPlayer;
        if (listener == null || player == null) {
            return;
        }
        if (state == Player.STATE_READY && !mPrepared) {
            mPrepared = true;
            mLive = player.isCurrentMediaItemLive();
            listener.onPrepared(mLive);
        } else if (state == Player.STATE_ENDED) {
            listener.onCompletion();
        }
    }

    @Override
    public void onVideoSizeChanged(@NonNull VideoSize size) {
        Listener listener = mListener;
        if (listener != null && size.width > 0 && size.height > 0) {
            // The size it shows at, with any non-square pixels squared up.
            listener.onVideoSizeChanged(Math.round(size.width * size.pixelWidthHeightRatio),
                    size.height);
        }
    }

    @Override
    public void onPlayerError(@NonNull PlaybackException error) {
        Listener listener = mListener;
        if (listener != null) {
            listener.onError();
        }
    }
}
